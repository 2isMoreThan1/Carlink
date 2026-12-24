package com.carlink.navigation

import android.content.Context
import androidx.car.app.navigation.model.Destination
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import com.carlink.R
import com.carlink.logging.logNavi
import java.time.Duration
import java.time.ZonedDateTime

/**
 * Shared Trip builder for cluster navigation display.
 *
 * Builds a [Trip] with the current maneuver step and, when the adapter firmware sends
 * a double-maneuver burst (see NavigationStateManager burst-detection window,
 * BURST_THRESHOLD_MS = 50), an additional next step. Trip steps are ordered — the first
 * is what the driver needs to do now, the second is what comes after.
 *
 * Used by both cluster session implementations (ClusterMainSession for GM AAOS,
 * CarlinkClusterSession for non-GM AAOS) so the Trip payload handed to
 * NavigationManager.updateTrip is identical across platforms.
 *
 * ETA caveat: the adapter exposes only a single timeToDestination (seconds to final
 * destination). The same computed `eta` is reused for per-step TravelEstimates, which
 * is semantically incorrect (step ETAs ≠ destination ETA) but accepted because the
 * cluster UIs surface step DISTANCE, not step ETA. See the inline note at the first
 * TravelEstimate construction.
 */
object TripBuilder {
    fun buildTrip(
        state: NavigationState,
        context: Context,
    ): Trip {
        val tripBuilder = Trip.Builder()
        // Single ETA reused across the current step, the next step, and the destination.
        // Only the destination estimate is actually "arrival time" — step ETAs are the
        // same value because the adapter doesn't expose per-step timing. See class KDoc.
        val eta = ZonedDateTime.now().plus(Duration.ofSeconds(state.timeToDestination.toLong()))

        // Current step
        val step = ClusterStep.primary(state, context)

        val stepEstimate =
            TravelEstimate
                .Builder(
                    DistanceFormatter.toDistance(state.remainDistance),
                    eta,
                ).build()

        tripBuilder.addStep(step, stepEstimate)

        // Next step — from firmware double-maneuver burst
        if (state.hasNextStep) {
            val nextManeuver =
                ManeuverMapper.buildManeuverForType(
                    state.nextManeuverType!!,
                    state.turnSide,
                    context,
                    exitAngle = state.nextExitAngle,
                )
            val nextStepBuilder = Step.Builder()
            nextStepBuilder.setManeuver(nextManeuver)
            state.nextStepCue?.let { nextStepBuilder.setCue(it) }

            // No meaningful distance to the next-next maneuver — use destination estimate
            // as a placeholder. The cluster primarily shows the current step's distance;
            // the next step is a preview (icon + road name).
            val nextStepEstimate =
                TravelEstimate
                    .Builder(
                        DistanceFormatter.toDistance(state.distanceToDestination),
                        eta,
                    ).build()

            tripBuilder.addStep(nextStepBuilder.build(), nextStepEstimate)

            logNavi {
                "[TRIP] Next step added: maneuver=${state.nextManeuverType}, road=${state.nextRoadName}"
            }
        }

        val destinationName = state.destinationName?.takeUnless { it.isBlank() }
        if (destinationName != null || state.distanceToDestination > 0) {
            // NaviJSON can carry distance before the name. Keep the estimate visible with
            // a usable label because the Car App Library requires a name or address.
            val destination =
                Destination.Builder()
                    .setName(destinationName ?: context.getString(R.string.cluster_destination))
                    .build()

            val destEstimate =
                TravelEstimate
                    .Builder(
                        DistanceFormatter.toDistance(state.distanceToDestination),
                        eta,
                    ).build()

            tripBuilder.addDestination(destination, destEstimate)
        }

        // Not ceremonial: GM's OnStarTurnByTurnManager renders a spinner instead of
        // the turn-card while a Trip is in the loading state. Always set false here.
        tripBuilder.setLoading(false)

        return tripBuilder.build()
    }
}
