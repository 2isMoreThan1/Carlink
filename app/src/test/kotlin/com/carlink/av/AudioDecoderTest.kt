package com.carlink.av

import android.app.Application
import android.media.MediaCodec
import android.media.MediaFormat
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class, shadows = [AudioDecoderTest.StallingCodec::class])
class AudioDecoderTest {
    private lateinit var decoder: MediaCodecAacDecoder

    @Before
    fun setUp() {
        StallingCodec.inputDequeuesToStall = 2
        ShadowMediaCodec.addDecoder(
            "audio/mp4a-latm",
            ShadowMediaCodec.CodecConfig(32, 32) { input, output -> output.put(input) },
        )
        val codec = MediaCodec.createDecoderByType("audio/mp4a-latm")
        codec.configure(MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2), null, null, 0)
        codec.start()
        decoder = MediaCodecAacDecoder(codec, "test-aac")
    }

    @After
    fun tearDown() {
        decoder.close()
    }

    @Test
    fun temporarilyUnavailableInputPreservesBothAccessUnitsInOrder() {
        val output = ArrayList<Byte>()
        val first = byteArrayOf(1, 2, 3, 4)
        val second = byteArrayOf(5, 6, 7, 8)
        val sink: (ByteArray, Int, Int) -> Unit = { pcm, offset, length ->
            output.addAll(pcm.copyOfRange(offset, offset + length).toList())
        }

        decoder.decode(first, 0, first.size, sink)
        assertEquals(0, output.size)
        decoder.decode(second, 0, second.size, sink)

        assertArrayEquals(first + second, output.toByteArray())
    }

    @Implements(MediaCodec::class)
    class StallingCodec : ShadowMediaCodec() {
        @Implementation
        override fun native_dequeueInputBuffer(timeoutUs: Long): Int {
            if (inputDequeuesToStall > 0) {
                inputDequeuesToStall--
                return MediaCodec.INFO_TRY_AGAIN_LATER
            }
            return super.native_dequeueInputBuffer(timeoutUs)
        }

        companion object {
            var inputDequeuesToStall = 0
        }
    }
}
