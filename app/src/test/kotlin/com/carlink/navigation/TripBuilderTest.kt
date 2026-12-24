package com.carlink.navigation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.carlink.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class TripBuilderTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun distanceWithoutDestinationNameStillBuildsTripWithEstimate() {
        for (name in listOf(null, "", " \t")) {
            val state = NavigationState(status = 1, destinationName = name, distanceToDestination = 500)

            val trip = TripBuilder.buildTrip(state, context)

            assertEquals(1, trip.steps.size)
            assertEquals(context.getString(R.string.cluster_destination), trip.destinations.single().name.toString())
            assertEquals(DistanceFormatter.toDistance(500), trip.destinationTravelEstimates.single().remainingDistance)
        }
    }

    @Test
    fun blankDestinationWithoutDistanceStillRelaysManeuver() {
        val trip = TripBuilder.buildTrip(NavigationState(status = 1, destinationName = " "), context)

        assertEquals(1, trip.steps.size)
        assertTrue(trip.destinations.isEmpty())
        assertTrue(trip.destinationTravelEstimates.isEmpty())
    }

    @Test
    fun namedDestinationIsPreservedAtArrival() {
        val trip = TripBuilder.buildTrip(NavigationState(status = 1, destinationName = "Central Station"), context)

        assertEquals("Central Station", trip.destinations.single().name.toString())
    }
}
