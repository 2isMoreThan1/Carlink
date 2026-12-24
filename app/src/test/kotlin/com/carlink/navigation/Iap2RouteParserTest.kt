package com.carlink.navigation

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class Iap2RouteParserTest {
    @Test
    fun readsExitLabelFromACompleteManeuverWithNoTrailingPad() {
        // Index 9, maneuver type 23, ExitInfo "273".
        val frame = "4040001f520200060000002a00060001000900050003170008000d32373300"
        val step = requireNotNull(Iap2RouteParser.parse(frame)).maneuverAt(9)
        assertEquals(23, step?.cpManeuverType)
        assertEquals("273", step?.exitInfo)
        assertNull(Iap2RouteParser.parse(frame.dropLast(2)))
    }
}
