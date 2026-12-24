package com.carlink.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmGapSmootherTest {
    private fun pcm(vararg samples: Int): ByteArray = ByteBuffer.allocate(samples.size * 2)
        .order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach { putShort(it.toShort()) } }.array()

    private fun samples(data: ByteArray): List<Int> = ByteBuffer.wrap(data)
        .order(ByteOrder.LITTLE_ENDIAN).let { buffer -> List(data.size / 2) { buffer.short.toInt() } }

    @Test
    fun fadesEachChannelAndAdvancesOnlyForAcceptedGapFrames() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 2)
        val audio = pcm(10_000, -5_000, 9_000, -4_000)
        smoother.pcmWritten(audio, 0, 4)
        val gap = ByteArray(12)
        smoother.prepareGap(gap, gap.size)
        assertEquals(listOf(8_000, -4_000, 6_000, -3_000, 4_000, -2_000), samples(gap))
        assertFalse(smoother.gapWritten(0))
        assertTrue(smoother.gapWritten(8))
        smoother.prepareGap(gap, gap.size)
        assertEquals(listOf(4_000, -2_000, 2_000, -1_000, 0, 0), samples(gap))
        assertFalse(smoother.gapWritten(12))
        smoother.prepareGap(gap, gap.size)
        assertEquals(List(6) { 0 }, samples(gap))
    }

    @Test
    fun shortInputGapUsesMusicAlreadyQueuedInTheTrack() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 2)
        val music = ByteArray(400)
        smoother.pcmWritten(music, 0, music.size) // AudioTrack accepted 100 ms.

        assertEquals(0, smoother.gapFillBytes(playbackHeadFrames = 37, maxBytes = 40))
        assertEquals(4, smoother.gapFillBytes(playbackHeadFrames = 61, maxBytes = 40))
        assertEquals(40, smoother.gapFillBytes(playbackHeadFrames = 80, maxBytes = 40))

        // A nonblocking write accepted only four of the requested ten frames.
        smoother.gapWritten(16)
        assertEquals(24, smoother.gapFillBytes(playbackHeadFrames = 70, maxBytes = 40))
        assertEquals(0, smoother.gapFillBytes(playbackHeadFrames = 64, maxBytes = 40))
    }

    @Test
    fun musicRebuildsReserveAfterIdleWithoutHoldingAShortGap() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 2, refillMs = 80)
        smoother.gapWritten(120) // 30 ms.
        assertFalse(smoother.waitingForRefill(bufferedMs = 20, nowMs = 100))

        smoother.gapWritten(200) // 80 ms total.
        assertTrue(smoother.waitingForRefill(bufferedMs = 20, nowMs = 150))
        assertFalse(smoother.waitingForRefill(bufferedMs = 80, nowMs = 210))
        val resumed = pcm(10_000, -5_000)
        smoother.preparePcm(resumed, resumed.size)
        assertEquals(listOf(2_000, -1_000), samples(resumed))
        assertFalse(smoother.waitingForRefill(bufferedMs = 20, nowMs = 220))
    }

    @Test
    fun clusteredShortGapsRebuildReserveWithoutExtendingIsolatedCuts() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 2, refillMs = 80)
        val resumed = pcm(10_000, -5_000)

        smoother.gapWritten(40)
        assertFalse(smoother.waitingForRefill(bufferedMs = 20, nowMs = 100))
        smoother.preparePcm(resumed, resumed.size)

        smoother.gapWritten(40)
        assertTrue(smoother.waitingForRefill(bufferedMs = 20, nowMs = 200))
        assertTrue(smoother.waitingForRefill(bufferedMs = 79, nowMs = 250))
        assertFalse(smoother.waitingForRefill(bufferedMs = 80, nowMs = 251))
        smoother.preparePcm(resumed, resumed.size)

        smoother.gapWritten(16)
        assertFalse(smoother.waitingForRefill(bufferedMs = 20, nowMs = 300))
        smoother.preparePcm(resumed, resumed.size)

        smoother.gapWritten(40)
        assertFalse(smoother.waitingForRefill(bufferedMs = 20, nowMs = 6_000))
    }

    @Test
    fun shortFinalChunkPlaysWhenTheRefillDeadlineExpires() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 2, refillMs = 80)
        smoother.gapWritten(320)
        assertTrue(smoother.waitingForRefill(bufferedMs = 20, nowMs = 1_000))
        assertTrue(smoother.waitingForRefill(bufferedMs = 20, nowMs = 1_079))
        assertFalse(smoother.waitingForRefill(bufferedMs = 20, nowMs = 1_080))
    }

    @Test
    fun firstMusicFramesFadeFromSilenceAcrossPrefillChunks() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 2, fadeFromSilence = true)
        val first = pcm(10_000, -5_000, 10_000, -5_000)
        smoother.preparePcm(first, first.size)
        assertEquals(listOf(2_000, -1_000, 4_000, -2_000), samples(first))

        val next = pcm(10_000, -5_000, 10_000, -5_000, 10_000, -5_000, 9_000, -4_000)
        smoother.preparePcm(next, next.size)
        assertEquals(listOf(6_000, -3_000, 8_000, -4_000, 10_000, -5_000, 9_000, -4_000), samples(next))
    }

    @Test
    fun afterDroppedPcmFadesFromTheLastFrameAcceptedByTheTrack() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 1)
        smoother.pcmWritten(pcm(10_000, 20_000), 0, 2)
        smoother.markDiscontinuity()

        val audio = pcm(-10_000, -10_000, -10_000, -10_000, -10_000, -11_000)
        smoother.preparePcm(audio, audio.size)
        assertEquals(listOf(6_000, 2_000, -2_000, -6_000, -10_000, -11_000), samples(audio))
    }

    @Test
    fun returningAudioFadesFromTheLastAcceptedGapSampleAcrossChunks() {
        val smoother = PcmGapSmoother(sampleRate = 1_000, channels = 1)
        smoother.pcmWritten(pcm(10_000), 0, 2)
        assertTrue(smoother.gapWritten(4)) // Last synthetic sample was 6,000.
        val first = pcm(-4_000, -4_000)
        smoother.preparePcm(first, first.size)
        assertEquals(listOf(4_000, 2_000), samples(first))
        val next = pcm(-4_000, -4_000, -4_000, -3_000)
        smoother.preparePcm(next, next.size)
        assertEquals(listOf(0, -2_000, -4_000, -3_000), samples(next))
    }
}
