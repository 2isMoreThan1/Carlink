// Adapted from Enigy Carlink (Unlicense), upstream commit a7139cf.
package com.carlink.ocbm.seam

import kotlin.math.abs

/**
 * Skip-to-live for CarPlay audio after the Wi-Fi link held the adapter's bytes back (a stall).
 *
 * The head unit's own Wi-Fi scan takes its radio off the link's channel for 3.4 to 4.6 s every ~160 s, and the adapter's
 * TCP, backing off its retransmissions meanwhile, can leave the app hearing nothing for 6 s and more. The link survives
 * that (the 6 s dead-link rule on both sides), and the adapter never holds audio back at the source: everything the phone
 * sent during the stall waits in its queue (`out_audio`, both audio channels in the order it took them in) and arrives in
 * one burst when the link takes bytes again. Played at normal speed it would leave the stream as far behind live as the
 * stall was long, for good: the owner's bench, 1 Dec, music about 3 s behind after a stall.
 *
 * How far behind live a packet is comes from the packet itself. The RTP header rides in the clear in every `SEAM_PKT`, and
 * its timestamp counts the stream's samples (the clock is the stream's sample rate, as in the box's own RTP uplink), so
 * `arrival - media time` is a packet's delay up to a constant. Over a stream's last [HISTORY_S] seconds of ordinary
 * arrivals the lowest value is its **baseline** (the packets that came soonest) and `highest - lowest` its **spread**
 * (how much later than those ordinary packets come: the network's jitter, and on the media stream the phone's own bursts,
 * which it sends ahead of real time). After a stall a packet more than spread + [MARGIN_MS] behind its baseline (its
 * **bound**, kept within [BOUND_MIN_MS]..[BOUND_MAX_MS]) is stale: it is skipped unplayed, and the stream plays on from
 * the first packet within the bound, so it ends up no further behind live than its ordinary packets were plus the margin.
 * A stream has a baseline of its own when a packet of it came within [FLOWING_MS] before the silence (a media stream the
 * phone sends in bursts is quiet for most of a second between them) and its earliest arrivals keep pace with its stamps
 * (the two halves of its history agree within [DRIFT_MAX_MS]). One with none to trust (set up during or just after the
 * stall, paused when it began, or a stamp clock that does not keep pace) is judged by the streams that have one: what
 * arrives beside a stale packet in that one queue is as stale. Their lateness stands for it measured against their
 * ordinary spread + [MARGIN_MS] uncapped, so a media stream's own bursts never read as stale beside a voice stream's
 * first words. With nothing to judge by, it plays what it gets.
 *
 * Only a stall arms this ([stall]: the Wi-Fi link's word, a record after 1.5 s of nothing where the adapter sends one each
 * second at least), and only for [WINDOW_MS] after the link came back; a stream stops skipping at its first live packet.
 * So ordinary jitter, a stream's start, a pause and its resume, a stream switch, and USB (which never reports a stall)
 * skip nothing. [report] gets one line per stream at each stall (`audio catch-up armed:`, its baseline or why it has
 * none) and one per catch-up that skipped audio (`audio catch-up:`).
 *
 * Not thread-safe: [AudioSeam] calls it on the read thread, under its own lock.
 */
class AudioCatchUp(
    /** The plain lines: one per stream at each stall (its baseline or why none), one per catch-up that skipped audio. */
    private val report: (String) -> Unit = {},
) {
    companion object {
        /** Ordinary arrivals are kept per stream in one-second slots; the baseline reads the last [HISTORY_S] of them. */
        private const val SLOTS = 32
        const val HISTORY_S = 10L

        /**
         * A stream was playing when the stall began if a packet of it came within this before the silence: the stream's own
         * [GAP_RESET_MS], as its history holds across shorter gaps. Was 500 ms, which the bench's media stream, sent in
         * bursts with most of a second between them, failed whenever the link went quiet between two (1 Dec, six stalls).
         */
        const val FLOWING_MS = 2_000L

        /** A stream back after this long without a packet, outside a stall (a pause), starts a fresh baseline. */
        const val GAP_RESET_MS = 2_000L

        /** A timestamp this far behind the stream's last one starts a new timeline (a fresh baseline), not a late packet. */
        const val BACKWARD_RESET_MS = 100L

        /** What a stream may be behind its ordinary spread when it plays on, and the bound's limits. */
        const val MARGIN_MS = 100L
        const val BOUND_MIN_MS = 150L
        const val BOUND_MAX_MS = 600L

        /**
         * A history whose earliest arrivals (its lowest `arrival - media time`) in its older half and in its newer half differ
         * by more than this is no baseline: a stamp clock that keeps pace with arrivals stays put, whatever the phone's
         * bursts. Halves, not single seconds: a second can hold only the head of a burst (the link went quiet mid-burst), and
         * its lowest value then sits most of the burst's spread above the others. A wide spread is no reason by itself: the
         * bound is capped.
         */
        const val DRIFT_MAX_MS = 300L

        /** How long after the link came back a catch-up may skip: the queued burst is through well within it. */
        const val WINDOW_MS = 3_000L

        /** A stream with a baseline must have spoken this shortly before for its lateness to stand for another's. */
        const val REF_FRESH_MS = 500L

        /** Streams kept at most; the one heard longest ago makes room (Siri sets up new ones each turn). */
        private const val MAX_STREAMS = 32

        private const val NONE = Long.MIN_VALUE
        private const val MS_PER_S = 1_000L
    }

    private class Stream(
        val scid: Long,
        var name: String,
    ) {
        var rate = 0
        var lastTs = 0

        /** The RTP timestamp unwrapped to 64 bits: samples since the stream's first packet's stamp. */
        var samples = 0L
        var lastArrival = NONE

        // Ordinary arrivals: per second of arrival, the lowest and highest `arrival - media time` (ms).
        val second = LongArray(SLOTS) { NONE }
        val low = LongArray(SLOTS)
        val high = LongArray(SLOTS)
        var lastSecond = NONE

        // Its catch-up, while a window is open (windowEnd != NONE).
        var windowEnd = NONE
        var stallMs = 0L
        var catching = false
        var own = false
        var base = 0L
        var spread = 0L
        var bound = 0L
        var historyS = 0L
        var skipped = 0
        var fromMs = 0L
        var toMs = 0L
        var behindMs = 0L
    }

    private val streams = HashMap<Long, Stream>()

    /** The window the last stall opened (NONE: none yet) and how long the link was silent. */
    private var windowEnd = NONE
    private var stallMs = 0L

    /** The newest lateness a stream with a baseline showed in the window, its excess over that stream's bound, and when. */
    private var refLate = 0L
    private var refExcess = 0L
    private var refAt = NONE

    /** Stalls heard; catch-ups that skipped audio, and the packets they skipped. */
    @Volatile var stalls = 0L
        private set

    @Volatile var catchUps = 0L
        private set

    @Volatile var skippedPackets = 0L
        private set

    /**
     * The link was silent for [silenceMs] up to [nowMs] and has just brought bytes again: what follows of each stream until
     * its first live packet, within [WINDOW_MS], is judged.
     */
    fun stall(
        silenceMs: Long,
        nowMs: Long,
    ) {
        val began = nowMs - silenceMs
        stalls++
        windowEnd = nowMs + WINDOW_MS
        stallMs = silenceMs
        refAt = NONE
        for (s in streams.values) {
            if (s.windowEnd != NONE) close(s)
            val quietMs = if (s.lastArrival == NONE) Long.MAX_VALUE else began - s.lastArrival
            // A stream not heard for longer than its history is long gets no line: it is no part of what was playing.
            arm(s, if (quietMs > FLOWING_MS) "its last packet came $quietMs ms before the silence" else null, quietMs > HISTORY_S * MS_PER_S)
        }
    }

    /**
     * One RTP packet of stream [scid] (stamp [rtpTs] on a [rate] Hz clock; [name] for the log) arriving at [nowMs]: true to
     * play it, false to skip it as audio a stall left behind live.
     */
    fun admit(
        scid: Long,
        rtpTs: Int,
        rate: Int,
        nowMs: Long,
        name: String,
    ): Boolean {
        if (rate <= 0) return true
        val s = streams[scid] ?: open(scid, name, nowMs)
        s.name = name
        val sameTimeline = advance(s, rtpTs, rate)
        val mediaMs = s.samples * MS_PER_S / s.rate
        val offset = nowMs - mediaMs
        val gap = if (s.lastArrival == NONE) Long.MAX_VALUE else nowMs - s.lastArrival
        s.lastArrival = nowMs
        if (s.windowEnd != NONE && nowMs > s.windowEnd) close(s)
        if (s.windowEnd == NONE) {
            if (!sameTimeline || gap > GAP_RESET_MS) {
                // A new timeline, or back from a pause: what came before says nothing about what comes now.
                s.second.fill(NONE)
                s.lastSecond = NONE
            }
            remember(s, offset, nowMs)
            return true
        }
        return judge(s, offset, mediaMs, nowMs)
    }

    private fun open(
        scid: Long,
        name: String,
        nowMs: Long,
    ): Stream {
        if (streams.size >= MAX_STREAMS) streams.entries.minByOrNull { it.value.lastArrival }?.let { streams.remove(it.key) }
        val s = Stream(scid, name)
        streams[scid] = s
        // Set up during the window: no history of its own, so it is judged by the streams beside it.
        if (windowEnd != NONE && nowMs <= windowEnd) arm(s, "set up ${nowMs - (windowEnd - WINDOW_MS)} ms after the link came back")
        return s
    }

    /**
     * Open this stall's window for [s]: its own baseline, unless [notOwn] says why it can't have one (or [baseline] finds
     * none to trust). One line says which, unless [quiet].
     */
    private fun arm(
        s: Stream,
        notOwn: String?,
        quiet: Boolean = false,
    ) {
        s.windowEnd = windowEnd
        s.stallMs = stallMs
        s.catching = true
        s.skipped = 0
        s.behindMs = 0L
        val why = notOwn ?: baseline(s)
        s.own = why == null
        if (quiet) return
        val how =
            if (why == null) {
                "its own baseline from ${s.historyS} s of ordinary arrivals: spread ${s.spread} ms, bound ${s.bound} ms"
            } else {
                "no baseline of its own ($why); judged by the streams beside it, or played as it comes"
            }
        report("audio catch-up armed: ${s.name} (scid ${s.scid}) after a ${s.stallMs} ms link stall — $how")
    }

    /** Unwrap the 32-bit stamp; false when this packet starts a new timeline (the first, another rate, a step back). */
    private fun advance(
        s: Stream,
        ts: Int,
        rate: Int,
    ): Boolean {
        if (s.rate != rate) {
            s.rate = rate
            s.lastTs = ts
            s.samples = ts.toLong() and 0xFFFF_FFFFL
            return false
        }
        val step = ts - s.lastTs // Int arithmetic wraps: the signed distance between two 32-bit stamps
        s.lastTs = ts
        s.samples += step
        return step.toLong() * MS_PER_S >= -BACKWARD_RESET_MS * rate
    }

    private fun remember(
        s: Stream,
        offset: Long,
        nowMs: Long,
    ) {
        val sec = Math.floorDiv(nowMs, MS_PER_S)
        val i = Math.floorMod(sec, SLOTS.toLong()).toInt()
        if (s.second[i] != sec) {
            s.second[i] = sec
            s.low[i] = offset
            s.high[i] = offset
        } else {
            s.low[i] = minOf(s.low[i], offset)
            s.high[i] = maxOf(s.high[i], offset)
        }
        s.lastSecond = sec
    }

    /**
     * The stream's baseline, spread and bound from its last [HISTORY_S] s of ordinary arrivals: null when set, else why it
     * has none to trust.
     */
    private fun baseline(s: Stream): String? {
        if (s.lastSecond == NONE) return "no ordinary arrivals since it started or came back"
        var first = Long.MAX_VALUE
        var low = Long.MAX_VALUE
        var high = Long.MIN_VALUE
        for (i in 0 until SLOTS) {
            val sec = s.second[i]
            if (sec == NONE || sec <= s.lastSecond - HISTORY_S) continue
            first = minOf(first, sec)
            low = minOf(low, s.low[i])
            high = maxOf(high, s.high[i])
        }
        // The earliest arrivals in each half of the history, split at its middle second.
        val middle = Math.floorDiv(first + s.lastSecond, 2L)
        var olderLow = Long.MAX_VALUE
        var newerLow = Long.MAX_VALUE
        for (i in 0 until SLOTS) {
            val sec = s.second[i]
            if (sec == NONE || sec < first) continue
            if (sec <= middle) olderLow = minOf(olderLow, s.low[i]) else newerLow = minOf(newerLow, s.low[i])
        }
        s.historyS = s.lastSecond - first + 1
        if (first < s.lastSecond && abs(newerLow - olderLow) > DRIFT_MAX_MS) {
            return "its earliest arrivals moved ${abs(newerLow - olderLow)} ms between the halves of its last ${s.historyS} s"
        }
        s.base = low
        s.spread = high - low
        s.bound = (s.spread + MARGIN_MS).coerceIn(BOUND_MIN_MS, BOUND_MAX_MS)
        return null
    }

    private fun judge(
        s: Stream,
        offset: Long,
        mediaMs: Long,
        nowMs: Long,
    ): Boolean {
        // How far behind live this packet is, and by how much over the bound: its own, or its neighbours' (null: unknown).
        var late: Long? = null
        var excess = 0L
        if (s.own) {
            late = offset - s.base
            excess = late - s.bound
            // For the streams beside it: over its ordinary spread + the margin, not the capped bound, so that its own
            // ordinary bursts (a media spread wider than the cap) never read as stale for another stream's live packets.
            refLate = late
            refExcess = late - maxOf(s.spread + MARGIN_MS, BOUND_MIN_MS)
            refAt = nowMs
        } else if (refAt != NONE && nowMs - refAt <= REF_FRESH_MS) {
            late = refLate
            excess = refExcess
        }
        if (!s.catching) return true
        if (late != null && excess > 0) {
            if (s.skipped == 0) s.fromMs = mediaMs
            s.toMs = mediaMs
            s.skipped++
            s.behindMs = maxOf(s.behindMs, late)
            skippedPackets++
            return false
        }
        s.catching = false
        if (s.skipped > 0) {
            tell(s, late?.let { "plays on ${it.coerceAtLeast(0L)} ms behind" } ?: "plays on as it comes", mediaMs - s.fromMs)
        }
        return true
    }

    /** The window is over for this stream (it ran out, or another stall opens a new one). */
    private fun close(s: Stream) {
        if (s.catching && s.skipped > 0) tell(s, "no live packet came within $WINDOW_MS ms, so it plays on as it comes", s.toMs - s.fromMs)
        s.windowEnd = NONE
        s.catching = false
    }

    private fun tell(
        s: Stream,
        after: String,
        skippedMs: Long,
    ) {
        catchUps++
        val judged = if (s.own) "" else " (judged by the streams beside it)"
        report(
            "audio catch-up: ${s.name} (scid ${s.scid}) was ${s.behindMs} ms behind live$judged after a ${s.stallMs} ms link stall — " +
                "skipped ${s.skipped} packets, $skippedMs ms of audio; $after",
        )
    }
}
