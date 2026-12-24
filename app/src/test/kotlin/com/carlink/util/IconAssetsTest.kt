package com.carlink.util

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.carlink.ui.settings.AdapterConfigPreference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IconAssetsTest {
    @Test
    fun priorSuccessfulInitWithTheSameAppVersionResendsTrayConfigurationOnce() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val version = 168L
        context.getSharedPreferences("carlink_adapter_config_sync_cache", Context.MODE_PRIVATE).edit {
            putBoolean("has_completed_first_init", true)
            putLong("last_init_version_code", version)
            putInt("tray_icon_revision", 1)
        }
        val preference = AdapterConfigPreference.getInstance(context)

        assertEquals(AdapterConfigPreference.InitMode.FULL, preference.getInitializationMode(version))

        preference.updateLastInitVersionCode(version)

        assertEquals(AdapterConfigPreference.InitMode.MINIMAL_ONLY, preference.getInitializationMode(version))
    }

    @Test
    fun trayArtworkPreservesTransparencyInAllAdapterSizes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val (small, medium, large) = IconAssets.loadIcons(context)

        for ((size, icon) in listOf(120 to small, 180 to medium, 256 to large)) {
            val png = requireNotNull(icon)
            val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
            assertEquals(size, bitmap.width)
            assertEquals(size, bitmap.height)
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(0, 0))
            assertTrue(Color.alpha(bitmap.getPixel(size / 2, size / 2)) in 1..254)
            assertTrue(Color.alpha(bitmap.getPixel(92 * size / 256, size / 2)) >= 240)
        }
    }
}
