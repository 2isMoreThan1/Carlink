package com.carlink.audio

/** Smooths PCM boundaries on the playback thread. */
internal class PcmGapSmoother(
    sampleRate: Int,
    private val channels: Int,
    fadeFromSilence: Boolean = false,
    private val refillMs: Int = 0,
) {
    private val frameBytes = channels * 2
    private val fadeFrames = (sampleRate * 5 / 1000).coerceAtLeast(1)
    private val lastFrame = IntArray(channels)
    private val recoveryStart = IntArray(channels)
    private val refillFrames = sampleRate * refillMs / 1000
    private var gapFrames = 0
    private var recoveryStartedAtMs: Long? = null
    private var previousGapAtMs: Long? = null
    private var recoveringFrames = if (fadeFromSilence) fadeFrames else 0
    private var inGap = false
    private var writtenFrames = 0

    // Keep enough queued for an AudioFlinger pull and the playback thread's next poll.
    private val silenceLeadFrames = sampleRate * 40 / 1000

    /** Fill only the deficit, within the caller's write limit. */
    fun gapFillBytes(playbackHeadFrames: Int, maxBytes: Int): Int {
        // Both counters wrap at 32 bits. Their difference is the small queue depth.
        val queuedFrames = (writtenFrames - playbackHeadFrames).coerceAtLeast(0)
        return (silenceLeadFrames - queuedFrames).coerceIn(0, maxBytes / frameBytes) * frameBytes
    }

    /** Called when real PCM returns. Rebuild the reserve after a long gap or clustered cuts. */
    fun waitingForRefill(bufferedMs: Int, nowMs: Long): Boolean {
        if (refillMs == 0 || gapFrames < fadeFrames) return false
        val started = recoveryStartedAtMs ?: nowMs.also { recoveryStartedAtMs = it }
        val recentGap = previousGapAtMs?.let { started - it <= 5_000 } == true
        return (gapFrames >= refillFrames || recentGap) && bufferedMs < refillMs && nowMs - started < refillMs
    }

    fun prepareGap(output: ByteArray, length: Int) {
        output.fill(0, 0, length)
        val frames = minOf(length / frameBytes, (fadeFrames - gapFrames).coerceAtLeast(0))
        for (frame in 0 until frames) {
            val gain = fadeFrames - gapFrames - frame - 1
            for (channel in 0 until channels) {
                put(output, frame * frameBytes + channel * 2, lastFrame[channel] * gain / fadeFrames)
            }
        }
    }

    /** Advances only for frames AudioTrack accepted. Nonblocking writes can return zero. */
    fun gapWritten(bytes: Int): Boolean {
        val frames = bytes / frameBytes
        if (frames <= 0) return false
        writtenFrames += frames
        val newGap = !inGap
        inGap = true
        gapFrames = (gapFrames + frames).coerceAtMost(maxOf(fadeFrames, refillFrames))
        return newGap
    }

    /** Blend into the next chunk from the last frame accepted by the track. */
    fun markDiscontinuity() {
        for (channel in 0 until channels) {
            val remainingFade = (fadeFrames - gapFrames).coerceAtLeast(0)
            recoveryStart[channel] = lastFrame[channel] * remainingFade / fadeFrames
        }
        if (recoveryStartedAtMs != null) previousGapAtMs = recoveryStartedAtMs
        inGap = false
        gapFrames = 0
        recoveryStartedAtMs = null
        recoveringFrames = fadeFrames
    }

    // Stage once before writing. If the write is partial, the same staged bytes are retried.
    fun preparePcm(data: ByteArray, length: Int) {
        if (inGap) markDiscontinuity()
        val frames = minOf(length / frameBytes, recoveringFrames)
        for (frame in 0 until frames) {
            val oldGain = recoveringFrames - frame - 1
            for (channel in 0 until channels) {
                val index = frame * frameBytes + channel * 2
                val sample = get(data, index)
                put(data, index, (sample * (fadeFrames - oldGain) + recoveryStart[channel] * oldGain) / fadeFrames)
            }
        }
        recoveringFrames -= frames
    }

    fun pcmWritten(data: ByteArray, offset: Int, bytes: Int) {
        val fullBytes = bytes - bytes % frameBytes
        if (fullBytes < frameBytes) return
        writtenFrames += fullBytes / frameBytes
        val last = offset + fullBytes - frameBytes
        for (channel in 0 until channels) lastFrame[channel] = get(data, last + channel * 2)
    }

    private fun get(data: ByteArray, index: Int): Int =
        (data[index].toInt() and 0xff) or (data[index + 1].toInt() shl 8)

    private fun put(data: ByteArray, index: Int, value: Int) {
        data[index] = value.toByte()
        data[index + 1] = (value shr 8).toByte()
    }
}
