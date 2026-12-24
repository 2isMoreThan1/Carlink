package com.carlink.phone

import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks the projected phone's call state from the adapter's own message stream.
 *
 * ## Why this exists
 *
 * The steering-wheel end-call button has to mean different things depending on whether a
 * call is ringing, up, or absent — and the app previously had no idea. `CALL_STATUS`
 * (`MediaData` subtype 100) was parsed and logged, then discarded; the call-control key
 * mapping forwarded `PHONE_HANG_UP` unconditionally and let the phone sort it out. That
 * makes it impossible to honour the "if no call is active, leave the vehicle's mute
 * behaviour alone" requirement, because the app can't tell the two situations apart.
 *
 * ## Two sources, deliberate precedence
 *
 * 1. **`CALL_STATUS` (subtype 100)** — the iAP2 CallStateEngine forwarded verbatim by the
 *    adapter. Carries status *and* direction, so it is the only source that can distinguish
 *    an inbound ring (reject) from an outbound dial (cancel). Authoritative.
 *
 * 2. **Audio stream commands** — `AUDIO_INCOMING_CALL_INIT`, `AUDIO_PHONECALL_START`,
 *    `AUDIO_PHONECALL_STOP`. These already drive microphone capture and audio focus in
 *    `CarlinkManager`, so they are known to arrive reliably on stock and custom firmware
 *    alike. They carry no direction and cannot describe `DIALING`, so they are a fallback.
 *
 * Precedence rules, and why each is safe:
 *  - Once `CALL_STATUS` has been seen on a session, it wins for *transitions into* a call.
 *    Audio commands cannot downgrade a richer state (e.g. `AUDIO_PHONECALL_START` will not
 *    overwrite `RINGING`+`INCOMING` with a directionless `ACTIVE` while the phone is still
 *    alerting… it promotes to `ACTIVE` but preserves the known direction).
 *  - `AUDIO_PHONECALL_STOP` always clears to [CallState.IDLE], regardless of source. Losing
 *    a "call ended" event is the one failure that wedges the tracker into forwarding
 *    hang-ups forever, and clearing early only costs a reverted-to-mute keypress.
 *
 * ## Thread safety
 *
 * Fed from the USB read thread (`CarlinkManager.handleMessage`) and read from the main
 * thread (key dispatch). State is a single immutable [Snapshot] behind an
 * [AtomicReference], so readers always see a self-consistent tuple rather than a torn
 * state/direction pair.
 *
 * ## Privacy
 *
 * Caller name and number are deliberately **not** stored or logged. The routing decision
 * needs status and direction only, and the requirement is explicit that call contents and
 * contact data stay out of the logs.
 */
class CallStateTracker(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Immutable view of the call at [updatedAtMs].
     *
     * @param source which feed produced this state, for log triage.
     */
    data class Snapshot(
        val state: CallState = CallState.UNKNOWN,
        val direction: CallDirection = CallDirection.UNKNOWN,
        val updatedAtMs: Long = 0L,
        val source: Source = Source.NONE,
    )

    enum class Source { NONE, CALL_STATUS, AUDIO_COMMAND }

    private val current = AtomicReference(Snapshot())

    val snapshot: Snapshot get() = current.get()

    /**
     * Snapshot with transient states aged out.
     *
     * [CallState.RINGING], [CallState.DIALING] and [CallState.DISCONNECTING] are all
     * short-lived by nature. If the "call ended" message is ever dropped — a torn USB frame,
     * a detach mid-call — a stuck transient state would keep stealing the end-call button
     * from the vehicle's mute function indefinitely. This is a wedge guard, not a delay:
     * nothing waits on it, and it only ever downgrades toward [CallState.UNKNOWN] so the
     * fallback is the pre-existing pass-through behaviour.
     *
     * [CallState.ACTIVE] is deliberately exempt — calls legitimately run for hours.
     */
    fun effectiveSnapshot(): Snapshot {
        val s = current.get()
        val transient =
            s.state == CallState.RINGING ||
                s.state == CallState.DIALING ||
                s.state == CallState.DISCONNECTING
        if (!transient) return s
        return if (clock() - s.updatedAtMs > TRANSIENT_STATE_MAX_AGE_MS) {
            s.copy(state = CallState.UNKNOWN, direction = CallDirection.UNKNOWN)
        } else {
            s
        }
    }

    /**
     * Apply an iAP2 `CALL_STATUS` (subtype 100) update.
     *
     * @return the new snapshot when the state or direction actually changed, else null so
     *   the caller can log transitions rather than every repeat frame.
     */
    fun onCallStatus(
        rawStatus: Int,
        rawDirection: Int?,
    ): Snapshot? {
        val state = CallState.fromWireValue(rawStatus)
        val reported = CallDirection.fromWireValue(rawDirection)
        val previous = current.get()
        // The engine reports direction on the alerting/dialing frames and can omit it on
        // later frames of the same call. Carrying the last known direction forward keeps
        // "reject" vs "hang up" correct for the whole call rather than only its first frame.
        val direction =
            when {
                reported != CallDirection.UNKNOWN -> reported
                state == CallState.IDLE -> CallDirection.UNKNOWN
                else -> previous.direction
            }
        return commit(previous, state, direction, Source.CALL_STATUS)
    }

    /** `AUDIO_INCOMING_CALL_INIT` — the phone started ringing an inbound call. */
    fun onIncomingCallRing(): Snapshot? {
        val previous = current.get()
        // Only promote from a no-call state. If CALL_STATUS already described this call,
        // it holds strictly more information (direction, dialing vs ringing) and must win.
        if (previous.state.hasLiveCall) return null
        return commit(previous, CallState.RINGING, CallDirection.INCOMING, Source.AUDIO_COMMAND)
    }

    /** `AUDIO_PHONECALL_START` — call audio is up, so a call is connected. */
    fun onCallAudioStarted(): Snapshot? {
        val previous = current.get()
        if (previous.state == CallState.ACTIVE) return null
        return commit(previous, CallState.ACTIVE, previous.direction, Source.AUDIO_COMMAND)
    }

    /**
     * `AUDIO_PHONECALL_STOP` — call audio has ended.
     *
     * Unconditionally clears to [CallState.IDLE]; see the precedence note in the class KDoc
     * for why this one audio signal is allowed to override `CALL_STATUS`.
     */
    fun onCallAudioStopped(): Snapshot? {
        val previous = current.get()
        if (previous.state == CallState.IDLE) return null
        return commit(previous, CallState.IDLE, CallDirection.UNKNOWN, Source.AUDIO_COMMAND)
    }

    /**
     * Drop all call knowledge.
     *
     * Called whenever the CarPlay/Android Auto session ends — phone unplugged, adapter
     * error, USB detach, manager stop. A call cannot survive its session, and carrying
     * `ACTIVE` across a reconnect would route the next end-call press to a phone that is no
     * longer there.
     */
    fun reset() {
        current.set(Snapshot(updatedAtMs = clock()))
    }

    private fun commit(
        previous: Snapshot,
        state: CallState,
        direction: CallDirection,
        source: Source,
    ): Snapshot? {
        if (previous.state == state && previous.direction == direction) return null
        val next = Snapshot(state, direction, clock(), source)
        current.set(next)
        return next
    }

    companion object {
        /**
         * How long a transient call state may go without an update before it is treated as
         * lost. Two minutes is far longer than any real ring/dial/teardown (network ring
         * timeout is typically 30–45 s) and far shorter than a plausibly-stuck session.
         */
        const val TRANSIENT_STATE_MAX_AGE_MS = 120_000L
    }
}
