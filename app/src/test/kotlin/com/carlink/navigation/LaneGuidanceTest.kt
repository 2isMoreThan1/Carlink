package com.carlink.navigation

import android.app.Application
import android.content.Context
import android.graphics.Color
import androidx.car.app.navigation.model.LaneDirection
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LaneGuidanceTest {
    private val manager = NavigationStateManager

    @Before
    @After
    fun reset() = manager.clear()

    @Test
    fun completeSelectedBlockPublishesFourLanesAndHighlightsTheIphoneTurn() {
        startRoute()
        manager.onNaviJson(row(index = 0, status = 2, count = 1, block = 9))
        assertTrue(manager.state.value.lanes.isEmpty())

        manager.onNaviJson(row(index = 0))
        manager.onNaviJson(row(index = 1, status = 1))
        manager.onNaviJson(row(index = 2, status = 2, highlight = 90))
        assertTrue(manager.state.value.lanes.isEmpty())
        manager.onNaviJson(row(index = 3))

        val state = manager.state.value
        assertEquals(listOf(false, false, true, false), state.lanes.map { it.recommended })
        assertEquals(listOf(0, 0, 90, 0), state.lanes.map { it.angle })

        val context = ApplicationProvider.getApplicationContext<Context>()
        val trip = TripBuilder.buildTrip(state.copy(nextManeuverType = 3), context)
        val step = trip.steps.first()
        assertEquals("Main St", step.cue.toString())
        assertEquals(4, step.lanes.size)
        assertEquals(LaneDirection.SHAPE_NORMAL_RIGHT, step.lanes[2].directions.single().shape)
        val bitmap = requireNotNull(step.lanesImage?.icon?.bitmap)
        assertEquals(432, bitmap.width)
        assertEquals(72, bitmap.height)
        assertEquals(0, Color.alpha(bitmap.getPixel(0, 0)))
        assertEquals(255, Color.alpha(bitmap.getPixel(270, 60))) // Right-turn stem
        assertEquals(255, Color.alpha(bitmap.getPixel(283, 23))) // Upper arrowhead wing
        assertEquals(255, Color.alpha(bitmap.getPixel(283, 39))) // Lower arrowhead wing
        assertTrue(Color.alpha(bitmap.getPixel(281, 26)) < 255) // Recess behind the curved wing
        assertEquals(115, Color.alpha(bitmap.getPixel(54, 60)))
        assertEquals(115, Color.alpha(bitmap.getPixel(54, 21))) // Stem and head meet at one opacity
        assertTrue(trip.steps[1].lanes.isEmpty())
        assertNull(trip.steps[1].lanesImage)
    }

    @Test
    fun slightTurnsHaveMirroredDiagonalStemsLeadingIntoTheirArrowheads() {
        startRoute()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = manager.state.value.copy(
            nextManeuverType = 3,
            lanes = listOf(
                LaneHint(-35, true, emptyList()),
                LaneHint(35, true, emptyList()),
                LaneHint(0, false, emptyList()),
                LaneHint(0, false, emptyList()),
            ),
        )
        val step = TripBuilder.buildTrip(state, context).steps.first()
        val bitmap = requireNotNull(step.lanesImage?.icon?.bitmap)

        assertEquals(LaneDirection.SHAPE_SLIGHT_LEFT, step.lanes[0].directions.single().shape)
        assertEquals(LaneDirection.SHAPE_SLIGHT_RIGHT, step.lanes[1].directions.single().shape)
        for ((center, side) in listOf(54 to -1, 162 to 1)) {
            assertEquals(255, Color.alpha(bitmap.getPixel(center, 60))) // Vertical stem
            assertEquals(255, Color.alpha(bitmap.getPixel(center + side * 8, 28))) // Diagonal stem
            assertEquals(0, Color.alpha(bitmap.getPixel(center, 28))) // Stem has turned before the head
            assertEquals(255, Color.alpha(bitmap.getPixel(center + side * 19, 13))) // Arrowhead
        }
    }

    @Test
    fun sharpTurnsBendDownwardPastTheRegularTurnArrowheads() {
        startRoute()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = manager.state.value.copy(nextManeuverType = 3)
        val regular = ClusterStep.primary(
            state.copy(lanes = listOf(LaneHint(-90, true, emptyList()), LaneHint(90, true, emptyList()))),
            context,
        )
        val sharp = ClusterStep.primary(
            state.copy(lanes = listOf(LaneHint(-150, true, emptyList()), LaneHint(150, true, emptyList()))),
            context,
        )

        assertEquals(LaneDirection.SHAPE_SHARP_LEFT, sharp.lanes[0].directions.single().shape)
        assertEquals(LaneDirection.SHAPE_SHARP_RIGHT, sharp.lanes[1].directions.single().shape)
        val sharpBitmap = requireNotNull(sharp.lanesImage?.icon?.bitmap)
        val regularBitmap = requireNotNull(regular.lanesImage?.icon?.bitmap)
        for ((center, side) in listOf(108 to -1, 324 to 1)) {
            assertEquals(255, Color.alpha(sharpBitmap.getPixel(center + side * 28, 39)))
            assertEquals(0, Color.alpha(regularBitmap.getPixel(center + side * 28, 39)))
            assertEquals(255, Color.alpha(sharpBitmap.getPixel(center, 60)))
            assertEquals(0, Color.alpha(sharpBitmap.getPixel(center + 4, 60)))
        }
    }

    @Test
    fun rawBlockDecodesSignedHighlightAndWaitsForPhoneToShowIt() {
        startRoute(showing = false)
        val lane = field(0, "0000") + field(1, "01") + field(2, "0000") + field(3, "ffa6")
        val raw = frame("5204", field(1, "0005") + field(2, lane))
        assertNull(Iap2LaneParser.parse(raw.dropLast(2)))
        assertNull(Iap2LaneParser.parse(raw + "fe"))
        manager.onNaviJson(mapOf("_iap2" to raw))
        assertTrue(manager.state.value.lanes.isEmpty())

        val showing = frame("5201", field(0x10, "0005") + field(0x12, "01"))
        manager.onNaviJson(mapOf("_iap2" to showing), requireNotNull(Iap2StateParser.parse(showing)))
        assertEquals(listOf(LaneHint(-90, true, emptyList())), manager.state.value.lanes)

        val hidden = frame("5201", field(0x12, "00"))
        manager.onNaviJson(mapOf("_iap2" to hidden), requireNotNull(Iap2StateParser.parse(hidden)))
        assertTrue(manager.state.value.lanes.isEmpty())
        assertEquals("Main St", manager.state.value.roadName)
    }

    @Test
    fun rawLaneCanPackMultipleDirectionsInOneField() {
        startRoute()
        val unselected = field(0, "0000") + field(1, "00") + field(2, "0000ffa6")
        val selected = field(0, "0001") + field(1, "02") + field(2, "0000") + field(3, "005a")
        val raw = frame("5204", field(1, "0005") + field(2, unselected) + field(2, selected))
        manager.onNaviJson(mapOf("_iap2" to raw))

        assertEquals(
            listOf(LaneHint(0, false, listOf(-90)), LaneHint(90, true, emptyList())),
            manager.state.value.lanes,
        )
    }

    @Test
    fun replacingBlockReroutingAndEndingCannotReuseOldLanes() {
        startRoute()
        manager.onNaviJson(row(index = 0, count = 1, status = 2))
        assertEquals(1, manager.state.value.lanes.size)

        manager.onNaviJson(row(index = 0, count = 2, status = 2))
        assertTrue(manager.state.value.lanes.isEmpty())
        manager.onNaviJson(row(index = 1, count = 2))
        assertEquals(2, manager.state.value.lanes.size)

        manager.onNaviJson(mapOf("laneGuidanceCurrentIndex" to 5, "presentLaneGuidance" to true), newRoute = true)
        assertTrue(manager.state.value.lanes.isEmpty())

        manager.onNaviJson(row(index = 0, count = 1, status = 1))
        assertEquals(1, manager.state.value.lanes.size)
        manager.onNaviJson(mapOf("NaviStatus" to 0))
        startRoute()
        assertTrue(manager.state.value.lanes.isEmpty())
    }

    @Test
    fun corruptRawBlockCannotPublishPartialOrUnorderedLanes() {
        startRoute()
        val lane = field(0, "0001") + field(1, "02") + field(2, "0000") + field(3, "005a")
        val raw = frame("5204", field(1, "0005") + field(2, lane) + field(2, lane))
        manager.onNaviJson(mapOf("_iap2" to raw))

        assertTrue(manager.state.value.lanes.isEmpty())
        assertEquals("Main St", manager.state.value.roadName)
    }

    private fun startRoute(showing: Boolean = true) {
        manager.onNaviJson(
            mapOf("NaviStatus" to 1, "NaviManeuverType" to 2, "NaviRoadName" to "Main St"),
            Iap2RouteGuidanceState(laneGuidanceCurrentIndex = 5, laneGuidanceShowing = showing),
        )
    }

    private fun row(index: Int, count: Int = 4, block: Int = 5, status: Int = 0, highlight: Int = 0): Map<String, Any> =
        mapOf(
            "kind" to "laneGuidance",
            "guidanceIndex" to block,
            "index" to index,
            "laneCount" to count,
            "laneStatus" to status,
            "laneAngles" to JSONArray().put(0),
            "laneAngleHighlight" to highlight,
        )

    private fun field(id: Int, value: String): String = "%04x%04x%s".format(4 + value.length / 2, id, value)

    private fun frame(type: String, body: String): String = "4040%04x%s%s".format(6 + body.length / 2, type, body)
}
