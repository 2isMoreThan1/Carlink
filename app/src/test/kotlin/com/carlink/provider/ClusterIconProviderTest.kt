package com.carlink.provider

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.carlink.clustericons.ClusterIconProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowPausedAsyncTask
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class ClusterIconProviderTest {
    private val authority = "com.google.android.apps.automotive.templates.host.ClusterIconContentProvider"
    private val baseUri = Uri.parse("content://$authority")
    private val provider = ClusterIconProvider().apply {
        val context = ApplicationProvider.getApplicationContext<Context>()
        attachInfo(context, ProviderInfo().apply { authority = this@ClusterIconProviderTest.authority })
    }

    @Test
    fun wideArtworkRetainsItsAspectRatioAndFitsRequestedBounds() {
        val png = makePng(80, 40, Color.RED)
        val iconUri = publish("road/shield", png)

        assertEquals(authority, iconUri.authority)
        assertEquals(iconUri, queryIcon("road/shield", expectedRatio = 2.0))
        assertArrayEquals(png, readPng(iconUri))

        val scaledUri = iconUri.buildUpon().appendQueryParameter("w", "100").appendQueryParameter("h", "120").build()
        val scaled = readBitmap(scaledUri)
        try {
            assertEquals(100, scaled.width)
            assertEquals(120, scaled.height)
            assertEquals(Color.RED, scaled.getPixel(50, 36))
            assertEquals(Color.RED, scaled.getPixel(50, 83))
            assertEquals(Color.TRANSPARENT, scaled.getPixel(50, 34))
            assertEquals(Color.TRANSPARENT, scaled.getPixel(50, 85))
        } finally {
            scaled.recycle()
        }
    }

    @Test
    fun hostIdsCanChangeWithoutChangingTheUriForIdenticalArtwork() {
        val png = makePng(20, 20, Color.WHITE)
        val original = publish("first", png)
        repeat(40) { id ->
            assertEquals(original, publish("tick-$id", png))
        }
        assertEquals(original, queryIcon("first", expectedRatio = 1.0))
        assertEquals(original, queryIcon("tick-39", expectedRatio = 1.0))

        val nextPng = makePng(20, 20, Color.YELLOW)
        val next = publish("tick-39", nextPng)
        assertNotEquals(original, next)
        assertEquals(next, queryIcon("tick-39", expectedRatio = 1.0))
        assertArrayEquals(png, readPng(original))
        assertArrayEquals(nextPng, readPng(next))
    }

    @Test
    fun invalidPngAndWriteModeCannotExposeAFile() {
        val invalid = publish("bad", byteArrayOf(1, 2, 3))
        assertEquals("unknown", invalid.lastPathSegment)
        provider.query(baseUri, null, "bad", null, null).use { cursor -> assertEquals(0, cursor.count) }
        assertThrows(FileNotFoundException::class.java) { provider.openFile(invalid, "r").close() }

        val valid = publish("valid", makePng(20, 20, Color.WHITE))
        assertThrows(FileNotFoundException::class.java) { provider.openFile(valid, "w").close() }
    }

    @Test
    fun unrelatedProcessesCannotPublishAnIcon() {
        ShadowBinder.setCallingUid(12345)
        try {
            assertThrows(SecurityException::class.java) { provider.insert(baseUri, null) }
        } finally {
            ShadowBinder.reset()
        }
    }

    private fun publish(id: String, png: ByteArray): Uri =
        provider.insert(
            baseUri,
            ContentValues().apply {
                put("iconId", id)
                put("data", png)
            },
        )

    private fun queryIcon(id: String, expectedRatio: Double): Uri =
        provider.query(baseUri, null, id, null, null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(expectedRatio, cursor.getDouble(cursor.getColumnIndexOrThrow("aspectRatio")), 0.0)
            Uri.parse(cursor.getString(cursor.getColumnIndexOrThrow("contentUri")))
        }

    private fun readBitmap(uri: Uri): Bitmap =
        readPng(uri).let { requireNotNull(BitmapFactory.decodeByteArray(it, 0, it.size)) }

    private fun readPng(uri: Uri): ByteArray {
        // Robolectric implements pipes with ordinary files, whose reads do not wait
        // for the provider's asynchronous writer the way Android's pipes do.
        ShadowPausedAsyncTask.overrideExecutor(Executor { it.run() })
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(provider.openFile(uri, "r")).use { it.readBytes() }
        } finally {
            ShadowPausedAsyncTask.reset()
        }
    }

    private fun makePng(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().apply {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)
            }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
