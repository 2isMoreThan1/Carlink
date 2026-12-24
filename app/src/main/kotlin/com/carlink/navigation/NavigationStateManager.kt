package com.carlink.navigation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.carlink.logging.Logger
import com.carlink.logging.logInfo
import com.carlink.logging.logNavi
import com.carlink.logging.logWarn
import com.carlink.navigation.compose.ComposedIconStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Accumulated navigation state from incremental NaviJSON updates.
 *
 * The adapter sends partial JSON updates (1-5 fields per message, ~100-500ms apart).
 * This data class holds the merged state across all updates until a flush (NaviStatus=0).
 *
 * Next-step fields are populated when the adapter firmware sends a double-maneuver burst
 * (two maneuver messages within ~50ms). The first message is the current maneuver, the
 * second is the upcoming maneuver preview. Without burst detection the second would
 * overwrite the first, showing the wrong road name on the cluster.
 */
data class NavigationState(
    val status: Int = 0, // 0=idle, 1=active; the adapter also uses 2 as an inactive signal
    val maneuverType: Int = 0, // CPManeuverType 0-53
    val orderType: Int = 0, // 0=continue, 1=turn, 2=exit, 3=roundabout, 4=uturn, 5=keepLeft, 6=keepRight
    val roadName: String? = null,
    val remainDistance: Int = 0, // Meters to next maneuver
    val distanceToDestination: Int = 0, // Total meters remaining
    val timeToDestination: Int = 0, // Seconds to destination
    val destinationName: String? = null,
    val appName: String? = null, // "Apple Maps" etc.
    val turnAngle: Int = 0, // Turn angle in degrees
    val turnSide: Int = 0, // 0=right-hand driving, 1=left-hand driving
    val junctionType: Int = 0, // 0=intersection, 1=roundabout
    val roundaboutExit: Int = 0, // NaviRoundaboutExit (1-19, 0=not roundabout)
    // Driver-relative roundabout exit angle (iAP2 0x000b for CarPlay, NaviTurnAngle for AA),
    // signed degrees. Null when unavailable — drives the directional `..._WITH_ANGLE` Maneuver
    // for the VCUNH1 cluster (see ManeuverMapper.roundaboutExitAngleAndroidx). Distinct from
    // [turnAngle]: nullable so "absent" is not confused with a genuine 0° (straight) exit.
    val exitAngle: Int? = null,
    // Next-step fields — from firmware double-maneuver burst
    val nextManeuverType: Int? = null,
    val nextOrderType: Int? = null,
    val nextRoadName: String? = null,
    val nextTurnAngle: Int? = null,
    val nextJunctionType: Int? = null,
    val nextRoundaboutExit: Int? = null,
    val nextExitAngle: Int? = null,
    val hasManeuver: Boolean = false,
    val hasManeuverDistance: Boolean = false,
    val projectionReset: Boolean = false,
    val routeManeuver: Iap2ManeuverData? = null,
    val nextExitInfo: String? = null,
    val lanes: List<LaneHint> = emptyList(),
) {
    val isActive: Boolean get() = status == 1
    val isIdle: Boolean get() = status == 0
    val hasNextStep: Boolean get() = nextManeuverType != null

    internal val stepCue: String? get() = exitCue(routeManeuver?.exitInfo, roadName)
    internal val nextStepCue: String? get() = exitCue(nextExitInfo, nextRoadName)

    private fun exitCue(exitInfo: String?, road: String?): String? {
        val exit = exitInfo?.takeIf { it.isNotBlank() } ?: return road
        val label = if (exit.startsWith("Exit ", ignoreCase = true)) exit else "Exit $exit"
        return when {
            road.isNullOrBlank() || road.equals(exit, ignoreCase = true) -> label
            road.equals(label, ignoreCase = true) || road.startsWith("$label ", ignoreCase = true) -> road
            else -> "$label · $road"
        }
    }

    internal val hasGuidance: Boolean get() = isActive && hasManeuver
    internal val isEndManeuver: Boolean get() = hasGuidance && (maneuverType == 10 || maneuverType == 27)
    internal val isAtDestination: Boolean
        get() = hasGuidance && hasManeuverDistance && remainDistance == 0 &&
            (maneuverType == 12 || maneuverType == 24 || maneuverType == 25)
    internal val canShowLanes: Boolean get() = hasGuidance && !isEndManeuver && !isAtDestination
}

/**
 * Manages navigation state from CarPlay NaviJSON messages.
 *
 * Thread safety: Called from USB read thread, publishes via StateFlow (thread-safe).
 * Merge strategy:
 * - Incremental: new fields merge into existing state
 * - Flush: NaviStatus=0 clears all state
 *
 * Burst detection: The CPC200-CCPA adapter firmware sends a double-maneuver burst
 * (two maneuver messages within 0.3–4ms) for transient maneuvers like depart and
 * merge. The first message is the current maneuver, the second is the upcoming
 * preview. Without detection the second overwrites the first, causing the cluster
 * to display the wrong road name. Bursts are detected by timestamp — a maneuver
 * message arriving within [BURST_THRESHOLD_MS] of a previous one is routed to the
 * next-step fields instead of overwriting current.
 */
object NavigationStateManager {
    private val _state = MutableStateFlow(NavigationState())
    val state: StateFlow<NavigationState> = _state.asStateFlow()

    /** Burst window: two maneuver messages within this threshold are current + next. */
    private const val BURST_THRESHOLD_MS = 50L

    // Resolve the authority Templates Host uses, which can belong to this app or
    // the sideloaded HUD companion depending on the installed distribution.
    private const val CLUSTER_ICON_PROVIDER_AUTHORITY =
        "com.google.android.apps.automotive.templates.host.ClusterIconContentProvider"

    /** Timestamp (elapsedRealtime) of the last maneuver-bearing message. */
    private var lastManeuverMs = 0L

    private val laneGuidance = LaneGuidanceFeed()
    private var ocbmLaneStatus: String? = null

    @Synchronized
    internal fun laneGuidanceStatus(): String = ocbmLaneStatus ?: laneGuidance.status()

    @Synchronized
    internal fun publishOcbm(state: NavigationState, laneStatus: String) {
        ocbmLaneStatus = laneStatus
        _state.value = state
    }

    private var currentWireIndex: Int? = null
    private var rejectedPlan: Iap2RouteData? = null

    /**
     * Latest AA maneuver icon received via MEDIA_DATA sub-type 201.
     * Null when no icon available (CarPlay mode, or before first icon arrives).
     * The adapter sends the icon PNG ~1s before/with each NaviJSON maneuver update.
     */
    @Volatile
    var currentManeuverIcon: Bitmap? = null
        private set

    /** Content hash of the current icon to avoid redundant BitmapFactory decodes. */
    private var currentIconHash = 0

    /** Null until checked; then true when the cluster icon provider can be resolved by this app. */
    @Volatile
    private var isClusterIconProviderAvailable: Boolean? = null

    /**
     * True on the GM VCU/VCUNH1 (CT5, AAOS 14) cluster, where the QNX safety-domain VM renders a
     * native Altia sprite from the Maneuver enum and MASKS the app bitmap/URI. When set, the
     * AA-bitmap cluster-icon path is dead, so [canUseAaManeuverIcon] returns false and any pending
     * icon is dropped. Set once from [com.carlink.CarlinkManager] init via [setClusterEnumOnly].
     * BEST-EFFORT / UNTESTED — keyed on [com.carlink.platform.PlatformDetector.PlatformInfo.isVcuCluster].
     */
    @Volatile
    private var clusterEnumOnly: Boolean = false

    /**
     * Resolve whether Templates Host's ClusterIconContentProvider authority is actually
     * available to this app. Play builds cannot ship our shim with that authority, so AA
     * bitmap icons must be disabled when the authority cannot be resolved at runtime.
     *
     * Called once from [com.carlink.CarlinkManager] init.
     */
    fun initialize(context: Context) {
        if (isClusterIconProviderAvailable != null) return

        synchronized(this) {
            if (isClusterIconProviderAvailable != null) return

            val appContext = context.applicationContext
            val providerInfo =
                try {
                    @Suppress("DEPRECATION")
                    appContext.packageManager.resolveContentProvider(CLUSTER_ICON_PROVIDER_AUTHORITY, 0)
                } catch (e: Exception) {
                    logWarn(
                        "[NAVI_ICON] Failed to resolve $CLUSTER_ICON_PROVIDER_AUTHORITY: ${e.message}",
                        tag = Logger.Tags.NAVI,
                    )
                    null
                }

            val isAccessible =
                providerInfo != null &&
                    (providerInfo.packageName == appContext.packageName || providerInfo.exported)

            isClusterIconProviderAvailable = isAccessible

            if (isAccessible) {
                logInfo(
                    "[NAVI_ICON] Cluster icon provider available via ${providerInfo.packageName} " +
                        "(exported=${providerInfo.exported}) — AA maneuver bitmaps enabled",
                    tag = Logger.Tags.NAVI,
                )
            } else {
                dropCurrentManeuverIcon()
                logWarn(
                    "[NAVI_ICON] Cluster icon provider unavailable — AA maneuver bitmaps disabled; " +
                        "falling back to type-based maneuver icons",
                    tag = Logger.Tags.NAVI,
                )
            }
        }
    }

    /**
     * Declare whether this is an enum-only cluster (VCU/VCUNH1) where app maneuver bitmaps are
     * masked. Called once from [com.carlink.CarlinkManager] init. Drops any current icon so the
     * dead AA-bitmap path goes inert immediately.
     */
    fun setClusterEnumOnly(value: Boolean) {
        clusterEnumOnly = value
        if (value) dropCurrentManeuverIcon()
    }

    /** True unless this is an enum-only cluster OR we confirmed the provider is unavailable. */
    fun canUseAaManeuverIcon(): Boolean = !clusterEnumOnly && isClusterIconProviderAvailable != false

    internal fun hasHudArtworkProvider(): Boolean = !clusterEnumOnly && isClusterIconProviderAvailable == true

    private fun dropCurrentManeuverIcon() {
        val hadIcon = currentManeuverIcon != null || currentIconHash != 0
        currentManeuverIcon = null
        currentIconHash = 0
        if (hadIcon) {
            ManeuverMapper.clearCache()
        }
    }

    private fun orderTypeToCpManeuverType(orderType: Int, turnSide: Int, roundaboutExit: Int): Int {
        // Firmware bug: the AA NaviOrderType lookup table is lossy — several roundabout
        // maneuvers collapse to orderType=16 (STRAIGHT) or other non-roundabout types.
        // When roundaboutExit > 0, the phone IS navigating a roundabout regardless of
        // what orderType says. Override to the correct roundabout-exit cpType.
        if (roundaboutExit > 0 && orderType !in intArrayOf(13, 14, 15)) {
            return 27 + roundaboutExit.coerceIn(1, 19)
        }

        return when (orderType) {
            0  -> 5                                          // MERGE → followRoad
            1  -> 11                                         // DEPART → proceedToRoute
            2  -> when (turnSide) {                          // DESTINATION → arrived (live: proto 19 → orderType=2)
                1 -> 24                                      //   turnSide=1 (left) → arrivedLeft
                2 -> 25                                      //   turnSide=2 (right) → arrivedRight
                else -> 12                                   //   unspecified → arrived
            }
            4  -> 3                                          // NAME_CHANGE → straight
            5  -> if (turnSide == 1) 49 else 50              // SLIGHT_TURN → slightLeft/Right
            6  -> if (turnSide == 1) 1 else 2                // TURN → left/right
            7  -> if (turnSide == 1) 47 else 48              // SHARP_TURN → sharpLeft/Right
            8  -> 4                                          // U_TURN → uTurn
            9  -> 9                                          // ON_RAMP → rampOn
            10 -> if (turnSide == 1) 22 else 23              // OFF_RAMP → rampOffLeft/Right
            11 -> if (turnSide == 1) 52 else 53              // FORK → changeHwyLeft/Right
            13 -> 6                                          // ROUNDABOUT_ENTER
            14 -> 7                                          // ROUNDABOUT_EXIT
            15 -> 27 + roundaboutExit.coerceIn(1, 19)       // ROUNDABOUT_E&E → exit 1-19
            16 -> 3                                          // STRAIGHT
            18 -> 15                                         // FERRY_BOAT → enterFerry
            19 -> 15                                         // FERRY_TRAIN → enterFerry
            21 -> 12                                         // DESTINATION → arrived
            else -> {
                logWarn("[NAVI] Unknown NaviOrderType=$orderType turnSide=$turnSide", tag = Logger.Tags.NAVI)
                5
            }
        }
    }

    /**
     * Applies adapter guidance. A route plan can supply an indexed maneuver or
     * enrich a live maneuver. A distance update cannot select a different street.
     */
    @Synchronized
    internal fun onNaviJson(
        payload: Map<String, Any>,
        guidance: Iap2RouteGuidanceState? = null,
        route: Iap2RouteData? = ComposedIconStore.currentRoute(),
        receivedAtMs: Long = SystemClock.elapsedRealtime(),
        newRoute: Boolean = false,
    ) {
        if (payload.isEmpty()) return
        ocbmLaneStatus = null
        if (newRoute) laneGuidance.clear()

        val naviStatus = (payload["NaviStatus"] as? Number)?.toInt()
        if (naviStatus == 0 || naviStatus == 2) {
            resetRoute(projectionReset = false)
            return
        }

        val rawFrame = payload["_iap2"] as? String
        if (payload["kind"] == "laneGuidance" || (rawFrame != null && Iap2LaneParser.isLaneFrame(rawFrame))) {
            if (payload["kind"] == "laneGuidance") {
                laneGuidance.accept(payload)
            } else {
                rawFrame?.let(Iap2LaneParser::parse)?.let(laneGuidance::accept)
            }
            val previous = _state.value
            if (previous.canShowLanes) _state.value = previous.copy(lanes = laneGuidance.visibleLanes())
            return
        }

        val previous = _state.value
        val priorIndex = currentWireIndex
        val wireIndex = guidance?.currentManeuverIdx
        if (wireIndex != null) currentWireIndex = wireIndex
        val changedIndex = wireIndex != null && priorIndex != null && wireIndex != priorIndex

        val orderType = (payload["NaviOrderType"] as? Number)?.toInt()
        val turnSide = (payload["NaviTurnSide"] as? Number)?.toInt() ?: previous.turnSide
        val roundaboutExit = (payload["NaviRoundaboutExit"] as? Number)?.toInt()
        val liveType = (payload["NaviManeuverType"] as? Number)?.toInt()
            ?: orderType?.let { orderTypeToCpManeuverType(it, turnSide, roundaboutExit ?: previous.roundaboutExit) }
        val liveRoad = (payload["NaviRoadName"] as? String)?.takeIf { it.isNotBlank() }
        val isNewLiveInstruction = liveType != null &&
            (liveType != previous.maneuverType || (liveRoad != null && liveRoad != previous.roadName))

        val count = guidance?.maneuverCount
        if (route != null && count != null && route.maneuvers.size != count) rejectedPlan = route
        val plan = route?.takeUnless { it === rejectedPlan }
        val indexed = wireIndex?.let { plan?.maneuverAt(it) }
        val indexedNext = indexed?.let { plan?.maneuverAt(guidance.nextManeuverIdx ?: (it.index + 1)) }
        val matchesCurrent = indexed?.matches(liveType, liveRoad) == true
        val matchesPreview = !matchesCurrent && indexedNext?.matches(liveType, liveRoad) == true
        if (indexed != null && !matchesCurrent && !matchesPreview) rejectedPlan = plan
        val burstPreview = indexed == null && previous.hasManeuver && !changedIndex && isNewLiveInstruction &&
            lastManeuverMs > 0 && receivedAtMs - lastManeuverMs in 0 until BURST_THRESHOLD_MS
        val preview = matchesPreview || burstPreview
        if (liveType != null && !preview) lastManeuverMs = receivedAtMs

        val planned = indexed?.takeIf { matchesCurrent || matchesPreview }
        val currentType = planned?.cpManeuverType ?: liveType?.takeUnless { preview }
        val moved = changedIndex || (planned != null && previous.routeManeuver?.index != planned.index) ||
            (!preview && isNewLiveInstruction)
        val confirmed = planned
            ?: if (indexed == null && !preview && liveType != null && liveRoad != null) {
                plan?.maneuvers?.singleOrNull { it.matches(liveType, liveRoad) }
            } else {
                previous.routeManeuver?.takeIf { old ->
                    !moved && plan?.maneuverAt(old.index) === old && old.matches(liveType.takeUnless { preview }, liveRoad.takeUnless { preview })
                }
            }

        val distance = guidance?.distanceToNextManeuverMeters
            ?: (payload["NaviRemainDistance"] as? Number)?.toInt()?.takeUnless { preview }
        val angle = (payload["NaviTurnAngle"] as? Number)?.toInt()
        val next = indexedNext.takeIf { planned != null }
        val keepPreview = !moved && planned == null
        val nextType = next?.cpManeuverType ?: if (preview) liveType else previous.nextManeuverType.takeIf { keepPreview }
        val nextRoad = next?.cueRoadName ?: if (preview) liveRoad else previous.nextRoadName.takeIf { keepPreview }
        val nextAngle = next?.exitAngle ?: if (preview) angle else previous.nextExitAngle.takeIf { keepPreview }
        val nextExit = next?.exitInfo ?: previous.nextExitInfo.takeIf { keepPreview && !preview }

        laneGuidance.onGuidance(
            index = guidance?.laneGuidanceCurrentIndex
                ?: (payload["laneGuidanceCurrentIndex"] as? Number)?.toInt()?.takeIf { it in 0..0xffff },
            showing = guidance?.laneGuidanceShowing ?: when (val show = payload["presentLaneGuidance"]) {
                is Boolean -> show
                0 -> false
                1 -> true
                else -> null
            },
            maneuverChanged = changedIndex || (!preview && isNewLiveInstruction),
        )

        val nextState =
            previous.copy(
                status = naviStatus ?: previous.status,
                projectionReset = false,
                maneuverType = currentType ?: previous.maneuverType,
                hasManeuver = currentType != null || (previous.hasManeuver && !changedIndex),
                routeManeuver = confirmed,
                orderType = orderType?.takeUnless { preview } ?: previous.orderType,
                roadName = liveRoad.takeUnless { preview } ?: planned?.cueRoadName ?: previous.roadName.takeUnless { moved },
                remainDistance = distance ?: if (moved) 0 else previous.remainDistance,
                hasManeuverDistance = distance != null || (!moved && previous.hasManeuverDistance),
                distanceToDestination =
                    guidance?.distanceRemainingMeters
                        ?: (payload["NaviDistanceToDestination"] as? Number)?.toInt() ?: previous.distanceToDestination,
                timeToDestination = (payload["NaviTimeToDestination"] as? Number)?.toInt() ?: previous.timeToDestination,
                destinationName = (payload["NaviDestinationName"] as? String)?.takeIf { it.isNotBlank() } ?: previous.destinationName,
                appName = (payload["NaviAPPName"] as? String)?.takeIf { it.isNotBlank() } ?: previous.appName,
                turnAngle = angle?.takeUnless { preview } ?: if (moved) 0 else previous.turnAngle,
                turnSide = turnSide,
                junctionType = (payload["NaviJunctionType"] as? Number)?.toInt()?.takeUnless { preview }
                    ?: if (moved) 0 else previous.junctionType,
                roundaboutExit = roundaboutExit?.takeUnless { preview } ?: if (moved) 0 else previous.roundaboutExit,
                exitAngle = confirmed?.exitAngle ?: angle?.takeUnless { preview } ?: previous.exitAngle.takeUnless { moved },
                nextManeuverType = nextType,
                nextOrderType = if (preview) orderType else previous.nextOrderType.takeUnless { moved },
                nextRoadName = nextRoad,
                nextTurnAngle = if (preview) angle else previous.nextTurnAngle.takeUnless { moved },
                nextJunctionType = if (preview) (payload["NaviJunctionType"] as? Number)?.toInt()
                    else previous.nextJunctionType.takeUnless { moved },
                nextRoundaboutExit = if (preview) roundaboutExit else previous.nextRoundaboutExit.takeUnless { moved },
                nextExitAngle = nextAngle,
                nextExitInfo = nextExit,
            )
        val lanes = if (nextState.canShowLanes) laneGuidance.visibleLanes() else emptyList()
        _state.value = nextState.copy(lanes = lanes)
        logNavi {
            "[NAVI] index=$wireIndex type=${_state.value.maneuverType} preview=$preview distance=${_state.value.remainDistance}"
        }
    }

    /**
     * Process an incoming AA maneuver icon (MEDIA_DATA sub-type 201).
     *
     * Called from USB read thread. Decodes PNG to Bitmap only when content changes
     * (compared by array contentHashCode to skip redundant decodes for repeated icons).
     *
     * @param imageData Raw PNG bytes from the adapter
     */
    fun onNaviImage(imageData: ByteArray) {
        if (!canUseAaManeuverIcon()) {
            dropCurrentManeuverIcon()
            return
        }

        val hash = imageData.contentHashCode()
        if (hash == currentIconHash && currentManeuverIcon != null) {
            logNavi { "[NAVI_ICON] Same icon (hash=$hash, ${imageData.size}B) — skipped decode" }
            return
        }

        val bitmap = BitmapFactory.decodeByteArray(imageData, 0, imageData.size)
        if (bitmap != null) {
            currentManeuverIcon = bitmap
            currentIconHash = hash
            // Evict maneuver cache so next buildManeuver() picks up the new icon
            ManeuverMapper.clearCache()
            logInfo(
                "[NAVI_ICON] Decoded AA maneuver icon: ${bitmap.width}x${bitmap.height}, " +
                    "${imageData.size}B, hash=$hash",
                tag = Logger.Tags.NAVI,
            )
        } else {
            logWarn(
                "[NAVI_ICON] Failed to decode AA maneuver icon (${imageData.size}B, hash=$hash)",
                tag = Logger.Tags.NAVI,
            )
        }
    }

    /** Clear state when projection disconnects or the cluster binding is reset. */
    @Synchronized
    fun clear() = resetRoute(projectionReset = true)

    private fun resetRoute(projectionReset: Boolean) {
        lastManeuverMs = 0
        currentWireIndex = null
        rejectedPlan = null
        ocbmLaneStatus = null
        laneGuidance.clear()
        dropCurrentManeuverIcon()
        ManeuverMapper.clearCache()
        ComposedIconStore.clear()
        com.carlink.navigation.compose.ManeuverIconDebugDumper.resetSession()
        _state.value = NavigationState(projectionReset = projectionReset)
    }
}
