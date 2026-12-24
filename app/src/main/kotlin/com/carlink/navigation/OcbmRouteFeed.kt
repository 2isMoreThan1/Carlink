package com.carlink.navigation

import android.os.Handler
import android.os.Looper
import com.carlink.diagnostics.DiagnosticJournal
import org.json.JSONObject

/** Route metadata from Enigy's OCBM session, indexed separately from the Carlinkit USB feed. */
internal class OcbmRouteFeed {
    private val timer = Handler(Looper.getMainLooper())
    private val maneuvers = sortedMapOf<Int, Iap2ManeuverData>()
    private val linkedLanes = mutableMapOf<Int, Int>()
    private val lanes = LaneGuidanceFeed()
    private var summary = NavigationState()
    private var current: Int? = null
    private var endPending = false
    private var stopped = false
    private var reportedVisibleLanes = false
    private var reportedRoundabout: Triple<Int, Int, Int?>? = null
    private val endRoute = Runnable { synchronized(this) { if (endPending) clearRoute() } }

    @Synchronized
    fun accept(record: JSONObject) {
        if (stopped) return
        when (record.optString("kind")) {
            "routeGuidance" -> onGuidance(record)
            "maneuver" -> onManeuver(record)
            "laneGuidance" -> {
                lanes.accept(record.keys().asSequence().associateWith(record::get))
                if (!endPending) publish()
            }
        }
    }

    private fun onGuidance(record: JSONObject) {
        val status = record.int("routeGuidanceState")
        if (status == 0) {
            // OCBM can send a transient zero during a route refresh.
            if (!endPending) {
                endPending = true
                timer.postDelayed(endRoute, 6_000)
            }
            lanes.onGuidance(null, false, maneuverChanged = true)
            publish()
            return
        }

        endPending = false
        timer.removeCallbacks(endRoute)
        val index = record.index("currentManeuverIndex") ?: current
        val moved = index != current
        current = index
        lanes.onGuidance(
            index = record.index("laneGuidanceCurrentIndex"),
            showing = record.int("presentLaneGuidance")?.let { it != 0 },
            maneuverChanged = false,
        )
        val distance = record.int("distanceToManeuverM")?.takeIf { it >= 0 }
        summary = summary.copy(
            status = if (status != null && status > 0) 1 else summary.status,
            remainDistance = distance ?: if (moved) 0 else summary.remainDistance,
            hasManeuverDistance = distance != null || (!moved && summary.hasManeuverDistance),
            distanceToDestination = record.int("distanceRemainingM") ?: summary.distanceToDestination,
            timeToDestination = record.int("timeRemainingSec") ?: summary.timeToDestination,
            destinationName = record.optString("destinationName").takeIf(String::isNotBlank) ?: summary.destinationName,
        )
        publish()
    }

    private fun onManeuver(record: JSONObject) {
        val index = record.index("index") ?: return
        val type = record.int("maneuverType") ?: return
        val maneuver = Iap2ManeuverData(
            index = index,
            cpManeuverType = type,
            instructionText = record.optString("description"),
            postManeuverRoadName = record.optString("afterManeuverRoadName"),
            distanceMeters = record.optInt("distanceM"),
            distanceDisplayText = record.optString("distanceText"),
            distanceUnitFlag = record.optInt("distanceUnits"),
            flag8 = record.optInt("drivingSide"),
            flag9 = record.optInt("junctionType"),
            entryAngles = record.optJSONArray("junctionAngles")?.let { array ->
                (0 until array.length().coerceAtMost(16)).mapNotNull { i -> (array.opt(i) as? Number)?.toInt() }
            } ?: emptyList(),
            exitAngle = record.int("junctionExitAngle")?.takeIf { it in -360..360 },
            exitInfo = record.optString("exitInfo").takeIf(String::isNotBlank),
        )
        val first = maneuvers[0]
        if (index == 0 && first != null && (first.cpManeuverType != type || first.cueRoadName != maneuver.cueRoadName)) {
            // The adapter can send a new plan before its first guidance tick.
            maneuvers.clear()
            linkedLanes.clear()
            lanes.clear()
            current = null
            summary = summary.copy(remainDistance = 0, hasManeuverDistance = false)
        }
        maneuvers[index] = maneuver
        val linked = record.index("linkedLaneGuidance")
        if (linked == null) linkedLanes.remove(index) else linkedLanes[index] = linked
        if (!endPending) publish()
    }

    private fun publish() {
        val index = current
        val maneuver = index?.let(maneuvers::get)
        val next = if (index == null) null else maneuvers.tailMap(index + 1).entries.firstOrNull()?.value
        val state = summary.copy(
            maneuverType = maneuver?.cpManeuverType ?: 0,
            roadName = maneuver?.cueRoadName,
            routeManeuver = maneuver,
            exitAngle = maneuver?.exitAngle,
            hasManeuver = maneuver != null,
            nextManeuverType = next?.cpManeuverType,
            nextRoadName = next?.cueRoadName,
            nextExitAngle = next?.exitAngle,
            nextExitInfo = next?.exitInfo,
        )
        val roundabout = maneuver?.takeIf { it.isRoundabout }
            ?.let { Triple(it.index, it.cpManeuverType, it.exitAngle) }
        if (roundabout != reportedRoundabout) {
            reportedRoundabout = roundabout
            if (roundabout != null) {
                DiagnosticJournal.record(
                    DiagnosticJournal.Channel.SESSION, "ocbm_roundabout",
                    "type" to roundabout.second, "exitAngle" to roundabout.third,
                    "spokes" to maneuver.entryAngles.size,
                )
            }
        }
        val link = index?.let(linkedLanes::get)
        val visible = if (state.canShowLanes && !endPending) lanes.visibleLanes(link) else emptyList()
        if (!reportedVisibleLanes && visible.isNotEmpty()) {
            reportedVisibleLanes = true
            DiagnosticJournal.record(DiagnosticJournal.Channel.SESSION, "ocbm_lanes_visible", "count" to visible.size)
        }
        NavigationStateManager.publishOcbm(state.copy(lanes = visible), lanes.status(link))
    }

    @Synchronized
    fun clearPhone() = clearRoute()

    @Synchronized
    fun close() {
        stopped = true
        clearRoute()
    }

    private fun clearRoute() {
        endPending = false
        timer.removeCallbacks(endRoute)
        current = null
        reportedRoundabout = null
        maneuvers.clear()
        linkedLanes.clear()
        lanes.clear()
        summary = NavigationState()
        NavigationStateManager.publishOcbm(summary, lanes.status())
    }

    private fun JSONObject.int(key: String): Int? = (opt(key) as? Number)?.toInt()
    private fun JSONObject.index(key: String): Int? = int(key)?.takeIf { it in 0..0xffff }
}
