package com.carlink.ocbm

import android.app.Application
import android.graphics.BitmapFactory
import android.util.Base64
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
class OemIconTest {
    @Test
    fun encodesDistinctLightAndDarkIconsWithinTheSubscriptionBudget() {
        val light = OemIcon.forNightMode(night = false)
        val dark = OemIcon.forNightMode(night = true)
        for (icons in listOf(light, dark)) {
            assertEquals(listOf(120, 180, 256), icons.map { it.width })
            assertTrue(icons.sumOf { it.base64.length } <= OemIcon.MAX_TOTAL_BASE64)
            val config = VehicleConfigYaml.renderBytes(
                VehicleConfigSpec(width = 1920, height = 720, oemIconImages = icons, oemIconLabel = "Carlink"),
            )
            assertTrue(config.size + 1 <= Ocbm.MAX_PAYLOAD)
            for (icon in icons) {
                val bytes = Base64.decode(icon.base64, Base64.DEFAULT)
                val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                assertEquals(icon.width, bitmap.width)
                assertEquals(icon.height, bitmap.height)
                assertTrue(bitmap.getPixel(0, 0) != bitmap.getPixel(bitmap.width - 1, bitmap.height - 1))
                bitmap.recycle()
            }
        }
        for ((lightImage, darkImage) in light.zip(dark)) {
            assertTrue(lightImage.base64 != darkImage.base64)
        }
    }
}
