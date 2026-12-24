package com.carlink.navigation

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class NavigationStateManagerTest {
    @Before
    @After
    fun resetRoute() = NavigationStateManager.clear()

    @Test
    fun aRerouteNeedsARealManeuverBeforeTheHudCanResume() {
        NavigationStateManager.onNaviJson(mapOf("NaviStatus" to 1, "NaviManeuverType" to 1))
        assertTrue(NavigationStateManager.state.value.hasGuidance)

        NavigationStateManager.onNaviJson(mapOf("NaviStatus" to 0))
        assertTrue(NavigationStateManager.state.value.isIdle)
        assertFalse(NavigationStateManager.state.value.projectionReset)

        NavigationStateManager.onNaviJson(mapOf("NaviStatus" to 1, "NaviRemainDistance" to 350))
        assertFalse(NavigationStateManager.state.value.hasGuidance)

        NavigationStateManager.onNaviJson(mapOf("NaviManeuverType" to 2))
        assertTrue(NavigationStateManager.state.value.hasGuidance)
    }

    @Test
    fun aDistanceJumpDoesNotAdvanceToAnotherStreet() {
        val route = Iap2RouteData(listOf(maneuver(0, 1, "First St"), maneuver(1, 2, "Second St")))
        NavigationStateManager.onNaviJson(
            mapOf("NaviStatus" to 1, "NaviManeuverType" to 1, "NaviRoadName" to "First St", "NaviRemainDistance" to 8),
            route = route,
            receivedAtMs = 1_000,
        )
        NavigationStateManager.onNaviJson(mapOf("NaviRemainDistance" to 75), route = route, receivedAtMs = 1_100)
        assertEquals("First St", NavigationStateManager.state.value.roadName)
        assertEquals(1, NavigationStateManager.state.value.maneuverType)
    }

    @Test
    fun wireIndicesSelectTheCurrentAndPreviewStreetsEvenWhenThePlanIsSparse() {
        val route = Iap2RouteData(
            listOf(maneuver(2, 1, "First St"), maneuver(9, 23, "I-35 North", "273")),
        )
        val guidance = Iap2RouteGuidanceState(currentManeuverIdx = 2, nextManeuverIdx = 9, maneuverCount = 2)
        NavigationStateManager.onNaviJson(
            mapOf("NaviStatus" to 1, "NaviManeuverType" to 1, "NaviRoadName" to "First St", "NaviRemainDistance" to 20),
            guidance, route, receivedAtMs = 1_000,
        )
        NavigationStateManager.onNaviJson(
            mapOf("NaviManeuverType" to 23, "NaviRoadName" to "I-35 North", "NaviRemainDistance" to 350),
            guidance, route, receivedAtMs = 1_003,
        )
        val state = NavigationStateManager.state.value
        assertEquals("First St", state.roadName)
        assertEquals(20, state.remainDistance)
        assertEquals("Exit 273 · I-35 North", state.nextStepCue)
    }

    @Test
    fun liveGuidanceKeepsItsStreetAfterRejectingAStaleSameSizedRoute() {
        val route = Iap2RouteData(listOf(maneuver(0, 2, "Old St", "5")))
        val guidance = Iap2RouteGuidanceState(currentManeuverIdx = 0, maneuverCount = 1)

        NavigationStateManager.onNaviJson(
            mapOf("NaviStatus" to 1, "NaviManeuverType" to 1, "NaviRoadName" to "New St"),
            guidance, route, receivedAtMs = 1_000,
        )
        NavigationStateManager.onNaviJson(mapOf("NaviRemainDistance" to 80), guidance, route, receivedAtMs = 1_100)
        val state = NavigationStateManager.state.value
        assertEquals("New St", state.stepCue)
        assertEquals(1, state.maneuverType)
        assertNull(state.routeManeuver)
    }

    @Test
    fun aDestinationArrowCanRemainActiveUntilTheDriverActuallyArrives() {
        NavigationStateManager.onNaviJson(mapOf("NaviStatus" to 1, "NaviManeuverType" to 24))
        assertFalse(NavigationStateManager.state.value.isAtDestination)
        NavigationStateManager.onNaviJson(mapOf("NaviRemainDistance" to 600))
        assertFalse(NavigationStateManager.state.value.isAtDestination)
        NavigationStateManager.onNaviJson(mapOf("NaviRemainDistance" to 0))
        assertTrue(NavigationStateManager.state.value.isAtDestination)

        NavigationStateManager.clear()
        assertTrue(NavigationStateManager.state.value.projectionReset)
        assertFalse(NavigationStateManager.state.value.hasGuidance)
    }

    private fun maneuver(index: Int, type: Int, road: String, exitInfo: String? = null) =
        Iap2ManeuverData(
            index = index,
            cpManeuverType = type,
            instructionText = road,
            postManeuverRoadName = road,
            distanceMeters = 0,
            distanceDisplayText = "",
            distanceUnitFlag = 0,
            flag8 = 0,
            flag9 = 0,
            entryAngles = emptyList(),
            exitAngle = null,
            exitInfo = exitInfo,
        )
}
