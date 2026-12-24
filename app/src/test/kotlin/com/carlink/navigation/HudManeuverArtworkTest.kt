package com.carlink.navigation

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.drawable.toBitmap
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HudManeuverArtworkTest {
    @Test
    fun turnAssetsShareTheSameVisualCenterAndLongestSide() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (type in listOf(1, 2, 3, 4, 6, 8)) {
            val drawable = requireNotNull(context.getDrawable(ManeuverIconRenderer.drawableForManeuver(type)))
            val icon = requireNotNull(HudManeuverArtwork.normalize(drawable.toBitmap()))
            assertEquals(192, icon.width)
            assertEquals(192, icon.height)
            val visible = visibleBounds(icon)
            assertTrue("type $type width/height $visible", maxOf(visible.width(), visible.height()) in 128..132)
            assertEquals("type $type center X", 96f, visible.exactCenterX(), 1.5f)
            assertEquals("type $type center Y", 96f, visible.exactCenterY(), 1.5f)
        }
    }

    @Test
    fun asymmetricTransparentPaddingDoesNotShiftOrStretchTheManeuver() {
        val input = Bitmap.createBitmap(130, 170, Bitmap.Config.ARGB_8888)
        Canvas(input).drawRect(20f, 25f, 50f, 85f, Paint().apply { color = Color.WHITE })
        val icon = requireNotNull(HudManeuverArtwork.normalize(input))
        assertEquals(Rect(63, 30, 129, 162), visibleBounds(icon))
    }

    @Test
    fun activeTripPackagesNormalizedArtworkAndKeepsRoadCueAsText() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NavigationStateManager.initialize(context)
        assertTrue(NavigationStateManager.hasHudArtworkProvider())

        val trip = TripBuilder.buildTrip(
            NavigationState(status = 1, maneuverType = 1, roadName = "I-35 North", nextManeuverType = 4),
            context,
        )
        assertEquals("I-35 North", trip.steps.first().cue.toString())
        for (step in trip.steps) {
            val icon = requireNotNull(step.maneuver?.icon?.icon)
            val bitmap = requireNotNull(icon.bitmap)
            assertEquals(192, bitmap.width)
            assertEquals(192, bitmap.height)
        }
    }

    @Test
    fun departureArtworkStaysTheSameWhenRouteArtworkBecomesAvailable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NavigationStateManager.initialize(context)
        val start = ManeuverMapper.buildManeuverForType(11, 0, context)
        val alternate = Bitmap.createBitmap(50, 100, Bitmap.Config.ARGB_8888)
        try {
            alternate.eraseColor(Color.WHITE)
            assertSame(start, ManeuverMapper.buildManeuverForType(11, 0, context, composedIcon = alternate))
            assertSame(start, ManeuverMapper.buildManeuverForType(11, 0, context, adapterIcon = alternate))
        } finally {
            alternate.recycle()
        }
    }

    @Test
    fun secondExitUsesJunctionBearingForTheHudIcon() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NavigationStateManager.initialize(context)
        val west = ManeuverMapper.buildManeuverForType(29, 0, context, exitAngle = -90)
        val east = ManeuverMapper.buildManeuverForType(29, 0, context, exitAngle = 90)
        assertEquals(2, west.roundaboutExitNumber)
        assertEquals(2, east.roundaboutExitNumber)
        assertEquals(270, west.roundaboutExitAngle)
        assertEquals(90, east.roundaboutExitAngle)
        val left = requireNotNull(west.icon?.icon?.bitmap)
        val right = requireNotNull(east.icon?.icon?.bitmap)
        val leftBounds = visibleBounds(left)
        val rightBounds = visibleBounds(right)
        assertTrue((leftBounds.top until leftBounds.bottom).any { Color.alpha(left.getPixel(leftBounds.left + 3, it)) > 128 })
        assertTrue((rightBounds.top until rightBounds.bottom).any { Color.alpha(right.getPixel(rightBounds.right - 4, it)) > 128 })
        assertTrue((40..75).any { x -> (30..100).any { y -> left.getPixel(x, y) != right.getPixel(x, y) } })
    }

    @Test
    fun directionalHudArtworkKeepsTheRampAndForkSidesDistinct() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NavigationStateManager.initialize(context)
        val rampLeft = ManeuverMapper.buildManeuverForType(22, 0, context)
        val rampRight = ManeuverMapper.buildManeuverForType(23, 0, context)
        val merge = ManeuverMapper.buildManeuverForType(9, 0, context)
        val fork = ManeuverMapper.buildManeuverForType(52, 0, context)

        assertEquals(androidx.car.app.navigation.model.Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT, rampLeft.type)
        assertEquals(androidx.car.app.navigation.model.Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT, rampRight.type)
        val images = listOf(rampLeft, rampRight, merge, fork).map { requireNotNull(it.icon?.icon?.bitmap) }
        for ((index, bitmap) in images.withIndex()) {
            assertEquals(192, bitmap.width)
            assertTrue(images.take(index).none(bitmap::sameAs))
        }
    }

    @Test
    fun roundaboutHudArtworkRebuildsWhenTheJunctionArmsChange() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NavigationStateManager.initialize(context)
        val first = ManeuverMapper.buildManeuverForType(29, 0, context, exitAngle = 90, entryAngles = listOf(0))
        val second = ManeuverMapper.buildManeuverForType(29, 0, context, exitAngle = 90, entryAngles = listOf(-90))
        assertEquals(first.roundaboutExitNumber, second.roundaboutExitNumber)
        assertEquals(first.roundaboutExitAngle, second.roundaboutExitAngle)
        assertTrue(!requireNotNull(first.icon?.icon?.bitmap).sameAs(second.icon?.icon?.bitmap))
    }

    @Test
    fun mergeRoadContinuesBehindTheSelectedPath() {
        for (turnSide in 0..1) {
            val bitmap = requireNotNull(HudManeuverArtwork.directional(9, turnSide, null, emptyList()))
            val grayEdge = if (turnSide == 0) 100 else 91
            assertEquals(115, Color.alpha(bitmap.getPixel(grayEdge, 97)))
            assertEquals(255, Color.alpha(bitmap.getPixel(96, 76)))
        }
    }

    @Test
    fun invisibleBitmapFallsBackToTheManeuverResource() {
        val transparent = Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888)
        assertNull(HudManeuverArtwork.normalize(transparent))
    }

    private fun visibleBounds(bitmap: Bitmap): Rect {
        val result = Rect()
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                // Roundabouts and exits deliberately use translucent contextual strokes.
                if (Color.alpha(bitmap.getPixel(x, y)) >= 24) {
                    result.union(x, y, x + 1, y + 1)
                }
            }
        }
        return result
    }
}
