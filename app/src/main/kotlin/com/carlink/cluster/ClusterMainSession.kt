package com.carlink.cluster

import android.content.Intent
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Template
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.Trip
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.carlink.MainActivity
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.logging.Logger
import com.carlink.logging.logError
import com.carlink.logging.logInfo
import com.carlink.logging.logNavi
import com.carlink.logging.logWarn
import com.carlink.navigation.NavigationState
import com.carlink.navigation.NavigationStateManager
import com.carlink.navigation.TripBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * GM AAOS cluster session — relays Trip data via NavigationManager.updateTrip().
 *
 * This is the ACTIVE session returned by [CarlinkClusterService]. It works on GM AAOS
 * because GM has an internal cluster manager (OnStarTurnByTurnManager) that consumes
 * NavigationManager data and renders turn-by-turn on the instrument cluster. The
 * [RelayScreen] is never visible — GM's system ignores it.
 *
 * **GM-specific**: On non-GM AAOS platforms that render Screen.onGetTemplate() directly,
 * this session would show static text instead of navigation data. See [CarlinkClusterSession]
 * for the standard Car App Library approach needed on those platforms.
 *
 * Templates Host can attach both main and cluster sessions. One live session owns
 * the relay. When it closes, another attached session can take over the current route.
 */
class ClusterMainSession : Session() {
    private var navigationManager: NavigationManager? = null
    private var scope: CoroutineScope? = null
    private var isNavigating = false



    private var showingRoute = false
    private var hostStopped = false
    private var routeEndJob: Job? = null
    private var arrivalJob: Job? = null

    companion object {
        // The adapter's idle packet can precede a replacement route. Keep the Host
        // session open briefly, while clearing the old instruction from the display.
        private const val REROUTE_GRACE_MS = 3_000L
        private const val ARRIVAL_TIMEOUT_MS = 10_000L


        private const val TRIP_UPDATE_INTERVAL_MS = 200L

        private val sessions = ClusterSessionRegistry<ClusterMainSession>(
            start = ClusterMainSession::startRelay,
            stop = ClusterMainSession::stopRelay,
            publishAvailability = ClusterBindingState::setAvailable,
        )

        internal fun replayActiveRoute() {
            sessions.primary?.let { session ->
                session.endNavigation("manual cluster reconnect")
                session.hostStopped = false
                session.processStateUpdate(NavigationStateManager.state.value)
            }
        }
    }

    override fun onCreateScreen(intent: Intent): Screen {
        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onDestroy(owner: LifecycleOwner) {
                    sessions.detach(this@ClusterMainSession)
                }
            },
        )
        sessions.attach(this)
        return RelayScreen(carContext)
    }

    private fun startRelay(): Boolean {
        val manager =
            try {
                carContext.getCarService(NavigationManager::class.java).also {
                    it.setNavigationManagerCallback(
                        object : NavigationManagerCallback {
                            override fun onStopNavigation() {
                                if (navigationManager !== it) return
                                DiagnosticJournal.record(Channel.LIFECYCLE, "cluster_host_stopped_navigation")
                                hostStopped = true
                                isNavigating = false
                                showingRoute = false
                                cancelRouteTimers()
                            }

                            override fun onAutoDriveEnabled() {
                                logNavi { "[CLUSTER_MAIN] Auto drive enabled" }
                            }
                        },
                    )
                }
            } catch (e: Exception) {
                DiagnosticJournal.error(Channel.LIFECYCLE, "cluster_relay_init_failed", e)
                logError("[CLUSTER_MAIN] Failed to initialize navigation relay: ${e.message}", tag = Logger.Tags.CLUSTER, throwable = e)
                return false
            }

        navigationManager = manager
        // Bootstrap the GM turn-card binding; a promoted session also replays the
        // latest active route from the StateFlow without waiting for a new packet.
        try {
            manager.navigationStarted()
            isNavigating = true
        } catch (e: Exception) {
            logWarn("[CLUSTER_MAIN] navigationStarted() failed: ${e.message}", tag = Logger.Tags.CLUSTER)
        }
        val sessionScope = CoroutineScope(Dispatchers.Main)
        scope = sessionScope
        sessionScope.launch { collectNavigationState() }
        DiagnosticJournal.record(Channel.LIFECYCLE, "cluster_relay_bound")
        return true
    }

    private fun stopRelay() {
        DiagnosticJournal.record(Channel.LIFECYCLE, "cluster_relay_closed")
        endNavigation("cluster session destroyed")
        scope?.cancel()
        scope = null
        navigationManager = null
    }

    private suspend fun collectNavigationState() {
        // StateFlow conflates new packets while this collector sleeps. Throttle
        // after relaying so a steady stream of packets can't starve the HUD.
        NavigationStateManager.state.collect { state ->
            processStateUpdate(state)
            if (state.hasGuidance && !state.isEndManeuver) delay(TRIP_UPDATE_INTERVAL_MS)
        }
    }

    private fun processStateUpdate(state: NavigationState) {
        val navManager = navigationManager ?: return
        when {
            state.projectionReset -> {
                hostStopped = false
                if (showingRoute) endNavigation("projection reset")
            }
            state.isIdle -> {
                hostStopped = false
                handleIdle(navManager)
            }
            state.isActive && !state.hasGuidance -> handleIdle(navManager)
            hostStopped || !state.hasGuidance -> return
            state.isEndManeuver -> {
                if (showingRoute) endNavigation("end maneuver")
            }
            state.isAtDestination && (!showingRoute || routeEndJob?.isActive == true) -> return
            else -> relayGuidance(navManager, state)
        }
    }

    private fun handleIdle(navManager: NavigationManager) {
        if (!showingRoute || routeEndJob?.isActive == true) return
        if (arrivalJob?.isActive == true) {
            endNavigation("arrival confirmed")
            return
        }

        // A loading trip clears stale directions without ending navigation focus.
        relayTrip(navManager, Trip.Builder().setLoading(true).build())
        routeEndJob = scope?.launch {
            delay(REROUTE_GRACE_MS)
            val latest = NavigationStateManager.state.value
            if (!latest.hasGuidance || latest.isEndManeuver || latest.isAtDestination) {
                endNavigation("adapter did not resume guidance")
            }
        }
    }

    private fun relayGuidance(navManager: NavigationManager, state: NavigationState) {
        if (!isNavigating) {
            try {
                navManager.navigationStarted()
                isNavigating = true
            } catch (e: Exception) {
                logError("[CLUSTER_MAIN] navigationStarted() failed: ${e.message}", tag = Logger.Tags.CLUSTER, throwable = e)
                return
            }
        }

        val trip =
            try {
                TripBuilder.buildTrip(state, carContext)
            } catch (e: Exception) {
                logError("[CLUSTER_MAIN] Could not build trip: ${e.message}", tag = Logger.Tags.CLUSTER, throwable = e)
                return
            }
        if (!relayTrip(navManager, trip)) return

        routeEndJob?.cancel()
        routeEndJob = null
        if (!showingRoute) DiagnosticJournal.record(Channel.LIFECYCLE, "cluster_guidance_relayed")
        showingRoute = true
        logNavi {
            "[CLUSTER_MAIN] Trip relayed: maneuver=${state.maneuverType}, dist=${state.remainDistance}m, road=${state.roadName}"
        }

        if (state.isAtDestination) {
            if (arrivalJob?.isActive != true) {
                arrivalJob = scope?.launch {
                    delay(ARRIVAL_TIMEOUT_MS)
                    endNavigation("arrival timeout")
                }
            }
        } else {
            arrivalJob?.cancel()
            arrivalJob = null
        }
    }

    private fun relayTrip(navManager: NavigationManager, trip: Trip): Boolean =
        try {
            navManager.updateTrip(trip)
            true
        } catch (e: Exception) {
            logError("[CLUSTER_MAIN] updateTrip() failed: ${e.message}", tag = Logger.Tags.CLUSTER, throwable = e)
            false
        }

    private fun endNavigation(reason: String) {
        cancelRouteTimers()
        showingRoute = false
        if (!isNavigating) return
        try {
            navigationManager?.navigationEnded()
            logInfo("[CLUSTER_MAIN] navigationEnded() ($reason)", tag = Logger.Tags.CLUSTER)
        } catch (e: Exception) {
            logError("[CLUSTER_MAIN] navigationEnded() failed: ${e.message}", tag = Logger.Tags.CLUSTER, throwable = e)
        } finally {
            isNavigating = false
        }
    }

    private fun cancelRouteTimers() {
        routeEndJob?.cancel()
        routeEndJob = null
        arrivalJob?.cancel()
        arrivalJob = null
    }

    /** Temporary screen shown while Templates Host binds the cluster relay. */
    private class RelayScreen(
        carContext: CarContext,
    ) : Screen(carContext) {
        private val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Open Carlink")
                    .setOnClickListener {
                        val intent = Intent(carContext, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        carContext.startActivity(intent)
                    }
                    .build(),
            )
            .build()

        override fun onGetTemplate(): Template =
            NavigationTemplate.Builder()
                .setNavigationInfo(MessageInfo.Builder("Carlink cluster navigation").build())
                .setActionStrip(actionStrip)
                .build()
    }
}
