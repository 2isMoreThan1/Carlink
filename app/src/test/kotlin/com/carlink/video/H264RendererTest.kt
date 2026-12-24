package com.carlink.video

import android.app.Application
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.view.Surface
import com.carlink.util.AppExecutors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class, shadows = [H264RendererTest.RecordingCodec::class])
class H264RendererTest {
    private val texture = SurfaceTexture(0)
    private val surface = Surface(texture)
    private val executors = AppExecutors()
    private val renderer = H264Renderer(800, 480, surface, {}, executors, null)

    @Before
    fun startRenderer() {
        RecordingCodec.submissions.clear()
        ShadowMediaCodec.addDecoder(
            "video/avc",
            ShadowMediaCodec.CodecConfig(32, 32) { input, output -> output.put(input) },
        )
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        renderer.start()
    }

    @After
    fun stopRenderer() {
        renderer.stop()
        executors.shutdown()
        surface.release()
        texture.release()
    }

    @Test
    fun framesQueuedInOneClockTickHaveDistinctTimestamps() {
        stageFrame(nalType = 5)
        stageFrame(nalType = 1)
        stageFrame(nalType = 1)

        assertEquals(0L, nextSubmission().ptsUs)
        assertEquals(1L, nextSubmission().ptsUs)
        assertEquals(2L, nextSubmission().ptsUs)
    }

    @Test
    fun oversizedFrameReturnsItsInputBufferAndRequestsKeyframe() {
        val keyframeRequested = CountDownLatch(1)
        renderer.setKeyframeRequestCallback { keyframeRequested.countDown() }
        stageFrame(nalType = 5, size = 64)

        assertEquals(0, nextSubmission().size)
        assertTrue("A replacement keyframe was not requested", keyframeRequested.await(2, TimeUnit.SECONDS))

        // The dropped IDR must not let a dependent frame through the startup sync gate.
        stageFrame(nalType = 1)
        stageFrame(nalType = 5, size = 8)
        assertEquals(8, nextSubmission().size)
    }

    @Test
    fun stagesFrameAfterFeederReturnsABufferToAnEmptyPool() {
        val writeFrame = H264Renderer::class.java.getDeclaredField("writeFrame").apply { isAccessible = true }
        val poolField = H264Renderer::class.java.getDeclaredField("framePool").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val pool = poolField.get(renderer) as java.util.Queue<Any>
        val returned = checkNotNull(writeFrame.get(renderer))
        writeFrame.set(renderer, null)
        pool.clear()

        val idr = byteArrayOf(0, 0, 0, 1, 5, 0)
        assertEquals(false, renderer.feedDirect(idr, 0, idr.size))
        pool.add(returned)
        assertTrue(renderer.feedDirect(idr, 0, idr.size))
        assertEquals(idr.size, nextSubmission().size)
    }

    private fun stageFrame(nalType: Int, size: Int = 6) {
        val frame = ByteArray(size).apply {
            this[3] = 1
            this[4] = nalType.toByte()
        }
        assertTrue(renderer.feedDirect(frame, 0, frame.size))
    }

    private fun nextSubmission(): Submission =
        checkNotNull(RecordingCodec.submissions.poll(2, TimeUnit.SECONDS)) { "No codec input was submitted" }

    data class Submission(val size: Int, val ptsUs: Long)

    @Implements(MediaCodec::class)
    class RecordingCodec : ShadowMediaCodec() {
        @Implementation
        override fun native_queueInputBuffer(
            index: Int,
            offset: Int,
            size: Int,
            presentationTimeUs: Long,
            flags: Int,
        ) {
            super.native_queueInputBuffer(index, offset, size, presentationTimeUs, flags)
            submissions.add(Submission(size, presentationTimeUs))
        }

        companion object {
            val submissions = LinkedBlockingQueue<Submission>()
        }
    }
}
