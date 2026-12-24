package com.carlink

import android.app.Activity
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.edit
import com.carlink.BuildConfig
import com.carlink.audio.DualStreamAudioManager
import com.carlink.audio.MicrophoneCaptureManager
import com.carlink.diagnostics.CrashReporter
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.diagnostics.DiagnosticSession
import com.carlink.diagnostics.LiveDiagnostics
import com.carlink.diagnostics.UsbLogExport
import com.carlink.gnss.GnssForwarder
import com.carlink.input.SteeringWheelKeyMapper
import com.carlink.input.VehicleKeyRouter
import com.carlink.input.VoiceAssistBridge
import com.carlink.logging.Logger
import com.carlink.logging.logDebug
import com.carlink.logging.logError
import com.carlink.logging.logInfo
import com.carlink.logging.logVideoUsb
import com.carlink.logging.logWarn
import com.carlink.media.CarlinkMediaBrowserService
import com.carlink.media.MediaSessionManager
import com.carlink.navigation.NavigationStateManager
import com.carlink.ocbm.HostInstanceNonce
import com.carlink.ocbm.OcbmPhones
import com.carlink.ocbm.OcbmProjectionDriver
import com.carlink.ocbm.OcbmUsbTransport
import com.carlink.ocbm.OemIcon
import com.carlink.phone.CallState
import com.carlink.phone.CallStateTracker
import com.carlink.platform.AudioConfig
import com.carlink.platform.NightModeSync
import com.carlink.platform.PlatformDetector
import com.carlink.platform.ProjectionAppearance
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.AdapterDriver
import com.carlink.protocol.AudioCommand
import com.carlink.protocol.AudioDataMessage
import com.carlink.protocol.AudioRoutingState
import com.carlink.protocol.BluetoothPairedListMessage
import com.carlink.protocol.BoxSettingsMessage
import com.carlink.protocol.CommandMapping
import com.carlink.protocol.CommandMessage
import com.carlink.protocol.InfoMessage
import com.carlink.protocol.KnownDevices
import com.carlink.protocol.MediaDataMessage
import com.carlink.protocol.MediaType
import com.carlink.protocol.Message
import com.carlink.protocol.MessageSerializer
import com.carlink.protocol.MultiTouchAction
import com.carlink.protocol.NaviFocusMessage
import com.carlink.protocol.PeerBluetoothAddressMessage
import com.carlink.protocol.PhaseMessage
import com.carlink.protocol.PhoneType
import com.carlink.protocol.PluggedMessage
import com.carlink.protocol.ProjectionDriver
import com.carlink.protocol.SessionTokenMessage
import com.carlink.protocol.StatusValueMessage
import com.carlink.protocol.StreamPurpose
import com.carlink.protocol.UnknownMessage
import com.carlink.protocol.UnpluggedMessage
import com.carlink.protocol.VideoStreamingSignal
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.MicSourceConfig
import com.carlink.ui.settings.WiFiBandConfig
import com.carlink.usb.UsbAuthorization
import com.carlink.usb.UsbDeviceWrapper
import com.carlink.util.AppExecutors
import com.carlink.util.LogCallback
import com.carlink.video.H264Renderer
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Main Carlink Manager
 *
 * Central orchestrator for the Carlink native application:
 * - USB device lifecycle management
 * - Protocol communication via AdapterDriver
 * - Video rendering via H264Renderer
 * - Audio playback via DualStreamAudioManager
 * - Microphone capture for Siri/calls
 * - MediaSession integration for AAOS
 * - NavigationStateManager bootstrap (see `init { NavigationStateManager.initialize(context.applicationContext) }`)
 *   which enables cluster-navigation routing for NAVI_JSON/NAVI_IMAGE messages.
 * - CarlinkMediaBrowserService foreground-service lifecycle: CONNECTING/STREAMING start the
 *   FGS via `CarlinkMediaBrowserService.startConnectionForeground`, DISCONNECTED stops it
 *   via `stopConnectionForeground` (see [updateMediaSessionState]).
 * - GnssForwarder start/stop driven by `config.gpsForwarding` — started at STREAMING and
 *   on PLUGGED (START_GNSS_REPORT), stopped in stop()/release()/handleError()
 *   (NOT stopped in rebootAdapter — minor leak; reboot already implies disconnect, so low-impact).
 * - Auto-reconnect with exponential backoff and Pattern A / Pattern B / Pattern C status
 *   escalation (defined inline near the SHORT_SESSION_* constants; see [scheduleReconnect]
 *   and [handleError]).
 * - Device-management surface: DevList merging from BoxSettings, [forgetDevice],
 *   [connectToDevice] (targeted AutoConnect_By_BtAddress), [refreshDeviceList].
 * - Cluster-navigation gating: NAVI_JSON / NAVI_IMAGE are dropped unless
 *   `AdapterConfigPreference.getClusterNavigationSync()` returns true at message time
 *   (read per-message, not cached — see sites in [processMediaMetadata]).
 */
class CarlinkManager(
    private val context: Context,
    initialConfig: AdapterConfig = AdapterConfig.DEFAULT,
    /**
     * MediaSession manager owned by [MainActivity] (app-scope lifetime). Injected so the
     * underlying Media3 [androidx.media3.session.MediaLibrarySession] survives tier-2
     * CarlinkManager rebuilds (e.g. Apply in AdapterConfigurationDialog). Without this
     * injection, each rebuild would release + recreate the session, triggering
     * `onSessionDestroyed` on CarLauncher's MediaControllerCompat — CarLauncher then
     * fails to rebind to the new session token and the homescreen Media card renders
     * blank until a full package reinstall. Diagnosis captured 2026-04-23 (see
     * `/Users/zeno/Downloads/carlink_diagnostics/` snapshot diff). Null when Bluetooth
     * audio mode is selected (no AAOS media source advertised).
     */
    injectedMediaSessionManager: MediaSessionManager? = null,
) {
    init {
        NavigationStateManager.initialize(context.applicationContext)
        if (BuildConfig.DEBUG) {
            com.carlink.navigation.compose.ManeuverIconDebugDumper.enable(context.applicationContext)
        }
        // Enable the runtime composer (D16). Without this, lookups return null and the
        // existing static-XML / AA-bitmap paths handle the cluster icon — same behavior as
        // before D16. Turning this ON activates the per-route precompose + cluster icon
        // override pipeline. Validation pathway: PNGs written by ManeuverIconDebugDumper
        // continue regardless of this flag.
        com.carlink.navigation.compose.ComposedIconStore.setEnabled(true)

        // VCU/VCUNH1 (CT5, AAOS 14) enum-only cluster gate. There the cluster is a separate QNX
        // safety-domain VM that renders a native Altia sprite from the Maneuver enum and MASKS the
        // app bitmap/URI (see documents/reference/gminfo/projection/cluster_maneuver_mapping.md §0/§4).
        // The roundabout WITH_ANGLE refinement (ManeuverMapper) still feeds that enum, but the
        // per-maneuver bitmap compose and the AA-bitmap shim are dead work there — skip both.
        // BEST-EFFORT / UNTESTED detection (no VCUNH1 hardware); harmless elsewhere (default off).
        val clusterIsEnumOnly = PlatformDetector.detect(context).isVcuCluster()
        if (clusterIsEnumOnly) {
            com.carlink.navigation.compose.ComposedIconStore.setBitmapComposeEnabled(false)
            NavigationStateManager.setClusterEnumOnly(true)
        }
    }

    // Config can be updated when actual surface dimensions are known
    private var config: AdapterConfig = initialConfig
    private val customProjectionAspectRatio: Float? =
        if (initialConfig.userSelectedResolution && initialConfig.width > 0 && initialConfig.height > 0) {
            initialConfig.width.toFloat() / initialConfig.height
        } else null
    private val _projectionAspectRatio = MutableStateFlow(customProjectionAspectRatio)
    internal val projectionAspectRatio = _projectionAspectRatio.asStateFlow()

    companion object {
        private const val USB_WAIT_PERIOD_MS = 3000L
        private const val PAIR_TIMEOUT_MS = 15000L

        // Settle window after the DisconnectPhone + CloseDongle teardown pair sent at the
        // top of every connect. Must exceed the adapter's CMD_STOP_PHONE_CONNECTION
        // use-time or the init sequence races the teardown and the Open() is dropped
        // (symptom: "no initial response from adapter" ~15s later).
        // Measured envelope: 277-287ms on GM AAOS, 229ms on the AAOS emulator.
        // 350ms = worst observed (287ms) + ~20% headroom. Cost is 350ms added to every
        // connect, which is invisible next to the adapter's own multi-second boot.
        private const val ADAPTER_TEARDOWN_SETTLE_MS = 350L

        // findDevice() poll budget: USB_WAIT_PERIOD_MS * FIND_DEVICE_MAX_ATTEMPTS.
        // Sized for the ignition-on case where the head unit powers the USB port and the
        // CPC200 boots concurrently with the app: the dongle can take >30s to enumerate
        // from cold, so the historical 10-attempt (30s) budget expired before the adapter
        // appeared and start() dead-ended on "Adapter not found" with no retry scheduled.
        private const val FIND_DEVICE_MAX_ATTEMPTS = 20



        // Surface debouncing - wait for size to stabilize before updating codec
        private const val SURFACE_DEBOUNCE_MS = 150L

        // AA MOVE rate-limit interval (~60 fps budget).
        //
        // IMPORTANT — different semantics from AutoKit despite the shared 17 ms number:
        // AutoKit uses 17 ms as a STATIONARY-FINGER MOVE REPEATER: on DOWN it starts a
        // periodic timer that keeps re-sending the captured-at-DOWN position every
        // 17 ms until UP cancels it, so the phone keeps receiving MOVE updates even
        // when the finger is not moving. AutoKit does NOT rate-limit OS-delivered
        // MotionEvents — every ACTION_MOVE is sent to USB immediately.
        //
        // carlink_native uses 17 ms as the OPPOSITE: a rate-limit on OS-delivered
        // MOVE events (skip a MOVE send when <17 ms has elapsed since the previous
        // one). This caps the per-second packet rate but does NOT emit the synthetic
        // stationary-finger repeats AutoKit does. If AA ever drops projection on
        // long stationary touches, implementing AutoKit's repeater pattern may be
        // required.
        //
        // Wire-format cross-reference (verified against the AutoKit implementation):
        // type 0x05 SingleTouch, 16-byte payload, action codes 14/15/16 for
        // DOWN/MOVE/UP, coordinates normalized to 0-10000, flag word at offset 12
        // packs encoderType | (offScreen << 16). See [MessageSerializer.serializeSingleTouch].
        //
        // Applies only to the AA path (type 0x05 SingleTouch); CarPlay sessions use
        // 0x17 MultiTouch and do not consult this constant. 2026-04-20 UI_TOUCH traces
        // (2 CarPlay sessions, ~100min) show pointers=1 on every event; zero multi-touch.
        private const val AA_TOUCH_THROTTLE_NS = 17_000_000L



        // Hold time used when synthesising a Siri button TAP for entry points that have no
        // release edge (currently the AAOS assistant session). See
        // [invokeSiriTap]. 120 ms is at the short end of a deliberate human button tap and
        // well inside CarPlay's tap-vs-hold boundary, so the phone treats it as
        // tap-to-talk (Siri keeps listening) rather than push-to-talk (Siri stops on
        // release). Cancelable: the release is launched on the manager scope.
        private const val SIRI_TAP_HOLD_MS = 120L
    }

    /**
     * Connection state enum.
     */
    enum class State {
        DISCONNECTED,
        CONNECTING,
        DEVICE_CONNECTED,
        STREAMING,
    }

    /**
     * Media metadata information.
     */
    data class MediaInfo(
        val songTitle: String?,
        val songArtist: String?,
        val albumName: String?,
        val appName: String?,
        val albumCover: ByteArray?,
        val duration: Long,
        val position: Long,
        val isPlaying: Boolean,
    )

    /**
     * Information about a paired device from the adapter's DevList.
     */
    data class DeviceInfo(
        val btMac: String,
        val name: String,
        val type: String, // "CarPlay", "AndroidAuto", "HiCar"
        val lastConnected: String? = null, // timestamp (CarPlay only)
        val rfcomm: String? = null, // RFCOMM channel (CarPlay only)
    )

    interface Callback {
        fun onHostUIPressed()

        /** Called when the renderer or layout may need to switch projection mode. */
        fun onPhoneTypeChanged(phoneType: PhoneType) {}
    }

    internal data class SessionState(
        val state: State = State.DISCONNECTED,
        val statusText: String = "Connect Adapter",
        val phoneType: PhoneType? = null,
        val wifi: Int? = null,
        val connectedBtMac: String? = null,
    )

    /**
     * AA center-crop parameters for SurfaceView oversize/clip layout and touch remapping.
     * Null when not applicable (CarPlay, 16:9 display, or no config yet).
     */
    data class AaCropParams(
        val tierWidth: Int,
        val tierHeight: Int,
        val contentWidth: Int,
        val contentHeight: Int,
        val cropLeft: Int,
        val cropTop: Int,
    )

    // Coroutine scope for async operations
    private val scope = CoroutineScope(Dispatchers.Main)
    @Volatile private var released = false
    private var releaseJob: Job? = null

    private val _session = MutableStateFlow(SessionState())
    internal val session = _session.asStateFlow()
    val state: State get() = _session.value.state

    /**
     * True while a [start] attempt is in flight.
     *
     * [start] is reachable from five independent places — the Compose surface callback, the
     * USB attach broadcast, `onNewIntent`, the reconnect backoff, and the display-mode
     * rebuild — and before this guard each of them could run a full connect concurrently.
     * Two concurrent connects means two `findDevice()` sweeps, two `openWithPermission()`
     * calls and therefore two stacked USB permission dialogs: the driver answers one, the other
     * is still waiting, and dismissing it reports "denied" to a connect attempt whose device is
     * in fact permitted. Duplicate attempts are dropped rather than queued: the in-flight one
     * is already doing the work.
     */
    private val connectInProgress = AtomicBoolean(false)

    /**
     * Call state of the projected phone, fed from the adapter's `CALL_STATUS` (MediaData
     * subtype 100) frames and its call-audio commands. Read by [routeVehicleKey] so the
     * end-call button can tell "reject a ringing call" from "leave the vehicle's mute
     * alone". Reset on every session teardown — a call cannot outlive its session.
     */
    private val callStateTracker = CallStateTracker()

    /** Current call state of the projected phone. [CallState.UNKNOWN] when nothing is known. */
    val callState: CallState get() = callStateTracker.effectiveSnapshot().state

    /**
     * Policy for steering-wheel keys. Owned here rather than by the activity because its
     * debounce and Siri-open state must survive the activity being recreated mid-press, and
     * because it has to be reset in lockstep with the session teardown below.
     */
    private val keyRouter = VehicleKeyRouter()

    /**
     * Siri entry point for callers outside this class — currently the AAOS assistant
     * session. Registered for this instance's whole lifetime and removed in [release];
     * see [VoiceAssistBridge] for why the indirection is needed.
     */
    private val siriTrigger =
        object : VoiceAssistBridge.SiriTrigger {
            override fun invokeSiriTap(source: String): Boolean = this@CarlinkManager.invokeSiriTap(source)

            override fun isProjectionActive(): Boolean = this@CarlinkManager.isProjectionActive
        }

    private fun updateCrashlyticsCallState(state: CallState, direction: String?) {
        CrashReporter.setKey("call_state", state.name)
        if (direction != null) CrashReporter.setKey("call_direction", direction)
        val source = callStateTracker.snapshot.source
        DiagnosticJournal.record(
            Channel.CALL,
            "call_state",
            "state" to state.name,
            "direction" to (direction ?: "UNKNOWN"),
            "source" to source,
        )
        LiveDiagnostics.lastCallState = "${state.name}/${direction ?: "UNKNOWN"} via $source"
    }

    init {
        // Publish the Siri entry point for callers that cannot hold a manager reference —
        // the assistant session is a system-bound service in no activity's scope.
        // Registering last-wins matches the rebuild order on a display-mode change: the new
        // manager registers, then the old one's release() finds it is no longer the
        // registered trigger and leaves it alone.
        VoiceAssistBridge.register(siriTrigger)
    }

    // Session-scoped unknown data counters — reset on connect, dumped on disconnect
    private var unknownMessageTypeCount = 0
    private var unknownMediaSubtypeCount = 0
    private var unknownCommandCount = 0
    private var unknownAudioCommandCount = 0
    private var unknownPhoneTypeCount = 0
    private var unknownBoxSettingsKeyCount = 0
    private val unknownMessageTypes = mutableSetOf<Int>()     // raw type IDs seen
    private val unknownMediaSubtypes = mutableSetOf<Int>()    // raw subtype IDs seen
    private val unknownCommandIds = mutableSetOf<Int>()       // raw command IDs seen
    private val unknownAudioCommandIds = mutableSetOf<Int>()  // raw audio cmd IDs seen

    // Video frame logging throttle — log every 30th frame to reduce logcat spam
    private var videoFrameCount = 0L

    // Callback
    private var callback: Callback? = null

    // USB
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    @Volatile private var usbDevice: UsbDeviceWrapper? = null
    @Volatile private var usbPermissionDeferred = false
    private val usbPermissionRetryPending = AtomicBoolean(false)
    private var lastUsbPermissionPromptMs: Long? = null

    // Wake lock to prevent CPU sleep during USB streaming
    // PARTIAL_WAKE_LOCK keeps CPU running but allows screen to turn off
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wakeLock: PowerManager.WakeLock =
        powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Carlink::UsbStreamingWakeLock",
        )

    // Protocol
    @Volatile private var adapterDriver: ProjectionDriver? = null
    @Volatile private var ocbmLanesRefused = false
    private var ocbmNonce = HostInstanceNonce.fresh()
    private val _ocbmPairing = MutableStateFlow<String?>(null)
    internal val ocbmPairing = _ocbmPairing.asStateFlow()
    private val _ocbmWiredOnly = MutableStateFlow<Boolean?>(null)
    internal val ocbmWiredOnly = _ocbmWiredOnly.asStateFlow()
    private val _ocbmPhones = MutableStateFlow<OcbmPhones?>(null)
    internal val ocbmPhones = _ocbmPhones.asStateFlow()
    private val ocbmPhoneNames by lazy {
        context.applicationContext.getSharedPreferences("carlink_ocbm_phone_names", Context.MODE_PRIVATE)
    }
    private val audioPriorityPrefs by lazy {
        context.applicationContext.getSharedPreferences("carlink_audio_priority", Context.MODE_PRIVATE)
    }
    internal val audioPriorityEnabled: Boolean
        get() = audioPriorityPrefs.getBoolean("enabled", false)

    internal fun setAudioPriorityEnabled(enabled: Boolean) {
        audioPriorityPrefs.edit { putBoolean("enabled", enabled) }
        (adapterDriver as? OcbmProjectionDriver)?.setAudioPriorityEnabled(enabled)
        DiagnosticJournal.record(
            Channel.AUDIO,
            "ocbm_audio_priority_changed",
            "enabled" to enabled,
            "activeOcbm" to (adapterDriver is OcbmProjectionDriver),
        )
    }

    private val projectionControlPrefs =
        context.applicationContext.getSharedPreferences("carlink_projection_controls", Context.MODE_PRIVATE)

    @Volatile internal var limitCarPlayWhileDriving = projectionControlPrefs.getBoolean("limit_while_driving", true)
        private set

    internal fun setCarPlayDrivingLimit(enabled: Boolean) {
        limitCarPlayWhileDriving = enabled
        projectionControlPrefs.edit { putBoolean("limit_while_driving", enabled) }
        (adapterDriver as? OcbmProjectionDriver)?.syncLimitedUi()
    }

    @Volatile private var drivingRestricted = true

    internal fun switchOcbmPhoneConnection(wiredOnly: Boolean) {
        val current = _ocbmWiredOnly.value ?: return
        if (current == wiredOnly || adapterDriver !is OcbmProjectionDriver) return
        if (callState != CallState.IDLE && callState != CallState.UNKNOWN) return
        _ocbmWiredOnly.value = null
        AdapterConfigPreference.getInstance(context).setOcbmWiredOnly(wiredOnly)
        scope.launch { restart() }
    }

    internal fun pairOcbm(expected: String) {
        (adapterDriver as? OcbmProjectionDriver)?.pair(expected)
    }

    // Video
    @Volatile private var h264Renderer: H264Renderer? = null
    @Volatile private var videoSurface: Surface? = null
    @Volatile private var videoForeground = true
    private var lastVideoDiscardWarningTime = 0L // Throttle discard warnings

    /** True once we've inferred phone type from video header (mid-session rejoin). */
    private var videoPhoneTypeInferred = false

    /** True when codec start is deferred until phone type is known (PLUGGED or video inference). */
    // Codec start decision sites — keep in sync:
    //   (1) initialize() debounce fires → startCodecIfDeferred (in the debounce callback
    //       around the `if (codecDeferred && currentPhoneType != null)` check).
    //   (2) PLUGGED CarPlay branch (~L1610-1612 — the `if (message.phoneType != ANDROID_AUTO)`
    //       guard before `startCodecIfDeferred()`).
    //   (3) videoProcessor fallback (~L2673-2675 — `if (codecDeferred) { startCodecIfDeferred() }`
    //       in createVideoProcessor.processVideoDirect). This is the actual codec-start path
    //       for mid-session rejoin; it fires earlier than the video-header keyframe-nudge block.
    //   (4) Keyframe nudge on video-header phone-type inference (~L2727 — the non-AA
    //       `scheduleDelayedKeyframe` branch). NOTE: this does NOT start the codec —
    //       scheduleDelayedKeyframe only schedules periodic FRAME commands on a timer.
    //       The codec has already been started by site (3) by the time this runs.
    //   (5) startCodecIfDeferred itself (the single implementation all the above call).
    // Any NEW codec-start trigger must be added to this list AND to the function it calls.
    private var codecDeferred = true

    /** Actual video surface dimensions (may differ from config due to Compose inset behavior). */
    private var actualSurfaceWidth = 0
    private var actualSurfaceHeight = 0

    // Video state from adapter header — tracked for AA touch flags (AutoKit packs these in touch payload)
    // encoderType: 1=H264, 2=H265(default/initial), 4=MJPEG
    // offScreen: 0=on-screen, 1=off-screen
    // Concurrency: read by sendMultiTouch on the UI thread when packing the AA touch-frame
    // flag word. Multiple writers: videoProcessor on USB read thread (primary), stop() on
    // main thread, handleError() on the call-site thread. All writes are simple constants
    // (not RMW), so @Volatile is still sufficient — single-writer claim was incorrect.
    @Volatile private var videoEncoderType = 2

    @Volatile private var videoOffScreen = 0

    // Audio
    private var audioManager: DualStreamAudioManager? = null
    private var audioInitialized = false

    // Microphone
    private var microphoneManager: MicrophoneCaptureManager? = null
    private var isMicrophoneCapturing = false
    private var currentMicDecodeType = 5 // 16kHz mono
    private var currentMicAudioType = 3 // Siri/voice input
    private var lastIncomingDecodeType = 5 // Track adapter's current audio format (from incoming AudioData)
    private var micSendTimer: Timer? = null

    /**
     * Voice mode tracking for proper microphone lifecycle management.
     *
     * CRITICAL: CarPlay sends PHONECALL_START before SIRI_STOP when making calls via Siri.
     * Without tracking, SIRI_STOP would kill the phone call's microphone.
     *
     * Observed sequence (from USB capture analysis):
     *   217.13s: PHONECALL_START  → mic should stay active
     *   217.26s: SIRI_STOP        → must NOT stop mic (phone call active)
     *
     * NOTE: the specific timestamps above were observed on real hardware during development;
     * the corresponding USB capture is not checked in to this repo. Treat them as anchoring
     * folklore — the *ordering* (PHONECALL_START before SIRI_STOP, ~130ms apart) is the load-
     * bearing invariant, not the absolute timestamps.
     */
    private enum class VoiceMode { NONE, SIRI, PHONECALL }

    private var activeVoiceMode = VoiceMode.NONE
        set(value) {
            if (field != value) DiagnosticJournal.record(Channel.AUDIO, "voice_mode", "from" to field, "to" to value)
            field = value
            CrashReporter.setKey("active_voice_mode", value.name)
        }

    // Audio routing state flags for two-factor PCM routing (replaces currentStreamPurpose)
    @Volatile private var isSiriAudioActive = false
        set(value) {
            field = value
            CrashReporter.setKey("is_siri_active", value)
        }

    @Volatile private var isPhoneCallAudioActive = false
        set(value) {
            field = value
            CrashReporter.setKey("is_phone_call_active", value)
        }

    @Volatile private var isAlertAudioActive = false

    // GNSS
    private var gnssForwarder: GnssForwarder? = null

    // MediaSession
    // App-scope-owned (see constructor KDoc on [injectedMediaSessionManager]). This
    // CarlinkManager only borrows the reference — [initialize] attaches the transport
    // callback, [release] detaches it. The MediaLibrarySession itself is NEVER released
    // from here; that's MainActivity.onDestroy's job.
    private var mediaSessionManager: MediaSessionManager? = injectedMediaSessionManager

    // Timers
    private var pairTimeout: Timer? = null
    private var frameIntervalJob: Job? = null

    // Phone type tracking for keyframe request decisions
    /** Current phone type (CarPlay, Android Auto, etc.) from the PLUGGED message. Null when no phone connected. */
    var currentPhoneType: PhoneType?
        get() = _session.value.phoneType
        private set(value) { _session.update { it.copy(phoneType = value) } }

    private var reconnectJob: Job? = null
    private val recovery = AdapterRecoveryPolicy()

    // Phase 13 (negotiation_failed) — prevents auto-restart loop when iPhone rejects config
    private var negotiationRejected: Boolean = false

    // Targeted connect: when set, the next restart() cycle sends AutoConnect_By_BtAddress
    // instead of the normal WIFI_CONNECT (1002) auto-connect scan.
    @Volatile private var pendingConnectTarget: String? = null

    // Last targeted MAC — retained after pendingConnectTarget is consumed by start(),
    // so PLUGGED handler can set _connectedBtMac even if PeerBluetoothAddress never arrives.
    @Volatile private var lastConnectTargetMac: String? = null

    // Surface update debouncing - prevents repeated codec recreation during rapid surface size changes
    private var surfaceUpdateJob: Job? = null
    private var pendingSurface: Surface? = null
    private var pendingSurfaceWidth: Int = 0
    private var pendingSurfaceHeight: Int = 0
    private var pendingCallback: Callback? = null

    // Media metadata tracking
    private var lastMediaSongName: String? = null
    private var lastMediaArtistName: String? = null
    private var lastMediaAlbumName: String? = null
    private var lastMediaAppName: String? = null
    private var lastAlbumCover: ByteArray? = null
    private var lastDuration: Long = 0L
    private var lastPosition: Long = 0L
    private var lastIsPlaying: Boolean = true

    // Device identification and management
    // HAZARD: RMW race on _deviceList — three writers:
    private val _pairedDevices = MutableStateFlow<List<DeviceInfo>>(emptyList())
    internal val pairedDevices = _pairedDevices.asStateFlow()
    private var _deviceList: List<DeviceInfo>
        get() = _pairedDevices.value
        set(value) { _pairedDevices.value = value }

    // From PeerBluetoothAddress or BoxSettings #2.
    private var _connectedBtMac: String?
        get() = _session.value.connectedBtMac
        set(value) { _session.update { it.copy(connectedBtMac = value) } }

    /** WiFi status from PluggedMessage: 0=USB wired, 1=wireless, null=unknown. */
    var currentWifi: Int?
        get() = _session.value.wifi
        private set(value) { _session.update { it.copy(wifi = value) } }

    /** Clears cached media metadata to prevent stale data on reconnect. */
    private fun clearCachedMediaMetadata() {
        lastMediaSongName = null
        lastMediaArtistName = null
        lastMediaAlbumName = null
        lastMediaAppName = null
        lastAlbumCover = null
        lastDuration = 0L
        lastPosition = 0L
        lastIsPlaying = true
        _connectedBtMac = null
        currentWifi = null
        NavigationStateManager.clear()
    }

    // Executors
    private val executors = AppExecutors()

    // LogCallback for Java components — routes to Logger with proper tags
    private val logCallback =
        object : LogCallback {
            override fun log(message: String) {
                this@CarlinkManager.log(message)
            }

            override fun log(
                tag: String,
                message: String,
            ) {
                Logger.d(message, tag)
            }

            override fun logPerf(
                tag: String,
                message: String,
            ) {
                if (Logger.isDebugLoggingEnabled() && Logger.isTagEnabled(tag)) {
                    Logger.d(message, tag)
                }
            }
        }

    /**
     * Initialize the manager with a Surface and actual surface dimensions.
     *
     * Uses SurfaceView's Surface directly for optimal HWC overlay rendering.
     * This bypasses GPU composition for lower latency and power consumption.
     *
     * Preconditions and call contract:
     * - Must be called from the main thread.
     * - Safe to call repeatedly (size changes go through a 150 ms debounce;
     *   see [SURFACE_DEBOUNCE_MS] and the [surfaceUpdateJob] path below).
     * - The callback reference is retained until the next initialize() call or [release].
     * - NOTE: the FIRST call (h264Renderer == null) BYPASSES the debounce — it proceeds
     *   immediately to build the renderer. Only subsequent calls (h264Renderer != null)
     *   use the debounce guard to coalesce rapid surface size changes from Compose layout.
     *
     * @param surface The Surface from SurfaceView to render video to
     * @param surfaceWidth Actual width of the surface in pixels
     * @param surfaceHeight Actual height of the surface in pixels
     * @param callback Callbacks for state changes and events
     */
    fun initialize(
        surface: Surface,
        surfaceWidth: Int,
        surfaceHeight: Int,
        callback: Callback,
    ) {
        if (released) return
        // Round to even numbers for H.264 compatibility
        val evenWidth = surfaceWidth and 1.inv()
        val evenHeight = surfaceHeight and 1.inv()

        // Track actual surface dims for AA crop/touch calculations
        val prevSurfaceWidth = actualSurfaceWidth
        val prevSurfaceHeight = actualSurfaceHeight
        actualSurfaceWidth = evenWidth
        actualSurfaceHeight = evenHeight

        // Config resolution was pre-computed from stable WindowMetrics in MainActivity.
        // Do NOT override with surface dimensions — SurfaceView size oscillates during
        // Compose layout (systemBars insets apply asynchronously on AAOS).
        if (config.userSelectedResolution) {
            logInfo(
                "[RES] Using user-selected resolution ${config.width}x${config.height} " +
                    "(surface: ${evenWidth}x$evenHeight)",
                tag = Logger.Tags.VIDEO,
            )
        } else {
            logInfo(
                "[RES] Using pre-computed resolution ${config.width}x${config.height} " +
                    "(surface: ${evenWidth}x$evenHeight)",
                tag = Logger.Tags.VIDEO,
            )
        }

        // LIFECYCLE FIX: If renderer exists, always update surface via setOutputSurface().
        //
        // CRITICAL: Do NOT use reference equality (===) to check if Surface is "the same".
        // After app goes to background, the Surface Java object may be the same reference,
        // but the underlying native BufferQueue is DESTROYED and recreated.
        // The codec will be rendering to a dead buffer → "BufferQueue has been abandoned" error.
        //
        // Solution: Always call setOutputSurface() when initialize() is called with an existing
        // renderer. This ensures the codec always has a valid native surface.
        // See: https://developer.android.com/reference/android/media/MediaCodec#setOutputSurface
        //
        // DEBOUNCE FIX: Surface size changes rapidly during layout (996→960→965→969→992).
        // Each change triggers codec recreation. Debounce to wait for size stabilization.
        // NOTE: the FIRST initialize() call (h264Renderer == null) takes the un-debounced
        // fast path below this block — the renderer must exist before the debounce can
        // meaningfully coalesce size changes. Only subsequent calls go through the
        // debounced `surfaceUpdateJob` path.
        if (h264Renderer != null) {
            // Store pending values
            pendingSurface = surface
            pendingSurfaceWidth = evenWidth
            pendingSurfaceHeight = evenHeight
            pendingCallback = callback

            // Cancel any pending update
            surfaceUpdateJob?.cancel()

            // Debounce: wait for surface size to stabilize before updating codec
            surfaceUpdateJob =
                scope.launch {
                    delay(SURFACE_DEBOUNCE_MS)

                    // Use the latest pending values after debounce
                    val finalSurface = pendingSurface ?: return@launch
                    val finalCallback = pendingCallback ?: return@launch

                    logInfo(
                        "[LIFECYCLE] Surface stabilized at " +
                            "${pendingSurfaceWidth}x$pendingSurfaceHeight - updating codec",
                        tag = Logger.Tags.VIDEO,
                    )

                    // Persistent-divergence detector: the codec decodes at the pre-computed
                    // config (stable WindowMetrics, see L584-586); the surface dims above are the
                    // live UI area. A mismatch at first-init is an expected startup transient that
                    // the debounce coalesces away — but if it SURVIVES the debounce and lands here,
                    // the on-screen area genuinely disagrees with the projection area (visual
                    // scale/crop mismatch), not a layout artifact. Skip when the user pinned a
                    // custom resolution (config intentionally != surface then).
                    if (!config.userSelectedResolution &&
                        (pendingSurfaceWidth != config.width || pendingSurfaceHeight != config.height)
                    ) {
                        logWarn(
                            "[RES] Surface stabilized at ${pendingSurfaceWidth}x$pendingSurfaceHeight " +
                                "but codec is ${config.width}x${config.height} — persistent divergence " +
                                "(UI area != projection area, " +
                                "Δ=${config.width - pendingSurfaceWidth}x${config.height - pendingSurfaceHeight})",
                            tag = Logger.Tags.VIDEO,
                        )
                    }

                    this@CarlinkManager.callback = finalCallback
                    this@CarlinkManager.videoSurface = finalSurface

                    // If container dimensions changed during an AA session, resend
                    // BoxSettings so the phone re-renders for the new content area.
                    // prevSurfaceWidth/Height captured before actualSurface* was overwritten.
                    val dimsChanged =
                        prevSurfaceWidth > 0 && prevSurfaceHeight > 0 &&
                            (prevSurfaceWidth != pendingSurfaceWidth || prevSurfaceHeight != pendingSurfaceHeight)
                    if (dimsChanged && currentPhoneType == PhoneType.ANDROID_AUTO) {
                        resendBoxSettings()
                        // Notify UI so oversized surface recalculates for new crop params
                        finalCallback.onPhoneTypeChanged(PhoneType.ANDROID_AUTO)
                    }

                    if (codecDeferred && currentPhoneType != null) {
                        // AA resize complete — start codec with the new oversized surface
                        startCodecIfDeferred()
                    } else if (!codecDeferred) {
                        // Resume with new surface - this calls setOutputSurface() internally
                        h264Renderer?.resume(finalSurface)
                    }
                }
            return
        }

        // First-time initialization - create new renderer
        this.callback = callback
        this.videoSurface = surface

        logInfo(
            "[RES] Initializing with surface ${evenWidth}x$evenHeight @ ${config.fps}fps, ${config.dpi}dpi",
            tag = Logger.Tags.VIDEO,
        )

        // Detect platform for optimal audio configuration
        // Pass user-configured sample rate from AdapterConfig (overrides platform default)
        val platformInfo = PlatformDetector.detect(context)
        val audioConfig = AudioConfig.forPlatform(platformInfo, userSampleRate = config.sampleRate)

        logInfo(
            "[PLATFORM] Using AudioConfig: sampleRate=${audioConfig.sampleRate}Hz, " +
                "bufferMult=${audioConfig.bufferMultiplier}x, prefill=${audioConfig.prefillThresholdMs}ms",
            tag = Logger.Tags.AUDIO,
        )
        logInfo(
            "[PLATFORM] Using VideoDecoder: " +
                "${platformInfo.hardwareH264DecoderName ?: "generic (createDecoderByType)"}" +
                if (platformInfo.requiresIntelMediaCodecFixes()) {
                    " [Intel VPU workaround enabled]"
                } else {
                    ""
                },
            tag = Logger.Tags.VIDEO,
        )

        // Initialize H264 renderer with Surface for direct HWC rendering
        h264Renderer =
            H264Renderer(
                config.width,
                config.height,
                surface,
                logCallback,
                executors,
                platformInfo.hardwareH264DecoderName,
            )

        // Set keyframe callback - after codec reset, we need to request a new IDR frame
        // from the adapter. Without SPS/PPS + keyframe, the decoder cannot produce output.
        h264Renderer?.setKeyframeRequestCallback {
            logInfo("[KEYFRAME] Requesting keyframe after codec reset", tag = Logger.Tags.VIDEO)
            adapterDriver?.sendCommand(CommandMapping.FRAME)
        }

        // Set CSD extraction callback — persist SPS/PPS for future codec pre-warming
        h264Renderer?.setCsdExtractedCallback { sps, spsLen, pps, ppsLen ->
            val btMac = _connectedBtMac ?: return@setCsdExtractedCallback
            val cacheKey = "${btMac}_${config.width}x${config.height}"
            val prefs = context.getSharedPreferences("carlink_csd_cache", Context.MODE_PRIVATE)

            val spsData = sps.copyOf(spsLen)
            val ppsData = if (pps != null && ppsLen > 0) pps.copyOf(ppsLen) else ByteArray(0)

            prefs.edit {
                putString("sps_$cacheKey", android.util.Base64.encodeToString(spsData, android.util.Base64.NO_WRAP))
                putString("pps_$cacheKey", android.util.Base64.encodeToString(ppsData, android.util.Base64.NO_WRAP))
            }

            logInfo("[DEVICE] CSD cached for $cacheKey: SPS=${spsLen}B, PPS=${ppsLen}B", tag = Logger.Tags.VIDEO)
        }

        // Defer codec start until phone type is known (PLUGGED message).
        // For AA, the UI will resize the SurfaceView to tier AR first (oversized + clip),
        // which triggers surface destruction/creation. Starting the codec AFTER the resize
        // avoids the 60s black screen from losing the active decoder's IDR reference.
        // For CarPlay, the codec starts immediately at PLUGGED since no resize is needed.
        codecDeferred = true

        logInfo("Video subsystem initialized, codec deferred until phone type known", tag = Logger.Tags.VIDEO)

        // Initialize audio manager with platform-specific config
        audioManager =
            DualStreamAudioManager(
                context,
                logCallback,
                audioConfig,
            )

        // Initialize microphone manager
        microphoneManager =
            MicrophoneCaptureManager(
                context,
                logCallback,
            )

        // Initialize GNSS forwarder for GPS → adapter → CarPlay pipeline (only if enabled)
        if (config.gpsForwarding) {
            gnssForwarder =
                GnssForwarder(
                    context = context,
                    sendGnssData = { adapterDriver?.sendGnssData(it) ?: false },
                    logCallback = ::log,
                )
        }

        // MediaSession lifetime is owned by MainActivity (see constructor KDoc). We only
        // attach our transport-control callback so routed Play/Pause/Skip events reach
        // this CarlinkManager via sendKey(). If the app is running in Bluetooth audio
        // mode MainActivity injects null here (no AAOS media source advertised), and
        // the callback attach becomes a safe no-op. Never construct a MediaSessionManager
        // from this method — that would bypass the app-scope ownership invariant and
        // resurrect the blank-homescreen-card bug fixed by the 2026-04-23 refactor.
        val session = mediaSessionManager
        if (session != null) {
            session.setMediaControlCallback(
                object : MediaSessionManager.MediaControlCallback {
                    override fun onPlay() {
                        sendKey(CommandMapping.PLAY)
                    }

                    override fun onPause() {
                        sendKey(CommandMapping.PAUSE)
                    }

                    override fun onStop() {
                        sendKey(CommandMapping.PAUSE)
                    }

                    override fun onSkipToNext() {
                        sendKey(CommandMapping.NEXT)
                    }

                    override fun onSkipToPrevious() {
                        sendKey(CommandMapping.PREV)
                    }

                    override fun onMediaButtonKey(event: android.view.KeyEvent): Boolean {
                        val isDown = event.action == android.view.KeyEvent.ACTION_DOWN
                        if (!isDown && event.action != android.view.KeyEvent.ACTION_UP) return false
                        val action = SteeringWheelKeyMapper.map(event.keyCode, isDown) ?: return false
                        return routeVehicleKey(event.keyCode, action, event.repeatCount, path = "media_session")
                    }
                },
            )
            logInfo("MediaSession transport callback attached (ADAPTER audio mode)", tag = Logger.Tags.ADAPTR)
        } else {
            logInfo("MediaSession not provided (BLUETOOTH audio mode or owner skipped)", tag = Logger.Tags.ADAPTR)
        }

        logInfo("CarlinkManager initialized", tag = Logger.Tags.ADAPTR)
    }

    /**
     * Start connection to the adapter.
     *
     * Preconditions:
     * - Assumes [initialize] has run at least once so `h264Renderer` is available.
     *   If not, logs a warning and continues in audio-only mode (video data arriving before
     *   a Surface is ready will be discarded — see the guard at the top of this function
     *   and [createVideoProcessor] which warn-and-drops when `h264Renderer == null`).
     * - If an AdapterDriver already exists, calls [stop] internally before starting fresh,
     *   so it is safe to invoke repeatedly (e.g. after a user "reconnect" tap).
     * - Concurrent invocations are DROPPED, not queued — see [connectInProgress]. A second
     *   caller arriving mid-connect would otherwise stack a second USB permission dialog over
     *   the first.
     */
    private suspend fun start(origin: String) {
        val started = synchronized(this) { connectInProgress.compareAndSet(false, true) }
        if (!started) {
            logInfo(
                "[LIFECYCLE] start() ignored — a connect attempt is already in progress (state=$state)",
                tag = Logger.Tags.USB,
            )
            DiagnosticJournal.record(Channel.SESSION, "connect_dropped", "origin" to origin, "reason" to "attempt in progress", "state" to state)
            return
        }
        try {
            DiagnosticJournal.record(Channel.SESSION, "connect_attempt", "origin" to origin, "state" to state, "user" to DiagnosticSession.androidUserId)
            startConnectAttempt(origin)
        } finally {
            connectInProgress.set(false)
            if (usbPermissionRetryPending.get()) scope.launch { retryDeferredUsbPermission() }
        }
    }

    /**
     * Runs [start] on this manager's scope, where only [release] can cancel it. Use this from any
     * caller whose own coroutine can be cancelled mid-attempt (a Compose effect restarts when its
     * keys change): a [start] cancelled while it searches or waits on the permission dialog leaves
     * [state] at CONNECTING with nothing opening the adapter, and [onUsbDeviceAttached] ignores
     * attaches until the state is DISCONNECTED again.
     */
    fun connect(origin: String) {
        scope.launch(Dispatchers.IO) { start(origin) }
    }

    private suspend fun startConnectAttempt(origin: String) {
        // Guard: Ensure H264Renderer is initialized before starting connection
        // This prevents video data from being discarded when app starts via MediaBrowserService
        // before MainActivity/Surface is ready
        if (h264Renderer == null) {
            logWarn(
                "H264Renderer not initialized - Surface not ready. " +
                    "Video will be discarded until initialize() is called with valid Surface.",
                tag = Logger.Tags.VIDEO,
            )
        }

        // Stop any existing connection before entering CONNECTING state
        // so that FGS started at CONNECTING isn't immediately stopped by stop()→DISCONNECTED
        if (adapterDriver != null) {
            stop()
        }

        setState(State.CONNECTING)
        setStatusText("Searching for adapter...")
        resetUnknownCounters()

        // Reset video renderer (only if initialized and codec is active).
        // When codecDeferred=true (fresh init or reconnect), skip reset — the codec
        // will be started by startCodecIfDeferred() at PLUGGED time with the correct
        // surface. Calling reset() here would prematurely start the codec before the
        // surface has stabilized (Compose layout may destroy/recreate the SurfaceView).
        if (!codecDeferred) {
            h264Renderer?.reset()
        }

        // Initialize audio
        if (!audioInitialized) {
            audioInitialized = audioManager?.initialize() ?: false
            if (audioInitialized) {
                logInfo("Audio playback initialized", tag = Logger.Tags.AUDIO)
            }
        }

        // Find device
        log("Searching for Carlinkit device...")
        val device = findDevice()
        if (device == null) {
            logError("Failed to find Carlinkit device", tag = Logger.Tags.USB)
            DiagnosticJournal.warn(Channel.USB, "adapter_not_found", "origin" to origin)
            setState(State.DISCONNECTED)
            setStatusText("Adapter not found")
            // Keep retrying. Previously this returned outright, so an adapter that finished
            // booting after the findDevice() budget expired was never picked up: the only
            // other recovery path is MainActivity.onNewIntent(USB_DEVICE_ATTACHED), which
            // requires this app to already be the system's default handler for the device —
            // exactly the condition that is NOT met when issue #2's permission prompt is
            // still appearing. Routing through scheduleReconnect() reuses the existing
            // backoff + foreground-service handling instead of adding a second retry loop.
            scheduleReconnect()
            return
        }

        log("Device found, opening")
        usbDevice = device
        setStatusText("Adapter found — opening...")
        DiagnosticJournal.record(
            Channel.USB,
            "adapter_found",
            "origin" to origin,
            "device" to device.identity().describe(),
            "node" to device.deviceName,
            "hasPermission" to device.hasPermission(),
        )
        if (DiagnosticSession.isHeadlessSystemUser(context)) {
            DiagnosticJournal.warn(Channel.USB_AUTH, "connect_in_headless_system_user", "origin" to origin)
        }

        // Record the descriptor Android keys its "always open" association on, and diff it
        // against the previous run. A descriptor that changes between power cycles is the
        // one cause of the recurring permission prompt that has an in-app remedy (widen
        // KnownDevices + res/xml/usb_device_filter.xml); a descriptor that is stable proves
        // the cause is off-app. See UsbAuthorization's KDoc for the full decision tree.
        UsbAuthorization.recordIdentity(
            context = context,
            identity = device.identity(),
            launchedByAttachIntent = UsbAuthorization.wasLaunchedByAttachIntent,
        )

        // AltVideo (USB 0x2C) gate — evaluated each session start (cheap; PlatformDetector
        // is not cached). Both checks must pass:
        //   1. BuildConfig.DEBUG — production APKs are bit-identical to pre-feature behavior.
        //   2. PlatformDetector.isAaosEmulator() — Build.PRODUCT starts with "sdk_gcar".
        //      Real GM IHU + Pixel + everything else stays inert. ClusterHomeDisplay
        //      (the consumer priv-app) currently runs only on the AAOS emulator.
        // The same boolean is mirrored to MessageSerializer (gates naviScreenInfo JSON
        // -> adapter never emits 0x2C without it) and to NaviVideoSingleton (gates the
        // UsbDeviceWrapper demux split — defense in depth).
        val naviGateEnabled =
            BuildConfig.DEBUG && PlatformDetector.detect(context).isAaosEmulator()
        MessageSerializer.includeNaviScreenInfo = naviGateEnabled
        com.carlink.ipc.NaviVideoSingleton.enabled = naviGateEnabled
        logInfo(
            if (naviGateEnabled) {
                "[NAVI_GATE] AltVideo (0x2C) forwarding ENABLED — debug build on AAOS emulator. " +
                    "naviScreenInfo will be sent in BoxSettings; 0x2C frames will be forwarded to " +
                    "zeno.carlink.ipc.NaviVideoSourceService consumers."
            } else {
                "[NAVI_GATE] AltVideo (0x2C) forwarding disabled (debug=${BuildConfig.DEBUG}, " +
                    "emulator=${PlatformDetector.detect(context).isAaosEmulator()})"
            },
            tag = Logger.Tags.VIDEO,
        )

        // AAOS can cover the USB permission activity with a driving restriction screen.
        // openWithPermission checks the actual USB grant even when prompting is deferred.
        val automatic = origin == "reconnect" || origin == "attach-broadcast" || origin == "foreground-usb"
        val promptDue = !automatic || lastUsbPermissionPromptMs?.let { SystemClock.elapsedRealtime() - it >= 60_000 } != false
        val allowPrompt = promptDue && withContext(Dispatchers.Main.immediate) {
            val activity = context as? Activity
            activity?.hasWindowFocus() == true && !drivingRestricted && !activity.isFinishing &&
                !activity.isDestroyed && !UsbAuthorization.permissionDialogVisible
        }
        if (allowPrompt && !device.hasPermission()) lastUsbPermissionPromptMs = SystemClock.elapsedRealtime()
        val openResult = device.openWithPermission(origin, allowPrompt)
        // A detach broadcast can tear down the connection while the permission dialog is open.
        // Its recovery owns the status and retry. Close this wrapper if opening raced the detach.
        if (usbDevice !== device) {
            device.close()
            return
        }
        if (openResult != UsbDeviceWrapper.OpenResult.OPENED) {
            if (openResult == UsbDeviceWrapper.OpenResult.DETACHED) {
                handleError("USB device physically disconnected", device)
                return
            }

            usbDevice = null
            usbPermissionDeferred = openResult == UsbDeviceWrapper.OpenResult.PERMISSION_REQUIRED
            val status = when (openResult) {
                UsbDeviceWrapper.OpenResult.PERMISSION_REQUIRED -> {
                    DiagnosticJournal.record(
                        Channel.USB, "adapter_open_deferred",
                        "origin" to origin, "drivingRestricted" to drivingRestricted,
                    )
                    if (drivingRestricted) "Park to approve Auto Box USB access" else "USB access needed — tap Reset Device"
                }

                UsbDeviceWrapper.OpenResult.PERMISSION_NOT_GRANTED -> {
                    DiagnosticJournal.record(Channel.USB, "adapter_permission_not_granted", "origin" to origin)
                    "USB access not granted — tap Reset Device to retry"
                }

                else -> {
                    logError("Failed to open USB device", tag = Logger.Tags.USB)
                    DiagnosticJournal.warn(Channel.USB, "adapter_open_failed", "origin" to origin, "hasPermission" to true)
                    CrashReporter.reportInvariant("usb.open_failed", "USB open failed with permission (origin=$origin)")
                    "Could not open USB adapter"
                }
            }
            setState(State.DISCONNECTED)
            setStatusText(status)
            return
        }

        usbPermissionDeferred = false
        val usesOcbm = KnownDevices.isOcbmDevice(device.vendorId, device.productId)
        h264Renderer?.setOcbmStaging(usesOcbm)
        audioManager?.setOcbmMediaBuffering(usesOcbm)
        if (usesOcbm) {
            startOcbm(device)
            return
        }

        // Clear any stale adapter session left by a prior force-kill or crash.
        // The adapter firmware retains session state across USB reconnects. If the previous
        // app process was killed without sending DisconnectPhone+CloseDongle, the adapter
        // stays in PLUGGED/STREAMING state and ignores our OPEN command. Sending these
        // teardown commands before constructing AdapterDriver is safe on idle adapters (no-op).
        log("Clearing stale adapter session state")
        device.write(MessageSerializer.serializeDisconnectPhone())
        device.write(MessageSerializer.serializeCloseDongle())
        // Settle window for the teardown pair above, sized ABOVE the measured
        // CMD_STOP_PHONE_CONNECTION use-time envelope. 3-host evidence for firmware
        // 2025.10.15.1127CAY:
        // - POTATO GM AAOS (5 samples): use-time 277-287ms, mean ~283ms.
        // - AAOS emulator v120 (1 sample): 229ms use-time.
        // The historical value here was 200ms — BELOW the GM envelope, so on GM hardware
        // the init sequence could begin while the adapter was still processing teardown.
        // That lost the Open() and surfaced ~15s later as "no initial response from
        // adapter", which is the dominant cold-boot/ignition-cycle failure (issue #1).
        // See ADAPTER_TEARDOWN_SETTLE_MS for the value and headroom rationale.
        // - macOS Carlink app SKIPS the cmd entirely and lets adapter self-teardown via
        //   "Host No Response" timeout — a viable alternative strategy. Cited:
        //   /Volumes/POTATO/cpc200/20260420/*.log, adapter_tty_215842_20APR26.log:845,
        //   adapter_tty_214729_20APR26.log:4983 (Host-No-Response path).
        // delay() (not Thread.sleep) — start() is a suspend fun on Dispatchers.IO and
        // must not block a dispatcher thread for a third of a second.
        delay(ADAPTER_TEARDOWN_SETTLE_MS)
        if (usbDevice !== device) return

        // Create video processor for direct USB -> codec data flow
        // This bypasses message parsing for zero-copy performance (DIRECT_HANDOFF)
        val videoProcessor = createVideoProcessor(device)

        // Create and start adapter driver
        adapterDriver =
            AdapterDriver(
                usbDevice = device,
                messageHandler = { if (usbDevice === device) handleMessage(it) },
                errorHandler = { reason -> scope.launch(Dispatchers.IO) { handleError(reason, device) } },
                logCallback = ::log,
                videoProcessor = videoProcessor,
            )

        // Determine initialization mode based on first-run state and pending changes
        val adapterConfigPref = AdapterConfigPreference.getInstance(context)
        val currentVersionCode = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        val initMode = adapterConfigPref.getInitializationMode(currentVersionCode)
        val pendingChanges = adapterConfigPref.getPendingChangesSync()

        // Refresh user-configurable settings from preference store before starting
        // This ensures changes made in Settings screen are applied on next connection
        // (display settings like width/height are kept from original config)
        val userConfig = adapterConfigPref.getUserConfigSync()
        val refreshedConfig =
            config.copy(
                audioTransferMode = userConfig.audioTransferMode,
                // Sample rate is hardcoded to 48kHz - not user configurable
                sampleRate = 48000,
                micType =
                    when (userConfig.micSource) {
                        MicSourceConfig.APP -> "os"
                        MicSourceConfig.PHONE -> "box"
                    },
                wifiType =
                    when (userConfig.wifiBand) {
                        WiFiBandConfig.BAND_5GHZ -> "5ghz"
                        WiFiBandConfig.BAND_24GHZ -> "24ghz"
                    },
                callQuality = userConfig.callQuality.value,
                fps = userConfig.fps.fps,
                handDriveMode = userConfig.handDrive.value,
                gpsForwarding = userConfig.gpsForwarding,
            )
        config = refreshedConfig // Update stored config for other uses

        log("[INIT] Mode: ${adapterConfigPref.getInitializationInfo(currentVersionCode)}")
        log("[INIT] Audio mode: ${if (refreshedConfig.audioTransferMode) "BLUETOOTH" else "ADAPTER"}")

        setStatusText("Initializing adapter...")
        val driver = adapterDriver ?: return
        _projectionAspectRatio.value =
            if (refreshedConfig.width > 0 && refreshedConfig.height > 0) {
                refreshedConfig.width.toFloat() / refreshedConfig.height
            } else null
        val initSuccess = driver.start(refreshedConfig, initMode.name, pendingChanges, actualSurfaceWidth, actualSurfaceHeight)
        currentCoroutineContext().ensureActive()
        if (adapterDriver !== driver) return

        // Day/night primer. No phone is attached yet ("Waiting for phone..."), so this write
        // is not trusted to reach one; the phone session gets its own write on its first
        // video frame. Sent regardless of initSuccess: a partially-applied init still yields
        // a live command channel.
        journalNightMode(nightModeSync.onAdapterReady(isHostInNightMode()), source = "adapter_ready")

        // If a targeted connect was requested (user selected a specific device),
        // override the adapter's wifiConnect auto-connect timer with the target MAC.
        val targetMac = pendingConnectTarget
        if (targetMac != null) {
            pendingConnectTarget = null
            logInfo("[DEVICE_MGMT] Overriding auto-connect with targeted connect: $targetMac", tag = Logger.Tags.ADAPTR)
            adapterDriver?.overrideAutoConnectWithTarget(targetMac)
            setStatusText("Connecting to device...")
        } else {
            setStatusText("Waiting for phone...")
        }

        // Mark first init completed, store version, and clear pending changes
        // ONLY clear pending changes if all init messages were sent successfully —
        // otherwise the changes will be retried on next connection attempt.
        CoroutineScope(Dispatchers.IO).launch {
            if (initSuccess) {
                if (initMode == AdapterConfigPreference.InitMode.FULL) {
                    adapterConfigPref.markFirstInitCompleted()
                    adapterConfigPref.updateLastInitVersionCode(currentVersionCode)
                }
                if (pendingChanges.isNotEmpty()) {
                    adapterConfigPref.clearPendingChanges()
                }
            } else {
                logWarn(
                    "[INIT] Init messages failed — pending changes preserved for retry",
                    tag = Logger.Tags.ADAPTR,
                )
            }
        }

        // Start pair timeout
        clearPairTimeout()
        pairTimeout =
            Timer().apply {
                schedule(
                    object : TimerTask() {
                        override fun run() {
                            adapterDriver?.sendCommand(CommandMapping.WIFI_PAIR)
                        }
                    },
                    PAIR_TIMEOUT_MS,
                )
            }
    }

    /**
     * Stop and disconnect.
     *
     * @param reboot when true, issues `rebootAdapter()` (0xCD) in addition to the graceful
     *   teardown; used by the Misc-changed config path in AdapterConfigurationDialog so a
     *   settings change that requires a firmware re-init doesn't leave the adapter in a
     *   stale state. When false (default), sends only the graceful-teardown message.
     */
    fun stop(reboot: Boolean = false) {
        logDebug("[LIFECYCLE] stop() called - clearing keyframe schedule and phoneType", tag = Logger.Tags.VIDEO)
        clearPairTimeout()
        cancelDelayedKeyframe()
        cancelReconnect()
        recovery.reset()
        negotiationRejected = false
        nightModeSync.onSessionEnded() // Adapter forgets appearance state across sessions
        currentPhoneType = null // Clear phone type on disconnect
        currentWifi = null
        videoPhoneTypeInferred = false
        codecDeferred = true // Reset for next connection
        videoEncoderType = 2 // Reset to H265/initial
        videoOffScreen = 0
        callback?.onPhoneTypeChanged(PhoneType.UNKNOWN)
        clearCachedMediaMetadata() // Clear stale metadata to prevent race conditions on reconnect
        activeVoiceMode = VoiceMode.NONE // Reset voice mode on disconnect
        isSiriAudioActive = false
        isPhoneCallAudioActive = false
        isAlertAudioActive = false // Reset purpose on disconnect
        resetInputAndCallState()
        stopMicrophoneCapture()

        // Stop GPS forwarding before stopping adapter (only if forwarder was created)
        if (gnssForwarder != null) {
            adapterDriver?.sendCommand(CommandMapping.STOP_GNSS_REPORT)
            gnssForwarder?.stop()
        }

        // Graceful teardown: notify adapter before killing connection.
        // Must happen before adapterDriver?.stop() (send() checks isRunning).
        adapterDriver?.sendGracefulTeardown(reboot = reboot)

        adapterDriver?.stop()
        adapterDriver = null

        usbDevice?.close()
        usbDevice = null

        // Stop audio
        if (audioInitialized) {
            audioManager?.release()
            audioInitialized = false
            logInfo("Audio released on stop", tag = Logger.Tags.AUDIO)
        }

        dumpUnknownSummary()
        setState(State.DISCONNECTED)
    }

    /**
     * Disconnect the phone's CarPlay/AA session without stopping the adapter.
     * Sends protocol command 0x0F (DISCONNECT_PHONE) only.
     */
    fun disconnectPhone() {
        // NOTE: missing tag = Logger.Tags.* — intentional? All neighboring lifecycle logs
        // use tag='MAIN'; consider adding on next touch.
        logInfo("[LIFECYCLE] disconnectPhone() — sending 0x0F to end phone session")
            adapterDriver?.disconnectPhone()

    }

    // ==================== Device Management ====================

    /**
     * Request the adapter to send a fresh list of paired devices.
     * The adapter responds with BoxSettings (0x19) containing an updated DevList.

     */
    fun refreshDeviceList() {
        logInfo("[DEVICE_MGMT] Requesting fresh device list", tag = Logger.Tags.ADAPTR)
        scope.launch(Dispatchers.IO) {
            adapterDriver?.sendGetBtOnlineList()
        }
    }

    /**
     * Connect to a specific paired device by BT MAC address.
     *
     * If currently streaming, disconnects the active phone first and waits for
     * the UNPLUGGED → restart cycle before sending the targeted connect.
     * If idle, sends the connect request immediately.
     *
     * @param btMac Target device BT MAC (format: "XX:XX:XX:XX:XX:XX")
     */
    fun connectToDevice(btMac: String) {
        val driver = adapterDriver
        if (driver is OcbmProjectionDriver) {
            driver.sendAutoConnectByBtAddress(btMac)
            return
        }
        logInfo("[DEVICE_MGMT] Connect to device: $btMac (current state=$state, wifi=$currentWifi)", tag = Logger.Tags.ADAPTR)

        // Set the pending target BEFORE disconnecting so the UNPLUGGED → restart cycle
        // sends AutoConnect_By_BtAddress instead of WIFI_CONNECT (1002).
        pendingConnectTarget = btMac
        lastConnectTargetMac = btMac

        scope.launch(Dispatchers.IO) {
            if (state == State.STREAMING || state == State.DEVICE_CONNECTED) {
                logInfo("[DEVICE_MGMT] Disconnecting current phone before targeted connect to $btMac", tag = Logger.Tags.ADAPTR)
                adapterDriver?.disconnectPhone()
            } else {
                // Not currently connected — send targeted connect directly
                val sent = adapterDriver?.sendAutoConnectByBtAddress(btMac) ?: false
                logInfo("[DEVICE_MGMT] AutoConnect_By_BtAddress($btMac) sent=$sent (direct, no active session)", tag = Logger.Tags.ADAPTR)
                pendingConnectTarget = null
            }
        }
    }

    /**
     * Remove a device from the adapter's paired list (DevList → DeletedDevList).
     * The adapter will no longer auto-connect to this device.
     * Refreshes the device list after removal.
     *
     * @param btMac Target device BT MAC (format: "XX:XX:XX:XX:XX:XX")
     */
    fun forgetDevice(btMac: String) {
        val driver = adapterDriver
        if (driver is OcbmProjectionDriver) {
            driver.sendForgetBluetoothAddr(btMac)
            return
        }
        logInfo("[DEVICE_MGMT] Forget device: $btMac (list size=${_deviceList.size})", tag = Logger.Tags.ADAPTR)

        // Optimistically remove from local list immediately for responsive UI.
        // The adapter may take 10-20s to process and confirm via GET_BT_ONLINE_LIST.
        _pairedDevices.update { devices -> devices.filter { it.btMac != btMac } }

        scope.launch(Dispatchers.IO) {
            val sent = adapterDriver?.sendForgetBluetoothAddr(btMac) ?: false
            logInfo("[DEVICE_MGMT] ForgetBluetoothAddr($btMac) sent=$sent", tag = Logger.Tags.ADAPTR)
            // Refresh list from adapter to confirm removal (adapter response may be slow)
            delay(1000)
            adapterDriver?.sendGetBtOnlineList()
        }
    }

    private suspend fun startOcbm(device: UsbDeviceWrapper) {
        MessageSerializer.includeNaviScreenInfo = false
        com.carlink.ipc.NaviVideoSingleton.enabled = false
        val preferences = AdapterConfigPreference.getInstance(context)
        val settings = preferences.getUserConfigSync()
        val wiredOnly = preferences.getOcbmWiredOnly()
        val sessionConfig = config.copy(
            audioTransferMode = false,
            fps = settings.fps.fps,
            handDriveMode = settings.handDrive.value,
            gpsForwarding = settings.gpsForwarding,
        )
        config = sessionConfig
        // Firmware advertises the PNGs at CarPlay startup. Night-mode commands keep the
        // current session's UI in sync without restarting projection to swap the tile.
        val nightIcon = projectionAppearance.isNight(isHostInNightMode())
        val oemIconImages = OemIcon.forNightMode(nightIcon)
        DiagnosticJournal.record(
            Channel.THEME, "ocbm_oem_artwork",
            "night" to nightIcon, "sizes" to oemIconImages.size,
            "encodedBytes" to oemIconImages.sumOf { it.base64.length },
        )
        val driver = OcbmProjectionDriver(
            transport = OcbmUsbTransport(device),
            instanceNonce = ocbmNonce,
            wiredOnly = wiredOnly,
            limitedUi = { limitCarPlayWhileDriving && drivingRestricted },
            oemIconImages = oemIconImages,
            oemIconLabel = context.getString(R.string.app_name),
            panelConfigured = { width, height ->
                if (usbDevice === device) _projectionAspectRatio.value = width.toFloat() / height
            },
            hostUiRequested = {
                scope.launch {
                    if (!released && usbDevice === device && state == State.STREAMING) {
                        DiagnosticJournal.record(Channel.INPUT, "ocbm_oem_tile_pressed")
                        callback?.onHostUIPressed()
                    }
                }
            },
            askForLanes = preferences.getClusterNavigationSync() && !ocbmLanesRefused,
            clusterEnabled = { preferences.getClusterNavigationSync() },
            message = { if (usbDevice === device) handleMessage(it) },
            video = { frame, size ->
                if (usbDevice === device && !released) {
                    if (codecDeferred) startCodecIfDeferred()
                    h264Renderer?.feedDirect(frame, 0, size) == true
                } else {
                    false
                }
            },
            videoReady = {
                usbDevice === device && !released && videoForeground &&
                    h264Renderer != null && videoSurface?.isValid == true
            },
            phoneLeft = { if (usbDevice === device) onOcbmPhoneLeft() },
            micGate = { format ->
                if (usbDevice === device) {
                    audioManager?.setOcbmUplinkOpen(format != null)
                    if (format == null) stopMicrophoneCapture()
                    else if (settings.micSource == MicSourceConfig.APP) startMicrophoneCapture(format, 3)
                }
            },
            status = { if (usbDevice === device) setStatusText(it) },
            pairingState = { if (usbDevice === device) _ocbmPairing.value = it },
            phoneNameCache = ocbmPhoneNames,
            phonesChanged = { if (usbDevice === device) _ocbmPhones.value = it },
            error = { reason ->
                scope.launch(Dispatchers.IO) { handleError(reason, device) }
            },
            laneRefused = {
                ocbmLanesRefused = true
                DiagnosticJournal.warn(Channel.SESSION, "ocbm_lane_request_rejected")
                logWarn("[LANES] iPhone refused lane capability; reconnecting with regular guidance", tag = Logger.Tags.NAVI)
                scope.launch(Dispatchers.IO) { if (usbDevice === device) restart() }
            },
        )
        driver.setAudioPriorityEnabled(audioPriorityEnabled)
        adapterDriver = driver
        setStatusText("Connecting to OCBM adapter...")
        val ready = driver.start(sessionConfig, "", emptySet(), actualSurfaceWidth, actualSurfaceHeight)
        currentCoroutineContext().ensureActive()
        if (adapterDriver !== driver) return
        if (!ready) {
            handleError("OCBM adapter did not complete the handshake", device)
            return
        }
        _ocbmWiredOnly.value = wiredOnly
        if (state == State.CONNECTING) setStatusText(driver.waitingForPhoneText)
        if (!wiredOnly) pendingConnectTarget?.let(driver::overrideAutoConnectWithTarget)
        pendingConnectTarget = null
        journalNightMode(nightModeSync.onAdapterReady(isHostInNightMode()), source = "ocbm_ready")
    }

    internal fun onDrivingRestrictionsChanged(restricted: Boolean) {
        if (drivingRestricted == restricted) return
        drivingRestricted = restricted
        (adapterDriver as? OcbmProjectionDriver)?.syncLimitedUi()
    }

    private fun onOcbmPhoneLeft() {
        audioManager?.clearOcbmVoice()
        cancelDelayedKeyframe()
        stopMicrophoneCapture()
        resetInputAndCallState()
        clearCachedMediaMetadata()
        activeVoiceMode = VoiceMode.NONE
        isSiriAudioActive = false
        isPhoneCallAudioActive = false
        isAlertAudioActive = false
        nightModeSync.onSessionEnded()
        currentPhoneType = null
        currentWifi = null
        callback?.onPhoneTypeChanged(PhoneType.UNKNOWN)
        codecDeferred = true
        h264Renderer?.stop()
        setState(State.CONNECTING)
        setStatusText((adapterDriver as? OcbmProjectionDriver)?.waitingForPhoneText ?: "Waiting for phone...")
    }

    private suspend fun restart() {
        if (adapterDriver is OcbmProjectionDriver) ocbmNonce = HostInstanceNonce.fresh(ocbmNonce)
        setStatusText("Restarting...")
        withContext(Dispatchers.IO) { stop() }
        delay(2000)
        withContext(Dispatchers.IO) { start("restart") }
    }

    /**
     * Send a key command.
     */
    private fun sendKey(command: CommandMapping): Boolean {
        val sent = adapterDriver?.sendCommand(command) ?: false
        if (sent && command == CommandMapping.SIRI) lastSiriButtonDownElapsed = SystemClock.elapsedRealtime()
        return sent
    }

    // Elapsed time of the last SiriButtonDown written to the adapter. AUDIO_SIRI_START that
    // follows it is the phone's acknowledgement; its absence means the command was ignored.
    @Volatile private var lastSiriButtonDownElapsed = 0L

    private fun sinceLastSiriButtonMs(): Long? =
        lastSiriButtonDownElapsed.takeIf { it > 0 }?.let { android.os.SystemClock.elapsedRealtime() - it }

    // ---------------------------------------------------------------------------------
    // Steering-wheel / hard-key input forwarding
    //
    // These are the only outbound paths for voice-assistant and call-control commands. The
    // protocol defined them from the start but nothing ever called them, which is why the
    // wheel's voice and end-call buttons did nothing.
    //
    // Two things are separated on purpose:
    //   - WHICH button was pressed        → com.carlink.input.SteeringWheelKeyMapper
    //   - WHAT that should do right now   → com.carlink.input.VehicleKeyRouter
    // This class only executes the router's decision and reports whether the command
    // actually reached the adapter, so a miss is logged rather than silently reported as
    // success.
    //
    // Delivery of the underlying key events is head-unit dependent. On stock AAOS the wheel
    // voice and call keys are consumed by CarInputService before any app sees them — see
    // com.carlink.voice.CarlinkVoiceInteractionService for the mechanism and for the route
    // that does work without privileged permissions.
    // ---------------------------------------------------------------------------------

    /**
     * True when a phone is actually projecting, i.e. commands sent now will reach it.
     *
     * Deliberately stricter than "the adapter is plugged in": in [State.CONNECTING] the USB
     * link exists but there is no phone session, and a command sent then is discarded by the
     * adapter — while the key it came from has already been stolen from the vehicle.
     */
    val isProjectionActive: Boolean
        get() = (state == State.STREAMING || state == State.DEVICE_CONNECTED) && currentPhoneType != null

    /**
     * Route one steering-wheel / hard key through [VehicleKeyRouter] and execute the result.
     *
     * @param keyCode the `KeyEvent.KEYCODE_*` value.
     * @param action the mapped button intent, or null when the key is not ours.
     * @param repeatCount `KeyEvent.getRepeatCount()`.
     * @param path how the key arrived: `window` (MainActivity was focused) or `media_session`
     *   (AAOS delivered it to the media session). A key the window passes through can reach
     *   the media session as well; the router then decides it again with the same context,
     *   which yields the same pass-through, because only a forwarded command arms the debounce.
     * @return true when the key was consumed and must not fall through to the system.
     */
    fun routeVehicleKey(
        keyCode: Int,
        action: SteeringWheelKeyMapper.Action?,
        repeatCount: Int,
        path: String = "window",
    ): Boolean {
        val call = callStateTracker.effectiveSnapshot()
        val context =
            VehicleKeyRouter.Context(
                projectionActive = isProjectionActive,
                call = call,
            )
        val decision = keyRouter.route(keyCode, action, repeatCount, context)

        val sent =
            when (decision) {
                is VehicleKeyRouter.KeyDecision.Forward -> sendKey(decision.command)
                else -> false
            }

        val command = (decision as? VehicleKeyRouter.KeyDecision.Forward)?.command?.name
        val keyFields =
            arrayOf<Pair<String, Any?>>(
                "key" to android.view.KeyEvent.keyCodeToString(keyCode),
                "path" to path,
                "action" to action,
                "repeat" to repeatCount,
                "projection" to context.projectionActive,
                "call" to "${call.state}/${call.direction}/${call.source}",
                "decision" to decision::class.simpleName,
                "reason" to decision.reason,
                "command" to command,
                "delivered" to sent,
                "consumed" to decision.consumesKey,
            )
        if (command != null && !sent) {
            DiagnosticJournal.warn(Channel.INPUT, "key_decision", *keyFields)
        } else {
            DiagnosticJournal.record(Channel.INPUT, "key_decision", *keyFields)
        }
        if (call.state == CallState.UNKNOWN && action != null && action !is SteeringWheelKeyMapper.Action.VoiceAssist) {
            DiagnosticJournal.warn(Channel.CALL, "call_key_with_unknown_call_state", "key" to android.view.KeyEvent.keyCodeToString(keyCode))
        }
        LiveDiagnostics.lastKeyDecision =
            "${android.view.KeyEvent.keyCodeToString(keyCode)} → ${decision::class.simpleName} ${command ?: ""} delivered=$sent (${decision.reason})"

        logInfo(
            "[KEY] code=$keyCode (${android.view.KeyEvent.keyCodeToString(keyCode)}) path=$path " +
                "action=$action repeat=$repeatCount " +
                "projection=${context.projectionActive} phoneType=$currentPhoneType " +
                "call=${call.state}/${call.direction}(${call.source}) → " +
                "${decision::class.simpleName}: ${decision.reason}" +
                if (decision is VehicleKeyRouter.KeyDecision.Forward) {
                    " cmd=${decision.command.name} delivered=$sent"
                } else {
                    ""
                },
            tag = Logger.Tags.PHONE,
        )

        if (decision is VehicleKeyRouter.KeyDecision.Forward && !sent) {
            logWarn(
                "[KEY] ${decision.command.name} was NOT delivered — no adapter session. " +
                    "The key was still consumed; the vehicle will not act on it either.",
                tag = Logger.Tags.PHONE,
            )
        }

        return decision.consumesKey
    }

    /**
     * Fire a Siri button *tap* — `SiriButtonDown` immediately followed by `SiriButtonUp`.
     *
     * Used by entry points that deliver a one-shot "the user asked for the assistant"
     * notification with no release edge — currently the AAOS assistant session.
     * The steering-wheel key path does NOT use this — it has real down and up edges
     * and forwards them individually through [routeVehicleKey], which is what lets a hold
     * behave as push-to-talk.
     *
     * The gap between the two commands models the duration of a physical tap. The protocol
     * describes a button, not an event, and sending down and up in the same instant is a
     * press no human hand can produce. [SIRI_TAP_HOLD_MS] is the shortest plausible tap;
     * the release is launched on [scope] so a session teardown or [release] cancels it
     * rather than leaving a stray command queued for a dead driver.
     *
     * @return true when the press reached the adapter.
     */
    fun invokeSiriTap(source: String): Boolean {
        if (!isProjectionActive) {
            logWarn("[KEY] Siri tap from $source ignored — no active projection session", tag = Logger.Tags.PHONE)
            DiagnosticJournal.warn(Channel.VOICE, "siri_tap_rejected", "source" to source, "reason" to "no projection", "state" to state)
            return false
        }
        val pressed = sendKey(CommandMapping.SIRI)
        logInfo("[KEY] Siri tap from $source: SIRI sent=$pressed", tag = Logger.Tags.PHONE)
        DiagnosticJournal.record(Channel.VOICE, "siri_button_down", "source" to source, "sent" to pressed, "phoneType" to currentPhoneType)
        if (!pressed) return false

        scope.launch {
            delay(SIRI_TAP_HOLD_MS)
            val released = sendKey(CommandMapping.SIRI_BUTTON_UP)
            logInfo("[KEY] Siri tap from $source: SIRI_BUTTON_UP sent=$released", tag = Logger.Tags.PHONE)
            DiagnosticJournal.record(Channel.VOICE, "siri_button_up", "source" to source, "sent" to released)
        }
        return true
    }

    // ---------------------------------------------------------------------------------
    // Day/night (theme) propagation — issue #3. When to write is decided by NightModeSync;
    // this class feeds it host and session events and journals every decision.
    // ---------------------------------------------------------------------------------
    private val appearancePreferences =
        context.applicationContext.getSharedPreferences("carlink_appearance", Context.MODE_PRIVATE)

    @Volatile var projectionAppearance: ProjectionAppearance =
        ProjectionAppearance.entries.firstOrNull { it.name == appearancePreferences.getString("projection_appearance", null) }
            ?: ProjectionAppearance.AUTO
        private set

    private val nightModeSync =
        NightModeSync(projectionAppearance) { night ->
            adapterDriver?.sendCommand(if (night) CommandMapping.ENABLE_NIGHT_MODE else CommandMapping.DISABLE_NIGHT_MODE) ?: false
        }

    fun setProjectionAppearance(appearance: ProjectionAppearance) {
        projectionAppearance = appearance
        appearancePreferences.edit { putString("projection_appearance", appearance.name) }
        journalNightMode(nightModeSync.onAppearanceChanged(appearance, isHostInNightMode()), source = "appearance_setting")
    }

    /** Last host value seen by [onHostConfigurationChanged]; main thread only. */
    private var lastObservedHostNight: Boolean? = null

    // MainActivity.onConfigurationChanged alone is not enough: the platform skips the
    // configuration check for a stopped activity until it is shown again, so a day/night
    // change made while the driver is on another screen would reach the phone only when
    // Carlink is reopened — while CarPlay keeps rendering the cluster map in the old
    // appearance. Global configuration changes are dispatched to every process that is
    // not cached, which Carlink is not while its media service is in the foreground.
    private val hostConfigurationCallbacks =
        object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                onHostConfigurationChanged(newConfig, source = "application")
            }

            override fun onLowMemory() = Unit
        }

    init {
        context.applicationContext.registerComponentCallbacks(hostConfigurationCallbacks)
    }

    /**
     * Feed a host configuration change into the day/night policy. Every delivery path may
     * call this for every configuration change; only real transitions reach the adapter.
     *
     * @param source which callback delivered it, recorded so the journal shows whether the
     *   head unit publishes day/night changes at all and through which path they arrive.
     */
    fun onHostConfigurationChanged(
        newConfig: Configuration,
        source: String,
    ) {
        val night = isNight(newConfig)
        val changed = lastObservedHostNight != night
        lastObservedHostNight = night
        if (changed) {
            DiagnosticJournal.record(
                Channel.THEME,
                "host_night_mode",
                "night" to night,
                "source" to source,
                "uiMode" to "0x${newConfig.uiMode.toString(16)}",
            )
            LiveDiagnostics.lastHostNightMode = "${dayNight(night)} via $source"
        }
        val outcome = nightModeSync.onHostNightMode(night)
        if (changed || outcome.action != NightModeSync.Action.SKIPPED) journalNightMode(outcome, source)
    }

    private fun journalNightMode(
        outcome: NightModeSync.Outcome,
        source: String,
    ) {
        val fields =
            arrayOf<Pair<String, Any?>>(
                "trigger" to outcome.trigger,
                "action" to outcome.action,
                "night" to outcome.night,
                "reason" to outcome.reason,
                "phoneSession" to outcome.phoneSessionLive,
                "source" to source,
                "state" to state,
            )
        val summary = "${outcome.trigger} ${outcome.action} ${dayNight(outcome.night)}: ${outcome.reason}"
        LiveDiagnostics.lastNightModeDecision = summary
        when (outcome.action) {
            NightModeSync.Action.SENT -> {
                DiagnosticJournal.record(Channel.THEME, "night_mode", *fields)
                CrashReporter.setKey("night_mode_sent", "${dayNight(outcome.night)} ${outcome.trigger}")
                logInfo("[THEME] Night mode → ${dayNight(outcome.night)} ($summary)", tag = Logger.Tags.ADAPTR)
            }
            NightModeSync.Action.SEND_FAILED -> {
                DiagnosticJournal.warn(Channel.THEME, "night_mode", *fields)
                logWarn("[THEME] Night mode write failed — retried on the next trigger ($summary)", tag = Logger.Tags.ADAPTR)
            }
            NightModeSync.Action.SKIPPED -> {
                DiagnosticJournal.record(Channel.THEME, "night_mode", *fields)
                logDebug("[THEME] $summary", tag = Logger.Tags.ADAPTR)
            }
        }
    }

    private fun dayNight(night: Boolean): String = if (night) "NIGHT" else "DAY"

    /**
     * The host's current day/night state, from the process-wide configuration.
     *
     * Not `context.resources`: [context] is MainActivity, whose configuration is not updated
     * while it is stopped, and sessions can start or reconnect with Carlink in the background.
     *
     * `Configuration.uiMode` rather than the vehicle's `NIGHT_MODE` property: on AAOS the
     * car service applies that property to UiModeManager only while the display is not forced
     * to day or night by the user, so the property alone would disagree with what the rest of
     * the head unit renders. Reading it would need only the normal-level
     * `CAR_EXTERIOR_ENVIRONMENT` permission plus the `android.car` library; it is the fallback
     * if a head unit is shown never to publish day/night through `uiMode`.
     */
    private fun isHostInNightMode(): Boolean = isNight(context.applicationContext.resources.configuration)

    private fun isNight(config: Configuration): Boolean =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    // AA MOVE rate-limit timestamp. carlink_native skips a MOVE send when <17ms
    // elapsed since the previous one. See [AA_TOUCH_THROTTLE_NS] for the full
    // explanation — and the important distinction from AutoKit's use of the same
    // 17ms number (AutoKit's 17ms is a stationary-finger MOVE repeater, NOT a
    // rate limit).
    @Volatile private var lastAaTouchSendTimeNs = 0L

    /**
     * Send a multi-touch event (CarPlay) or single-touch event (Android Auto).
     * AA uses type 0x05 with 0..10000 ints; CarPlay uses type 0x17 with 0..1 floats.
     * Never blocks the UI thread: [AdapterDriver.send] only queues the USB transfer, so
     * events reach the adapter in the order they arrive here.
     *
     * On the AA path, MOVE events are rate-limited to one per [AA_TOUCH_THROTTLE_NS]
     * window. DOWN and UP are always sent immediately. This is a carlink_native-side
     * rate limit, NOT an imitation of AutoKit; see the constant's KDoc for details.
     */
    fun sendMultiTouch(touches: List<MessageSerializer.TouchPoint>) {
        val driver = adapterDriver ?: return
        val isAA = currentPhoneType == PhoneType.ANDROID_AUTO
        if (isAA && touches.isNotEmpty()) {
            // AA: send primary pointer as single-touch (type 0x05, 0..10000 ints)
            val primary = touches.first()

            // Rate-limit MOVE events to one per [AA_TOUCH_THROTTLE_NS] window.
            // Not an AutoKit-compatibility behavior — AutoKit sends every MOVE
            // immediately. See the constant's KDoc for the full comparison.
            if (primary.action == MultiTouchAction.MOVE) {
                val now = System.nanoTime()
                if (now - lastAaTouchSendTimeNs < AA_TOUCH_THROTTLE_NS) return
                lastAaTouchSendTimeNs = now
            }

            val xi = (primary.x * 10000).toInt()
            val yi = (primary.y * 10000).toInt()
            if (BuildConfig.DEBUG) {
                logDebug(
                    "[AA_TOUCH] type=0x05 action=${primary.action} x=$xi y=$yi" +
                        " (norm=${primary.x},${primary.y})",
                    tag = Logger.Tags.TOUCH,
                )
            }
            driver.sendSingleTouch(
                x = xi,
                y = yi,
                action = primary.action,
                encoderType = videoEncoderType,
                offScreen = videoOffScreen,
            )
        } else {
            driver.sendMultiTouch(touches)
        }
    }

    fun rebootAdapter() {
        // Preserve failure history until a fresh USB attach or an explicit stop.
        clearPairTimeout()
        cancelDelayedKeyframe()
        logWarn("[LIFECYCLE] Reboot adapter requested", tag = Logger.Tags.ADAPTR)
        cancelReconnect()
        stopMicrophoneCapture()
        gnssForwarder?.stop()
        nightModeSync.onSessionEnded()
        adapterDriver?.rebootAdapter()
        adapterDriver?.stop()
        adapterDriver = null
        _ocbmWiredOnly.value = null
        _ocbmPairing.value = null
        _ocbmPhones.value = null
        usbDevice?.close()
        usbDevice = null
        if (audioInitialized) {
            audioManager?.release()
            audioInitialized = false
        }
        videoPhoneTypeInferred = false
        codecDeferred = true
        currentPhoneType = null
        currentWifi = null
        pendingConnectTarget = null
        lastConnectTargetMac = null
        callback?.onPhoneTypeChanged(PhoneType.UNKNOWN)
        activeVoiceMode = VoiceMode.NONE
        isSiriAudioActive = false
        isPhoneCallAudioActive = false
        isAlertAudioActive = false
        clearCachedMediaMetadata()
        resetInputAndCallState()
        setState(State.DISCONNECTED)
    }

    /**
     * Drop every piece of per-session input and call state.
     *
     * Both halves must be cleared together at every teardown point (stop, reboot, transport
     * error, phone unplug). A call state that outlives its session routes the next end-call
     * press to a phone that is no longer there, and a [VehicleKeyRouter] that thinks Siri is
     * still held swallows the first press after reconnect as a duplicate.
     */
    private fun resetInputAndCallState() {
        callStateTracker.reset()
        keyRouter.reset()
    }

    /**
     * Retire this manager on the main thread. The returned job finishes after USB and
     * codec teardown, and survives Activity destruction so the next manager can await it.
     */
    fun release(): Job {
        releaseJob?.let { return it }
        released = true
        callback = null
        context.applicationContext.unregisterComponentCallbacks(hostConfigurationCallbacks)
        VoiceAssistBridge.unregister(siriTrigger)

        val sessionJob = scope.coroutineContext.job
        sessionJob.cancel()
        return CoroutineScope(Dispatchers.IO).launch {
            // A suspended permission request must unregister before another manager can ask.
            sessionJob.join()
            try {
                releaseResources()
            } catch (e: Exception) {
                logError("CarlinkManager release failed", tag = Logger.Tags.ADAPTR, throwable = e)
            }
        }.also { releaseJob = it }
    }

    private fun releaseResources() {
        stop()

        h264Renderer?.stop()
        h264Renderer = null

        audioManager?.release()
        audioManager = null

        microphoneManager?.stop()
        microphoneManager = null

        gnssForwarder?.stop()
        gnssForwarder = null

        // MediaSession is app-scope owned by MainActivity — do NOT release here.
        //
        // Detaching the transport callback is sufficient: this CarlinkManager instance
        // must stop receiving routed Play/Pause/Skip events (it's about to be garbage),
        // but the MediaLibrarySession itself must survive because CarLauncher's
        // homescreen Media card holds a MediaControllerCompat bound to the session
        // token. Releasing the session would fire onSessionDestroyed on every bound
        // controller; AOSP CarLauncher does not rebind to newly-minted tokens (see
        // MediaSessionManager KDoc "KNOWN OS DEFICIENCY" + documents/diagnostics/ diff
        // from 2026-04-23 which empirically demonstrates the blank-card failure mode).
        //
        // The app-scope MediaSessionManager is released exactly once from
        // MainActivity.onDestroy.
        mediaSessionManager?.setMediaControlCallback(null)
        mediaSessionManager = null

        logInfo("CarlinkManager released", tag = Logger.Tags.ADAPTR)
    }

    /**
     * Handle USB device detachment event.
     * Called by MainActivity when USB_DEVICE_DETACHED broadcast is received.
     *
     * This provides immediate detection of physical adapter removal,
     * rather than waiting for USB transfer errors.
     */
    fun onUsbDeviceDetached(deviceName: String) {
        val device = usbDevice ?: return
        if (device.deviceName != deviceName) return
        // The pending open attempt handles removal while waiting for permission.
        if (!device.isOpened && connectInProgress.get()) return

        logWarn("[USB] Device detached broadcast received", tag = Logger.Tags.USB)
        DiagnosticJournal.record(Channel.USB, "detach_handled", "state" to state, "call" to callStateTracker.snapshot.state)

        // Trigger recovery through the error handler path
        // This ensures consistent recovery behavior
        scope.launch(Dispatchers.IO) { handleError("USB device physically disconnected", device) }
    }

    internal fun onUsbWindowFocused() {
        usbPermissionRetryPending.set(true)
        retryDeferredUsbPermission()
    }

    private fun retryDeferredUsbPermission() {
        if (connectInProgress.get() || !usbPermissionRetryPending.getAndSet(false)) return
        if (!released && usbPermissionDeferred && state == State.DISCONNECTED &&
            usbManager.deviceList.values.any {
                KnownDevices.isKnownDevice(it.vendorId, it.productId) &&
                    (!drivingRestricted || usbManager.hasPermission(it))
            }
        ) {
            connect("foreground-usb")
        }
    }

    /**
     * Called when a known Carlinkit adapter attaches to the USB bus.
     *
     * This is the ignition-cycle / sleep-wake recovery entry point. A fresh attach means
     * new hardware state, so the escalation counters and the exhausted-backoff "give up"
     * condition from the PREVIOUS power cycle are stale and must not suppress this attempt:
     * without this reset a truck that failed to connect before shutdown would come back up
     * already parked on "Adapter not responding — unplug and replug adapter", because
     * Recovery history deliberately survives handleError()
     * and a give-up leaves no scheduled retry at all.
     *
     * Safe to call repeatedly: it no-ops unless the manager is DISCONNECTED, so an attach
     * that arrives while a session is already live cannot tear it down.
     */
    fun onUsbDeviceAttached(origin: String) {
        if (state != State.DISCONNECTED || connectInProgress.get()) {
            // A system attach intent may bring a grant while this attempt is deferring approval.
            if (origin == "attach-intent") {
                usbPermissionRetryPending.set(true)
                retryDeferredUsbPermission()
            }
            logDebug(
                "[USB] Attach received while state=$state — ignoring during an active connection or attempt",
                tag = Logger.Tags.USB,
            )
            DiagnosticJournal.record(Channel.SESSION, "attach_ignored", "origin" to origin, "state" to state)
            return
        }

        logInfo("[USB] Adapter attached — starting a fresh connection", tag = Logger.Tags.USB)
        cancelReconnect()
        recovery.reset()

        connect(origin)
    }

    /**
     * Resets the H.264 video decoder/renderer.
     *
     * This operation resets the MediaCodec decoder without disconnecting the USB device.
     * Useful for recovering from video decoding errors or codec issues.
     *
     */
    fun resetVideoDecoder() {
        logInfo("[DEVICE_OPS] Resetting H264 video decoder", tag = Logger.Tags.VIDEO)
        h264Renderer?.reset()
        logInfo("[DEVICE_OPS] H264 video decoder reset completed", tag = Logger.Tags.VIDEO)
        // reset() already sends a keyframe request via keyframeCallback — no additional FRAME needed
    }

    /**
     * Handle Surface destruction - pause codec IMMEDIATELY.
     *
     * CRITICAL: This is called when SurfaceView's Surface is destroyed, which happens
     * BEFORE onStop() is called. If we wait for onStop(), the codec will try to render
     * to a dead surface causing "BufferQueue has been abandoned" errors.
     *
     * Call this from VideoSurface's onSurfaceDestroyed callback.
     */
    fun onSurfaceDestroyed() {
        if (released) return
        logInfo("[LIFECYCLE] Surface destroyed - pausing codec immediately", tag = Logger.Tags.VIDEO)

        // Cancel any pending surface updates
        surfaceUpdateJob?.cancel()
        surfaceUpdateJob = null
        pendingSurface = null

        // Clear surface reference - it's now invalid
        videoSurface = null

        // Stop codec immediately - surface is dead
        h264Renderer?.stop()
    }

    /**
     * Start the codec if it was deferred. Called when:
     * - PLUGGED(CarPlay): start immediately with current surface
     * - AA surface resize complete: new surface available at tier AR
     * - Video arrives before PLUGGED: fallback start with current surface
     */
    fun startCodecIfDeferred() {
        if (!codecDeferred) return
        val renderer = h264Renderer ?: return
        // Use CarlinkManager.videoSurface (updated by debounce) — NOT renderer's
        // internal surface, which may be null if surfaceDestroyed/Created happened
        // during Compose layout after initialize() but before PLUGGED arrived.
        val surface = videoSurface
        if (surface == null || !surface.isValid) {
            logWarn(
                "[LIFECYCLE] Deferred codec start skipped — no valid surface",
                tag = Logger.Tags.VIDEO,
            )
            return // Leave codecDeferred=true; debounce or resumeVideo() will retry
        }
        codecDeferred = false
        logInfo("[LIFECYCLE] Starting deferred codec", tag = Logger.Tags.VIDEO)
        renderer.resume(surface)
    }

    /**
     * Compute AA center-crop parameters from the current adapter config.
     * Returns null for CarPlay, 16:9 displays, or when config has no native dims.
     * Uses config.width/height (video surface dims) to match serializeBoxSettings AR calc.
     */
    fun getAaCropParams(): AaCropParams? {
        // Use actual surface dims (ground truth from Compose layout), not config dims
        // (which come from WindowMetrics and may differ due to AAOS dock inset behavior).
        val surfW = if (actualSurfaceWidth > 0) actualSurfaceWidth else config.width
        val surfH = if (actualSurfaceHeight > 0) actualSurfaceHeight else config.height
        if (surfW <= 0 || surfH <= 0) return null

        val (tierWidth, tierHeight) =
            if (surfH > surfW) {
                when {
                    surfW >= 1080 -> Pair(1080, 1920)
                    surfW >= 720 -> Pair(720, 1280)
                    else -> Pair(480, 800)
                }
            } else {
                when {
                    surfW >= 1920 -> Pair(1920, 1080)
                    surfW >= 1280 -> Pair(1280, 720)
                    else -> Pair(800, 480)
                }
            }
        val displayAR = surfW.toFloat() / surfH.toFloat()
        val tierAR = tierWidth.toFloat() / tierHeight.toFloat()
        // Two-way fit: baked bars sit on whichever tier axis the display does NOT bind.
        // displayAR >= tierAR → bars top/bottom (crop vertically); else → bars left/right.
        return if (displayAR >= tierAR) {
            val contentHeight = ((tierWidth.toFloat() / displayAR).toInt() and 0xFFFE).coerceAtMost(tierHeight)
            if (contentHeight >= tierHeight) return null // exact AR match — no crop
            AaCropParams(tierWidth, tierHeight, tierWidth, contentHeight, 0, (tierHeight - contentHeight) / 2)
        } else {
            val contentWidth = ((tierHeight.toFloat() * displayAR).toInt() and 0xFFFE).coerceAtMost(tierWidth)
            if (contentWidth >= tierWidth) return null // exact AR match — no crop
            AaCropParams(tierWidth, tierHeight, contentWidth, tierHeight, (tierWidth - contentWidth) / 2, 0)
        }
    }

    /**
     * Resend BoxSettings to the adapter with current surface dimensions.
     * Called when display mode changes during an AA session so the phone
     * re-renders content for the new container size.
     */
    fun resendBoxSettings() {
        val driver = adapterDriver ?: return
        val w = actualSurfaceWidth
        val h = actualSurfaceHeight
        if (w <= 0 || h <= 0) return
        logInfo(
            "[LIFECYCLE] Resending BoxSettings for new surface ${w}x$h",
            tag = Logger.Tags.VIDEO,
        )
        val msg = MessageSerializer.serializeBoxSettings(config, surfaceWidth = w, surfaceHeight = h)
        scope.launch(Dispatchers.IO) { driver.send(msg) }
    }

    /**
     * Pause video decoding when app goes to background.
     *
     * On AAOS, when the app is covered by another app (e.g., Maps, Phone), the Surface
     * may remain valid but SurfaceFlinger stops consuming frames. This causes the
     * BufferQueue to fill up, stalling the decoder. When the user returns, video
     * appears blank while audio continues normally.
     *
     * This method flushes the codec to prevent BufferQueue stalls. The USB connection
     * and audio playback continue unaffected.
     *
     * NOTE: Surface destruction is handled separately by onSurfaceDestroyed() which
     * is called when the Surface is actually destroyed (may be before or after onStop).
     *
     * Call this from Activity.onStop().
     */
    fun pauseVideo() {
        videoForeground = false
        logInfo("[LIFECYCLE] Pausing video for background", tag = Logger.Tags.VIDEO)
        cancelDelayedKeyframe()
        h264Renderer?.stop()
    }

    /**
     * Resume video decoding when app returns to foreground.
     *
     * After pauseVideo(), the codec is in a flushed state. This method restarts the
     * codec and requests a keyframe so video can resume immediately.
     *
     * NOTE: The main surface update happens in initialize() when the new Surface is created.
     * If onStart() is called before the Surface is ready, we skip resume here and let
     * initialize() handle it when the Surface becomes available.
     *
     * Call this from Activity.onStart().
     */
    fun resumeVideo() {
        logInfo("[LIFECYCLE] Resuming video for foreground", tag = Logger.Tags.VIDEO)

        // If surface is null (destroyed and not yet recreated), skip resume.
        // initialize() will handle resume when new Surface becomes available.
        val surface = videoSurface
        if (surface == null || !surface.isValid) {
            videoForeground = true
            logInfo(
                "[LIFECYCLE] Surface not ready yet - resume will happen via initialize()",
                tag = Logger.Tags.VIDEO,
            )
            return
        }

        // Pass current surface to resume before accepting video frames again.
        h264Renderer?.resume(surface)
        videoForeground = true

        // Request keyframe so video recovers immediately after background
        if (state == State.STREAMING || state == State.DEVICE_CONNECTED) {
            if (currentPhoneType == PhoneType.ANDROID_AUTO) {
                // AA: single keyframe request (periodic FRAME commands reset phone UI)
                val sent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
                logInfo("[LIFECYCLE] AA resume keyframe sent=$sent", tag = Logger.Tags.VIDEO)
            } else {
                // CarPlay: restart the periodic keyframe timer (2.5s initial + 30s periodic)
                scheduleDelayedKeyframe()
            }
        }
    }

    /**
     * Recover video after settings overlay closes.
     * Refresh the picture after the overlay has left. OCBM keeps decoding behind
     * Settings, so discarding its decoder references here can stall a healthy stream.
     */
    fun recoverVideoFromOverlay() {
        if (state != State.STREAMING) return
        logInfo("[LIFECYCLE] Recovering video after overlay close (phoneType=$currentPhoneType)", tag = Logger.Tags.VIDEO)
        if (adapterDriver !is OcbmProjectionDriver) h264Renderer?.flushCodec()
        // Request one keyframe for both CarPlay and AA.
        // Periodic FRAME commands reset AA phone UI, but a single recovery keyframe
        // after overlay close is necessary — the user is already seeing a frozen frame.
        // Waiting for a natural IDR (~60s) leaves the UI visually unresponsive.
        val sent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
        logDebug("[LIFECYCLE] Post-overlay keyframe request sent=$sent", tag = Logger.Tags.VIDEO)
    }

    // ==================== Private Methods ====================

    private fun setState(newState: State) {
        val oldState = _session.getAndUpdate { it.copy(state = newState) }.state
        if (oldState != newState) {
            DiagnosticJournal.record(Channel.SESSION, "state", "from" to oldState, "to" to newState, "phoneType" to currentPhoneType)
            CrashReporter.setKey("carplay_state", newState.name)
            if (oldState == State.STREAMING) {
                UsbLogExport.request(context, capture = true)
            }
            LiveDiagnostics.carplayState = "$oldState → $newState"
            updateMediaSessionState(newState)
        }
    }

    private fun setStatusText(text: String) {
        _session.update { it.copy(statusText = text) }
        // Mirror status text to MediaSession placeholder so cluster, cardview, and
        // CarMediaApp surfaces all show the same user-facing state the main app UI
        // shows as the adapter transitions through DISCONNECTED → CONNECTING →
        // DEVICE_CONNECTED phases (Searching for adapter, Initializing, Waiting
        // for phone, Phone connected, Reconnecting, etc.). Single source of truth.
        //
        // Gate on state != STREAMING — once real CarPlay/AA track metadata is
        // flowing via processMediaMetadata → MediaSessionManager.publishMetadata,
        // status text would clobber the live track title/artist. The setStatusText
        // call sites during STREAMING (e.g. "Adapter not responding — reconnecting")
        // are state-recovery transitions where placeholder text is no longer
        // appropriate; the next state transition (back to CONNECTING) will rearm
        // the mirror.
        if (state != State.STREAMING) {
            mediaSessionManager?.updatePlaceholderArtist(text)
        }
    }

    /**
     * Wire the app's projection state machine to the MediaSession active-flag.
     *
     * The session is INACTIVE by default (DISCONNECTED / CONNECTING) and ACTIVE only
     * once the adapter reports PLUGGED (DEVICE_CONNECTED). This keeps Carlink out of
     * AAOS's playback-primary slot when there's no phone actually projecting, letting
     * other media apps promote freely.
     *
     * KNOWN OS DEFICIENCY — stale homescreen Media card after force-stop
     * AAOS platform bug, not app-specific. Verified 2026-04-21 on AAOS emulator +
     * GM AAOS, and reproduced identically on Apple Music 5.2.1 — a first-party
     * vendor app using stock MediaBrowserService/MediaSession. Any media app in
     * the AAOS ecosystem hits this; by extension the same failure mode is expected
     * on the GM WidgetPanel media widget and GM Cluster media panel (they consume
     * MediaSession through the same plumbing).
     *
     * Symptom: force-stopping the app and relaunching leaves CarLauncher's homescreen
     * Media card blank (only the app name shows, no metadata/artwork) even though the
     * new session reports ACTIVE + PLAYING and CarMediaService has the app set as
     * playback-primary. Root cause lives inside CarLauncher's PlaybackViewModel: it
     * caches the pre-force-stop MediaController reference and never rebinds to the
     * new session token on the inactive→active transition. Neither this refactor
     * nor an emulator restart fixes it; only a full package uninstall + reinstall
     * + emulator restart clears the cached state. See MediaSessionManager class
     * KDoc "KNOWN OS DEFICIENCY" for the full analysis. This transition wiring is
     * kept because it is semantically correct, not because it resolves any visible bug.
     */
    private fun updateMediaSessionState(state: State) {
        when (state) {
            State.CONNECTING -> {
                // Adapter is attached (USB handshake in progress). Activate the
                // MediaSession NOW with STATE_BUFFERING + playWhenReady=true so AOSP
                // CarMediaService.MediaControllerCallback.onPlaybackStateChanged sees
                // a "preparing to play" arbitration signal at USB-attach time, matching
                // v113's setStateConnecting behavior. Without this, the session stays
                // STATE_IDLE through CONNECTING and only goes BUFFERING on PLUGGED —
                // by which time an already-PLAYING source (e.g., FM) is undisplaceable
                // per CarMediaService rule "newly-PLAYING displaces non-PLAYING only".
                // See verification thread + Agent 2 AOSP source citation, 2026-05-02.
                //
                // connectingPhase=true publishes "Connecting to phone..." so cluster +
                // cardview + CarMediaApp surfaces show meaningful state during handshake.
                mediaSessionManager?.setProjectionActive(connectingPhase = true)
                // Start foreground service early to maintain process priority during handshake
                CarlinkMediaBrowserService.startConnectionForeground(context)
                // Acquire wake lock to ensure USB operations aren't interrupted
                acquireWakeLock()
            }

            State.DISCONNECTED -> {
                // No adapter / no phone — session fully inactive. AAOS consumers are
                // free to promote other media apps to playback primary.
                mediaSessionManager?.setInactive()
                // Clear now-playing and stop foreground service
                CarlinkMediaBrowserService.clearNowPlaying()
                CarlinkMediaBrowserService.stopConnectionForeground(context)
                // Release wake lock - CPU can sleep now
                releaseWakeLock()
            }

            State.DEVICE_CONNECTED -> {
                // PLUGGED event received — phone is attached to adapter and iAP2/AA
                // handshake has identified it as CarPlay or Android Auto. Session was
                // already activated at CONNECTING; re-publish with phase-specific text
                // ("Waiting for media...") since the user can now see we're past the
                // handshake and just waiting for the first MEDIA_DATA frame.
                mediaSessionManager?.setProjectionActive(connectingPhase = false)
                // Keep FGS up (idempotent if already started at CONNECTING).
                CarlinkMediaBrowserService.startConnectionForeground(context)
            }

            State.STREAMING -> {
                // Defensive: ensure FGS is running (idempotent if already started at CONNECTING)
                CarlinkMediaBrowserService.startConnectionForeground(context)
                // Ensure wake lock is held during streaming
                acquireWakeLock()
                // Start GPS forwarding to CarPlay (only if enabled in settings)
                if (config.gpsForwarding) {
                    gnssForwarder?.start()
                }
                // MediaSession is already ACTIVE from the DEVICE_CONNECTED transition.
                // MEDIA_DATA frames drive metadata/playback-state via
                // MediaSessionManager.updateMetadata/updatePlaybackState — no explicit
                // active-flip needed here.
            }
        }
    }

    /**
     * Acquires a partial wake lock to prevent CPU sleep during USB streaming.
     * This ensures USB transfers and heartbeats continue when the app is backgrounded.
     */
    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(2 * 60 * 60 * 1000L) // 2h safety timeout — released explicitly on DISCONNECTED
            logInfo("[WAKE_LOCK] Acquired partial wake lock for USB streaming", tag = Logger.Tags.USB)
        }
    }

    /**
     * Releases the wake lock, allowing CPU to sleep.
     */
    private fun releaseWakeLock() {
        if (wakeLock.isHeld) {
            wakeLock.release()
            logInfo("[WAKE_LOCK] Released wake lock", tag = Logger.Tags.USB)
        }
    }

    /**
     * Poll the USB bus for a known Carlinkit adapter.
     *
     * Polls because attach ordering is not guaranteed at ignition-on: the head unit powers
     * the USB port and launches this app while the CPC200 is still booting, so the device
     * is frequently absent for the first several seconds of app life.
     *
     * On every failed sweep the full descriptor of each attached device is logged. That is
     * the diagnostic for two distinct failures that look identical from the UI:
     *   1. adapter genuinely absent (bus empty / still powering up), and
     *   2. adapter present but enumerating under a VID/PID not in [KnownDevices] — which
     *      would ALSO explain a USB permission prompt reappearing every ignition cycle
     *      (issue #2), since the manifest `usb_device_filter` match and the persisted
     *      "always open" association are both keyed on VID/PID.
     */
    private suspend fun findDevice(): UsbDeviceWrapper? {
        // 1. Check if the app was launched via USB_DEVICE_ATTACHED and has the device in the intent.
        // The UsbDevice extracted from the intent inherently has permission granted by the OS.
        val activity = context as? Activity
        if (activity?.intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val intentDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                activity.intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            }

            if (intentDevice != null && KnownDevices.isKnownDevice(intentDevice.vendorId, intentDevice.productId)) {
                logInfo(
                    "[USB_SCAN] Carlinkit adapter found from intent: " +
                        "VID=0x${intentDevice.vendorId.toString(16)} PID=0x${intentDevice.productId.toString(16)} " +
                        "path=${intentDevice.deviceName}",
                    tag = Logger.Tags.USB,
                )
                // Consume the intent action so manual reconnects later in the session don't reuse a stale intent device
                activity.intent.action = Intent.ACTION_MAIN
                return UsbDeviceWrapper(context, usbManager, intentDevice) { log(it) }
            }
        }

        // 2. Fall back to scanning the bus
        var attempts = 0

        while (attempts < FIND_DEVICE_MAX_ATTEMPTS) {
            val device = UsbDeviceWrapper.findFirst(context, usbManager) { log(it) }
            if (device != null) {
                logInfo(
                    "[USB_SCAN] Carlinkit adapter found after $attempts retries: " +
                        "VID=0x${device.vendorId.toString(16)} PID=0x${device.productId.toString(16)} " +
                        "path=${device.deviceName}",
                    tag = Logger.Tags.USB,
                )
                return device
            }

            attempts++
            logUsbBusSnapshot(attempts)
            delay(USB_WAIT_PERIOD_MS)
        }

        logError(
            "[USB_SCAN] No Carlinkit adapter after $FIND_DEVICE_MAX_ATTEMPTS attempts " +
                "(${FIND_DEVICE_MAX_ATTEMPTS * USB_WAIT_PERIOD_MS / 1000}s)",
            tag = Logger.Tags.USB,
        )
        return null
    }

    /**
     * Log every device currently on the USB bus with the fields Android uses to key a
     * persisted USB "always open" association (VID, PID, class/subclass/protocol,
     * manufacturer, product, serial). Logged on findDevice() misses only, so this costs
     * nothing on the happy path.
     *
     * A serial that changes between ignition cycles, or a PID that differs from the one in
     * `res/xml/usb_device_filter.xml`, is direct evidence for the issue #2 root cause —
     * Android cannot match a saved association against a descriptor that moved.
     */
    private fun logUsbBusSnapshot(attempt: Int) {
        val devices = usbManager.deviceList.values
        if (devices.isEmpty()) {
            logInfo("[USB_SCAN] attempt $attempt: USB bus is empty", tag = Logger.Tags.USB)
            journalBusSnapshot(attempt, "empty")
            return
        }
        val described =
            devices.joinToString(separator = "; ") { d ->
                // Same field set the platform uses to key a persisted USB association, so a
                // miss here is directly comparable against the [USB_AUTH] identity lines.
                com.carlink.usb.UsbDeviceIdentity.snapshot(d).describe() +
                    " known=${KnownDevices.isKnownDevice(d.vendorId, d.productId)}"
            }
        logInfo("[USB_SCAN] attempt $attempt: ${devices.size} device(s): $described", tag = Logger.Tags.USB)
        journalBusSnapshot(attempt, described)
    }

    // The journal gets the first miss of an attempt and every change after it, which is
    // exactly the sequence of identities the Auto Box presents while it enumerates.
    private var lastJournaledBus: String? = null

    private fun journalBusSnapshot(
        attempt: Int,
        described: String,
    ) {
        if (attempt == 1) lastJournaledBus = null
        if (described == lastJournaledBus) return
        lastJournaledBus = described
        DiagnosticJournal.record(Channel.USB, "bus_snapshot", "attempt" to attempt, "devices" to described)
    }

    private fun handleMessage(message: Message) {
        if (released) return
        // HAZARD: runs on the USB read thread (single-threaded per AdapterDriver contract).
        // Several branches below do synchronous, non-trivial work that technically violates
        // AdapterDriver's "return quickly" contract:
        //   - `tryPrestageCodecCsd` performs a SharedPreferences read + Base64 decode.

        //   - `audioManager?.writeAudio` can potentially block on AudioTrack state.
        // This survives today because SharedPreferences is effectively cached by the OS after
        // first read and AudioTrack writes rarely block in the non-blocking modes we use. Any
        // new work added here should either be trivial or dispatched to a background scope.
        when (message) {
            is PluggedMessage -> {
                // Store wifi status for UI (0=USB, 1=wireless)
                currentWifi = message.wifi

                logInfo(
                    "[PLUGGED] Device plugged: phoneType=${message.phoneType}, wifi=${message.wifi}",
                    tag = Logger.Tags.VIDEO,
                )
                if (message.phoneType == PhoneType.UNKNOWN) {
                    unknownPhoneTypeCount++
                    logWarn(
                        "[PLUGGED] Unknown phoneType raw id=${message.rawPhoneType} " +
                            "(0x${message.rawPhoneType.toString(16)})",
                        tag = Logger.Tags.PROTO_UNKNOWN,
                    )
                }
                clearPairTimeout()
                cancelDelayedKeyframe() // Stop any existing timer (clean slate)

                recovery.onPhoneConnected()

                // Store phone type for keyframe request decisions during recovery
                currentPhoneType = message.phoneType
                logDebug("[PLUGGED] Stored currentPhoneType=$currentPhoneType", tag = Logger.Tags.VIDEO)

                CrashReporter.setKey("phone_type", currentPhoneType?.name ?: "UNKNOWN")
                DiagnosticJournal.record(Channel.SESSION, "phone_plugged", "phoneType" to currentPhoneType, "wifi" to message.wifi)

                // Infer connected BT MAC if not yet known (adapter may not send
                // PeerBluetoothAddress or BoxSettings #2 in every session).
                if (_connectedBtMac == null) {
                    // Priority 1: user explicitly selected this device via connectToDevice()
                    val targetMac = lastConnectTargetMac
                    if (targetMac != null) {
                        _connectedBtMac = targetMac
                        lastConnectTargetMac = null
                        logInfo("[PLUGGED] Set connectedBtMac=$targetMac from user-selected target", tag = Logger.Tags.ADAPTR)
                    } else if (_deviceList.isNotEmpty()) {
                        // Priority 2: match PLUGGED phoneType against DevList entries by type
                        val typeMatch = when (message.phoneType) {
                            PhoneType.CARPLAY, PhoneType.CARPLAY_WIRELESS -> "CarPlay"
                            PhoneType.ANDROID_AUTO -> "AndroidAuto"
                            PhoneType.HI_CAR -> "HiCar"
                            else -> null
                        }
                        if (typeMatch != null) {
                            val matched = _deviceList.filter { it.type == typeMatch }
                            if (matched.size == 1) {
                                _connectedBtMac = matched[0].btMac
                                logInfo("[PLUGGED] Inferred connectedBtMac=${_connectedBtMac} from DevList (type=$typeMatch)", tag = Logger.Tags.ADAPTR)
                            } else {
                                logDebug("[PLUGGED] Cannot infer MAC: ${matched.size} devices match type=$typeMatch", tag = Logger.Tags.ADAPTR)
                            }
                        }
                    }
                } else {
                    // Already known — clear the target since connection succeeded
                    lastConnectTargetMac = null
                }

                // Enrich device list: if connected device has unknown type (came from
                // BluetoothPairedList which doesn't carry type), update it from PLUGGED phoneType.
                val connMac = _connectedBtMac
                if (connMac != null) {
                    val typeStr = when (message.phoneType) {
                        PhoneType.CARPLAY, PhoneType.CARPLAY_WIRELESS -> "CarPlay"
                        PhoneType.ANDROID_AUTO -> "AndroidAuto"
                        PhoneType.HI_CAR -> "HiCar"
                        else -> null
                    }
                    if (typeStr != null) {
                        val device = _deviceList.find { it.btMac == connMac }
                        if (device != null && device.type.isEmpty()) {
                            _deviceList = _deviceList.map {
                                if (it.btMac == connMac) it.copy(type = typeStr) else it
                            }
                            logInfo("[PLUGGED] Enriched device $connMac type → $typeStr", tag = Logger.Tags.ADAPTR)

                        }
                    }
                }

                // Set AA mode on renderer for AA-specific behaviors:
                // first-frame skip, frame cache replay, crop scaling mode
                h264Renderer?.setAndroidAutoMode(message.phoneType == PhoneType.ANDROID_AUTO)

                // For CarPlay: start codec now (no surface resize needed).
                // For AA: onPhoneTypeChanged triggers UI resize → surfaceDestroyed/Created →
                // debounce path calls startCodecIfDeferred() with the new oversized surface.
                if (message.phoneType != PhoneType.ANDROID_AUTO) {
                    startCodecIfDeferred()
                }

                callback?.onPhoneTypeChanged(message.phoneType)

                // Enable GPS forwarding for CarPlay navigation (only if enabled in settings)
                if (config.gpsForwarding) {
                    adapterDriver?.sendCommand(CommandMapping.START_GNSS_REPORT)
                }

                setState(State.DEVICE_CONNECTED)
                setStatusText("Phone connected — starting session...")

                // Proactively kick AltVideo (0x2C) streaming — step 1 of the three-step 508
                // handshake (see RE_Documention/02_Protocol_Reference/video_protocol.md
                // "Handshake Sequence"). On wireless CarPlay the adapter never initiates with
                // 508 — it sends only 506 (audio nav focus) — so without this proactive send
                // the handshake never starts and _AltScreenSetup is never invoked.
                // Step 3 (echo the adapter's 508 reply) lives in the CommandMessage handler.
                // Gated on debug+emulator + CarPlay (AA has no 0x2C path).
                if (com.carlink.ipc.NaviVideoSingleton.enabled &&
                    (message.phoneType == PhoneType.CARPLAY ||
                        message.phoneType == PhoneType.CARPLAY_WIRELESS)
                ) {
                    scope.launch {
                        // Small delay lets the adapter finish its post-PLUGGED handshake
                        // (REQUEST_VIDEO_FOCUS / REQUEST_NAVI_FOCUS arrive ~3-4s after PLUGGED).
                        // Send 508 after that so the adapter's session-init has set
                        // g_bSupportNaviScreen and the iPhone has registered featureAltScreen.
                        delay(2000)
                        val sent = adapterDriver?.sendCommand(
                            CommandMapping.REQUEST_NAVI_SCREEN_FOCUS,
                        ) ?: false
                        logInfo(
                            "[NAVI_FWD] Proactive REQUEST_NAVI_SCREEN_FOCUS (508) sent=$sent " +
                                "— kicking 0x2C AltVideo streaming",
                            tag = Logger.Tags.VIDEO,
                        )
                    }
                }
            }

            is UnpluggedMessage -> {
                // The phone's session is over, so any call it was carrying is over with it.
                // Clearing here (rather than waiting for the restart() → stop()) closes the
                // window in which an end-call press would be routed to a departed phone.
                resetInputAndCallState()
                if (negotiationRejected) {
                    logDebug(
                        "[PHASE] Unplugged after negotiation rejection — not restarting",
                        tag = Logger.Tags.ADAPTR,
                    )
                } else {
                    setStatusText("Phone unplugged")
                    scope.launch {
                        restart()
                    }
                }
            }

            // VideoStreamingSignal indicates video data was processed directly by videoProcessor
            // No data to process here - just update state
            VideoStreamingSignal -> {
                clearPairTimeout()

                if (state != State.STREAMING) {
                    logInfo("Video streaming started (direct processing)", tag = Logger.Tags.VIDEO)
                    recovery.onStreamingStarted(SystemClock.elapsedRealtime())
                    setState(State.STREAMING)
                    setStatusText("Streaming")
                    journalNightMode(nightModeSync.onPhoneSessionStarted(isHostInNightMode()), source = "phone_session")

                    if (currentPhoneType == PhoneType.ANDROID_AUTO) {
                        // AA needs one keyframe request at session start to stabilize video.
                        // Unlike CarPlay, AA must NOT receive periodic FRAME commands (resets phone UI).
                        val sent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
                        logInfo("[FRAME_INTERVAL] AA one-shot keyframe request sent=$sent", tag = Logger.Tags.VIDEO)
                    } else {
                        // CarPlay: delayed keyframe request 2.5s after first video.
                        // The adapter's natural SPS+PPS+IDR arrives at session start and decodes
                        // immediately. This delayed request serves as a safety net for cold-start
                        // decoder poisoning — empirically an Intel/MediaCodec-specific risk:
                        // - POTATO GM AAOS gminfo37 OMX.Intel.hw_vd.h264: 1-of-3 sessions had
                        //   Rx=48/Dec=0 zombie reset ~4min in, recovered via 2.5s IDR + 30s periodic.
                        // - macOS Carlink (VTDecompression/AVFoundation, firmware 2025.10.15.1127CAY):
                        //   0 resets across 24-minute session with ONLY 1 FRAME cmd at start.
                        // - AAOS emulator v120 (c2.goldfish.h264.decoder): 30s periodic FRAME
                        //   confirmed, 0 poisoning events across 3min.
                        // The 30s periodic is conservative defense for Intel MediaCodec; host-side
                        // FRAME cadence is policy, not firmware/iPhone requirement.
                        scheduleDelayedKeyframe()
                    }
                }
                // Video data already processed directly by videoProcessor (DIRECT_HANDOFF)
            }

            is AudioDataMessage -> {
                clearPairTimeout()
                processAudioData(message)
            }

            is MediaDataMessage -> {
                clearPairTimeout()
                processMediaMetadata(message)
            }

            is CommandMessage -> {
                if (message.command == CommandMapping.REQUEST_HOST_UI) {
                    callback?.onHostUIPressed()
                } else if (message.command == CommandMapping.WIFI_DISCONNECTED) {
                    // WiFi status notification - adapter's WiFi hotspot has no phone connected
                    // This is informational only, NOT a session termination signal
                    // Real disconnects come via UnpluggedMessage (0x04)
                    logDebug("[WIFI] Adapter WiFi status: not connected", tag = Logger.Tags.ADAPTR)
                } else if (message.command == CommandMapping.SCANNING_DEVICE) {
                    val reconnectAttempt = recovery.attemptWhileRecoveringPriorSession()
                    if (reconnectAttempt != null) {
                        // Pattern B: adapter alive and scanning, but phone lost after a prior session.
                        // Adapter's wireless subsystem may be stuck.
                        setStatusText("Adapter scanning — phone not reconnecting")
                        logWarn(
                            "[ESCALATION] Pattern B: adapter scanning after prior session " +
                                "(reconnect attempt $reconnectAttempt)",
                            tag = Logger.Tags.ADAPTR,
                        )
                    } else {
                        setStatusText("Scanning for phone...")
                    }
                    logDebug("[CMD] SCANNING_DEVICE", tag = Logger.Tags.ADAPTR)
                } else if (message.command == CommandMapping.BT_CONNECTED ||
                    message.command == CommandMapping.DEVICE_FOUND
                ) {
                    setStatusText("Phone found — connecting...")
                    logDebug("[CMD] ${message.command.name}", tag = Logger.Tags.ADAPTR)
                } else if (message.command == CommandMapping.REQUEST_NAVI_SCREEN_FOCUS) {
                    // Step 3 of the three-step 508 handshake: adapter sent 508 back in reply to
                    // our proactive step-1 send (CommandMessage handler in PluggedMessage at ~L1805).
                    // Echo another 508 to confirm; the adapter then completes _AltScreenSetup
                    // and starts emitting Type 0x2C. See RE_Documention/02_Protocol_Reference/
                    // video_protocol.md "Handshake Sequence" for the wire diagram.
                    // Gated on NaviVideoSingleton.enabled so production APKs stay inert.
                    logDebug(
                        "[CMD] REQUEST_NAVI_SCREEN_FOCUS (id=508) received from adapter",
                        tag = Logger.Tags.ADAPTR,
                    )
                    if (com.carlink.ipc.NaviVideoSingleton.enabled) {
                        val sent = adapterDriver?.sendCommand(
                            CommandMapping.REQUEST_NAVI_SCREEN_FOCUS,
                        ) ?: false
                        logInfo(
                            "[NAVI_FWD] Echoed 508 back to adapter sent=$sent — completing focus handshake",
                            tag = Logger.Tags.VIDEO,
                        )
                    }
                } else if (message.command == CommandMapping.RELEASE_NAVI_SCREEN_FOCUS) {
                    // Adapter signaled end of nav video. Echo 509 back and notify the
                    // forwarder so consumer overlays hide deterministically.
                    logDebug(
                        "[CMD] RELEASE_NAVI_SCREEN_FOCUS (id=509) received from adapter",
                        tag = Logger.Tags.ADAPTR,
                    )
                    if (com.carlink.ipc.NaviVideoSingleton.enabled) {
                        adapterDriver?.sendCommand(CommandMapping.RELEASE_NAVI_SCREEN_FOCUS)
                        com.carlink.ipc.NaviVideoSingleton.forwarder.onStreamStop()
                        logInfo(
                            "[NAVI_FWD] Echoed 509 back + stopped forwarder",
                            tag = Logger.Tags.VIDEO,
                        )
                    }
                } else if (message.command == CommandMapping.INVALID) {
                    unknownCommandCount++
                    unknownCommandIds.add(message.rawId)
                    logWarn(
                        "[CMD] Unknown command id=${message.rawId} (0x${message.rawId.toString(16)})",
                        tag = Logger.Tags.PROTO_UNKNOWN,
                    )
                } else {
                    logDebug(
                        "[CMD] ${message.command.name} (id=${message.rawId})",
                        tag = Logger.Tags.ADAPTR,
                    )
                }
            }

            is BoxSettingsMessage -> {
                if (message.isPhoneInfo) {
                    // BoxSettings #2: phone connected — has MDModel, btMacAddr
                    val phoneModel = message.json.optString("MDModel", "").ifEmpty { null }
                    val btMac = message.json.optString("btMacAddr", "").ifEmpty { null }
                    if (btMac != null) {
                        _connectedBtMac = btMac
                        tryPrestageCodecCsd(btMac)
                    }
                    // Phone link metadata (sent after phone connects)
                    val linkType = message.json.optString("MDLinkType", "").ifEmpty { null }
                    val osVersion = message.json.optString("MDOSVersion", "").ifEmpty { null }
                    val linkVersion = message.json.optString("MDLinkVersion", "").ifEmpty { null }
                    val cpuTemp = message.json.optInt("cpuTemp", -1).takeIf { it >= 0 }
                    logInfo(
                        "[DEVICE] Phone identified: model=$phoneModel, bt=$btMac" +
                            (if (linkType != null) ", link=$linkType" else "") +
                            (if (osVersion != null) ", os=$osVersion" else "") +
                            (if (linkVersion != null) ", ver=$linkVersion" else "") +
                            (if (cpuTemp != null) ", cpuTemp=${cpuTemp}°C" else ""),
                        tag = Logger.Tags.ADAPTR,
                    )
                } else {
                    // BoxSettings #1: adapter info — has DevList of previously paired devices
                    _deviceList = parseDevList(message.json)

                    // Adapter capabilities
                    val hiCar = message.json.optInt("HiCar", -1).takeIf { it >= 0 }
                    val supportFeatures = message.json.optString("supportFeatures", "").ifEmpty { null }
                    val channelList = message.json.optString("ChannelList", "").ifEmpty { null }
                    logInfo(
                        "[DEVICE] Paired devices: ${_deviceList.size}" +
                            (if (hiCar != null) ", HiCar=$hiCar" else "") +
                            (if (supportFeatures != null) ", features=$supportFeatures" else "") +
                            (if (channelList != null) ", channels=$channelList" else ""),
                        tag = Logger.Tags.ADAPTR,
                    )
                    _deviceList.forEachIndexed { idx, dev ->
                        logDebug(
                            "[DEVICE] DevList[$idx]: mac=${dev.btMac}, name=${dev.name}, " +
                                "type=${dev.type}, last=${dev.lastConnected ?: "n/a"}",
                            tag = Logger.Tags.ADAPTR,
                        )
                    }
                    // Hot-rejoin: if exactly 1 paired device, try cache lookup now
                    // (adapter may skip BoxSettings #2 and PeerBluetoothAddress)
                    if (_deviceList.size == 1) {
                        val mac = _deviceList[0].btMac
                        _connectedBtMac = mac
                        tryPrestageCodecCsd(mac)
                    }
                }

                // Detect unknown JSON keys from adapter firmware updates
                val knownKeys = setOf(
                    "uuid", "MFD", "boxType", "OemName", "productType", "hwVersion",
                    "supportLinkType", "WiFiChannel", "DevList", "ver", "mfd",
                    "MDModel", "btMacAddr", "buildModel", "iOSVer", "linkType",
                    "boxName", "wifiName", "btName", "oemIconLabel", "wifiPasswd",
                    "androidWorkMode", "phoneMode", "DashboardInfo",
                    "AndroidAutoSizeW", "AndroidAutoSizeH", "naviScreenInfo",
                    "AdvancedFeatures", "GNSSCapability", "callQuality",
                    "HiCar", "supportFeatures", "CusCode", "ChannelList",
                    "MDLinkType", "MDOSVersion", "MDLinkVersion", "cpuTemp",
                )
                val unknownKeys = message.json.keys().asSequence()
                    .filter { it !in knownKeys }
                    .toList()
                if (unknownKeys.isNotEmpty()) {
                    unknownBoxSettingsKeyCount += unknownKeys.size
                    val preview = unknownKeys.joinToString { key ->
                        "$key=${message.json.opt(key)}"
                    }
                    logWarn(
                        "[BOX_SETTINGS] Unknown keys: $preview",
                        tag = Logger.Tags.PROTO_UNKNOWN,
                    )
                }
            }

            is PeerBluetoothAddressMessage -> {
                val oldMac = _connectedBtMac
                _connectedBtMac = message.macAddress
                logInfo("[DEVICE] Peer BT address: ${message.macAddress}", tag = Logger.Tags.ADAPTR)
                tryPrestageCodecCsd(message.macAddress)
                if (oldMac != null && oldMac != message.macAddress && (state == State.STREAMING || state == State.DEVICE_CONNECTED)) {
                    logInfo("[DEVICE_MGMT] New phone connected via BT ($oldMac -> ${message.macAddress}). Disconnecting current session to allow switch.", tag = Logger.Tags.ADAPTR)

                    // We must tell the adapter to tear down the *old* phone's active CarPlay/AA session.
                    // When that finishes, the adapter will send Phase 0 / UNPLUGGED, triggering a restart.
                    // We set pendingConnectTarget so the restart will automatically target this new MAC.
                    pendingConnectTarget = message.macAddress
                    lastConnectTargetMac = message.macAddress
                    scope.launch(Dispatchers.IO) {
                        adapterDriver?.disconnectPhone()
                    }
                }
            }

            // Phase message — Phase 0 during STREAMING (with negotiationRejected=false) is
            // treated as a session termination that triggers restart(); Phase 0 in any other
            // state is normal session negotiation and is logged without action.
            is PhaseMessage -> {
                if (message.phase == 13) {
                    logWarn(
                        "[PHASE] Phase 13 (negotiation_failed) — Phone rejected configuration",
                        tag = Logger.Tags.ADAPTR,
                    )
                    negotiationRejected = true
                    setStatusText("Phone rejected configuration")
                } else if (message.phase == 0 && negotiationRejected) {
                    logDebug(
                        "[PHASE] Phase 0 after negotiation rejection — not restarting",
                        tag = Logger.Tags.ADAPTR,
                    )
                } else if (message.phase == 0 && state == State.STREAMING) {
                    logWarn(
                        "[PHASE] Phase 0 during STREAMING — session terminated by adapter",
                        tag = Logger.Tags.ADAPTR,
                    )
                    setStatusText("Session terminated — restarting...")
                    scope.launch { restart() }
                } else if (message.phase == 0) {
                    logDebug(
                        "[PHASE] Phase 0 during $state — ignoring (normal session negotiation)",
                        tag = Logger.Tags.ADAPTR,
                    )
                } else if (message.phase == 7) {
                    setStatusText("Phone connecting...")
                    logDebug("[PHASE] ${message.phase} (${message.phaseName})", tag = Logger.Tags.ADAPTR)
                } else {
                    logDebug("[PHASE] ${message.phase} (${message.phaseName})", tag = Logger.Tags.ADAPTR)
                }
            }

            // Navigation focus — echo back as recommended precaution (testing inconclusive)
            is NaviFocusMessage -> {
                if (message.isRequest) {
                    logDebug("[NAVI] Navigation video focus requested — echoing 508", tag = Logger.Tags.ADAPTR)
                    adapterDriver?.sendCommand(CommandMapping.REQUEST_NAVI_SCREEN_FOCUS)
                } else {
                    logDebug("[NAVI] Navigation video focus released — echoing 509", tag = Logger.Tags.ADAPTR)
                    adapterDriver?.sendCommand(CommandMapping.RELEASE_NAVI_SCREEN_FOCUS)
                    // Tell forwarder to broadcast onStreamEnded to bound consumers. Idempotent
                    // and safe to call when gate is false (the forwarder no-ops on !streamActive,
                    // and on prod/non-emulator no sinks are ever registered anyway).
                    com.carlink.ipc.NaviVideoSingleton.forwarder.onStreamStop()
                }
            }

            // Diagnostic messages — logged for protocol completeness and event correlation
            is StatusValueMessage -> {
                logDebug("[STATUS] Value=${message.value} (0x${message.value.toString(16)})", tag = Logger.Tags.ADAPTR)
            }

            is SessionTokenMessage -> {
                logDebug("[SESSION] Token received (${message.payloadSize}B encrypted)", tag = Logger.Tags.ADAPTR)
            }

            is BluetoothPairedListMessage -> {
                logInfo(
                    "[DEVICE] BluetoothPairedList: ${message.devices.size} devices (existing=${_deviceList.size})",
                    tag = Logger.Tags.ADAPTR,
                )
                if (message.devices.isNotEmpty()) {
                    // MERGE into existing list — 0x12 is sent multiple times:
                    // at init (all devices) and after BT connect (just the connecting device).
                    // Never shrink the list; only add/update entries.
                    // BoxSettings DevList (0x19) is the authoritative full list.
                    val existingByMac = _deviceList.associateBy { it.btMac }.toMutableMap()
                    var changed = false
                    for ((mac, name) in message.devices) {
                        val existing = existingByMac[mac]
                        if (existing != null) {
                            // Update name if changed
                            if (existing.name != name) {
                                existingByMac[mac] = existing.copy(name = name)
                                changed = true
                            }
                        } else {
                            // New device not in current list
                            existingByMac[mac] = DeviceInfo(
                                btMac = mac,
                                name = name,
                                type = "", // Unknown from 0x12 — enriched when BoxSettings arrives
                            )
                            changed = true
                        }
                    }
                    if (changed || _deviceList.isEmpty()) {
                        _deviceList = existingByMac.values.toList()
                        _deviceList.forEachIndexed { idx, dev ->
                            logDebug(
                                "[DEVICE] PairedList[$idx]: mac=${dev.btMac}, name=${dev.name}, type=${dev.type.ifEmpty { "unknown" }}",
                                tag = Logger.Tags.ADAPTR,
                            )
                        }

                    }
                }
            }

            is InfoMessage -> {
                if (message.label == "SoftwareVersion") {
                    val version = message.value.trim()
                    if (version.matches(Regex("[A-Za-z0-9._+-]{1,48}"))) {
                        LiveDiagnostics.lastAdapterFirmware = version
                        DiagnosticJournal.record(Channel.USB, "adapter_firmware", "version" to version)
                    }
                }
                logDebug("[INFO] ${message.label}: ${message.value}", tag = Logger.Tags.ADAPTR)
            }

            is UnknownMessage -> {
                unknownMessageTypeCount++
                unknownMessageTypes.add(message.header.rawType)
                logWarn(
                    "[UNKNOWN] Unrecognized message type=0x${message.header.rawType.toString(16)} " +
                        "(${message.header.length}B) payload=${message.hexPreview()}",
                    tag = Logger.Tags.PROTO_UNKNOWN,
                )
            }
        }

        // Handle audio commands for mic capture
        if (message is AudioDataMessage && message.command != null) {
            handleAudioCommand(message.command, message.decodeType, message.rawCommandId)
        }
    }

    private fun processAudioData(message: AudioDataMessage) {
        // Handle volume ducking
        message.volumeDuration?.let {
            audioManager?.setDucking(message.volume)
            return
        }

        // Skip command messages
        if (message.command != null) return

        // Skip if no audio data
        val audioData = message.data ?: return

        // Track adapter's current audio decodeType (for mic format negotiation)
        lastIncomingDecodeType = message.decodeType

        // Write audio with offset+length to avoid copy
        // Two-factor routing: state flags + format match (not purpose) to prevent transition artifacts
        audioManager?.writeAudio(
            audioData,
            message.audioDataOffset,
            message.audioDataLength,
            message.audioType,
            message.decodeType,
            AudioRoutingState(
                isSiriActive = isSiriAudioActive,
                isPhoneCallActive = isPhoneCallAudioActive,
                isAlertActive = isAlertAudioActive,
            ),
            ocbmPurpose = message.ocbmPurpose,
        )
    }

    private fun handleAudioCommand(command: AudioCommand, messageDecodeType: Int = 5, rawCommandId: Int = command.id) {
        logDebug(
            "[AUDIO_CMD] ${command.name} (id=${command.id} siri=$isSiriAudioActive call=$isPhoneCallAudioActive alert=$isAlertAudioActive)",
            tag = Logger.Tags.AUDIO,
        )

        when (command) {
            AudioCommand.AUDIO_TBT_START,
            AudioCommand.AUDIO_NAVI_START -> {
                // TBT_START (byte 15) and NAVI_START (byte 6) both start nav audio.
                // TBT_START arrives ~97ms before NAVI_START in turn-by-turn sequences.
                // Whichever arrives first prepares the nav path; the second is a no-op
                // since onNavStarted() is idempotent.
                val cmdName = if (command == AudioCommand.AUDIO_TBT_START) "TBT_START" else "NAVI_START"
                logInfo("[AUDIO_CMD] Navigation audio START ($cmdName)", tag = Logger.Tags.AUDIO)
                audioManager?.onNavStarted()
            }

            AudioCommand.AUDIO_NAVI_STOP -> {
                logInfo("[AUDIO_CMD] Navigation audio STOP command received", tag = Logger.Tags.AUDIO)
                // Signal nav stopped - stop accepting new packets, but don't flush yet
                // (NAVI_COMPLETE will handle final cleanup including focus abandon)
                audioManager?.onNavStopped()
            }

            AudioCommand.AUDIO_NAVI_COMPLETE -> {
                logInfo("[AUDIO_CMD] Navigation audio COMPLETE command received", tag = Logger.Tags.AUDIO)
                // Explicit end-of-prompt signal from adapter - clean shutdown + abandon nav focus
                audioManager?.stopNavTrack()
            }

            AudioCommand.AUDIO_SIRI_START -> {
                logInfo("[AUDIO_CMD] Siri started - enabling microphone (mode: SIRI)", tag = Logger.Tags.MIC)
                val sinceButton = sinceLastSiriButtonMs()
                DiagnosticJournal.record(Channel.VOICE, "siri_started_by_phone", "sinceButtonDownMs" to sinceButton)
                LiveDiagnostics.lastSiriRequest = "phone opened Siri ${sinceButton?.let { "${it}ms after button down" } ?: "(no button press recorded)"}"
                activeVoiceMode = VoiceMode.SIRI
                isSiriAudioActive = true
                setPurpose(StreamPurpose.SIRI, command)
                startMicrophoneCapture(decodeType = 5, audioType = 3)
            }

            AudioCommand.AUDIO_PHONECALL_START -> {
                val micDecodeType = lastIncomingDecodeType
                logInfo("[AUDIO_CMD] Phone call started - enabling microphone (mode: PHONECALL, decodeType=$micDecodeType)", tag = Logger.Tags.MIC)
                activeVoiceMode = VoiceMode.PHONECALL
                isPhoneCallAudioActive = true
                // Fallback call-state source. Call audio coming up is unambiguous evidence
                // of a connected call, and unlike CALL_STATUS it is known to arrive on
                // stock adapter firmware. See CallStateTracker for the precedence rules.
                callStateTracker.onCallAudioStarted()?.let {
                    logInfo("[CALL_STATE] → ${it.state} (from call audio start)", tag = Logger.Tags.PHONE)
                    updateCrashlyticsCallState(it.state, it.direction?.name)
                }
                endPurpose(StreamPurpose.RINGTONE, command) // Call answered — ringtone is over
                setPurpose(StreamPurpose.PHONE_CALL, command)
                startMicrophoneCapture(decodeType = micDecodeType, audioType = 3)
            }

            AudioCommand.AUDIO_SIRI_STOP -> {
                // CRITICAL: Don't stop mic if phone call is active (Siri-initiated call scenario)
                // USB capture shows: PHONECALL_START arrives ~130ms BEFORE SIRI_STOP
                // NOTE: "~130ms" was observed on real hardware during development; the specific
                // USB capture is not checked in to this repo. The guard below is what matters:
                // if activeVoiceMode == PHONECALL, we keep the mic open regardless of ordering.
                // Always clear siri routing flag (audio routing is independent of mic lifecycle)
                isSiriAudioActive = false
                // Pause SIRI AudioTrack regardless of branch — the silence-write idle
                // path keeps it PLAYING otherwise, leaving the USAGE_ASSISTANT volume
                // context active and stealing volume routing from MEDIA after Siri ends.
                audioManager?.stopSiriTrack()
                if (activeVoiceMode == VoiceMode.PHONECALL) {
                    logInfo(
                        "[AUDIO_CMD] Siri stopped but phone call active - keeping mic for call",
                        tag = Logger.Tags.MIC,
                    )
                    logDebug(
                        "[AUDIO_PURPOSE] SIRI_STOP: siri routing cleared, keeping mic for PHONE_CALL",
                        tag = Logger.Tags.AUDIO_DEBUG,
                    )
                    // Don't stop mic or end SIRI AudioFocus — PHONE_CALL handles both
                } else {
                    logInfo("[AUDIO_CMD] Siri stopped - disabling microphone", tag = Logger.Tags.MIC)
                    activeVoiceMode = VoiceMode.NONE
                    endPurpose(StreamPurpose.SIRI, command)
                    stopMicrophoneCapture()
                }
            }

            AudioCommand.AUDIO_PHONECALL_STOP -> {
                logInfo("[AUDIO_CMD] Phone call stopped - disabling microphone", tag = Logger.Tags.MIC)
                activeVoiceMode = VoiceMode.NONE
                isPhoneCallAudioActive = false
                // Always clears the tracker, even against a CALL_STATUS-sourced state:
                // a missed "call ended" would otherwise leave the end-call button stealing
                // the vehicle's mute forever. See CallStateTracker's precedence note.
                callStateTracker.onCallAudioStopped()?.let {
                    logInfo("[CALL_STATE] → ${it.state} (from call audio stop)", tag = Logger.Tags.PHONE)
                    updateCrashlyticsCallState(it.state, it.direction?.name)
                }
                // Pause the phone-call AudioTrack BEFORE abandoning focus so AAOS
                // sees no active USAGE_VOICE_COMMUNICATION player. Without this,
                // the silence-write idle path keeps the track PLAYING and AAOS
                // keeps routing volume keys to the CALL group + ducking media.
                audioManager?.stopPhoneCallTrack()
                endPurpose(StreamPurpose.PHONE_CALL, command)
                stopMicrophoneCapture()
            }

            AudioCommand.AUDIO_MEDIA_START -> {
                logDebug("[AUDIO_CMD] Media audio START command received", tag = Logger.Tags.AUDIO)
                // Adapter signals media resuming — clear any residual adapter ducking from
                // a previous voice session (Siri/phone call). The adapter does not send an
                // explicit volume=1.0 restore packet; MEDIA_START is the session boundary.
                audioManager?.setDucking(1.0f)
                endPurpose(StreamPurpose.RINGTONE, command) // Safety net — abandon before MEDIA focus request
                setPurpose(StreamPurpose.MEDIA, command)
            }

            AudioCommand.AUDIO_MEDIA_STOP -> {
                logDebug("[AUDIO_CMD] Media audio STOP command received", tag = Logger.Tags.AUDIO)
                endPurpose(StreamPurpose.MEDIA, command)
            }

            AudioCommand.AUDIO_ALERT_START -> {
                logDebug("[AUDIO_CMD] Alert started", tag = Logger.Tags.AUDIO)
                isAlertAudioActive = true
                setPurpose(StreamPurpose.ALERT, command)
            }

            AudioCommand.AUDIO_ALERT_STOP -> {
                logDebug("[AUDIO_CMD] Alert stopped", tag = Logger.Tags.AUDIO)
                isAlertAudioActive = false
                endPurpose(StreamPurpose.ALERT, command)
                endPurpose(StreamPurpose.RINGTONE, command) // Call declined/missed — ringtone is over
            }

            AudioCommand.AUDIO_OUTPUT_START -> {
                logDebug("[AUDIO_CMD] Audio output START command received", tag = Logger.Tags.AUDIO)
            }

            AudioCommand.AUDIO_OUTPUT_STOP -> {
                logDebug("[AUDIO_CMD] Audio output STOP command received", tag = Logger.Tags.AUDIO)
            }

            AudioCommand.AUDIO_INCOMING_CALL_INIT -> {
                // No-op: RINGTONE has no AudioTrack slot and no audio data routing.
                // ALERT_START follows ~1s later and independently handles focus.
                // Previously this called setPurpose(RINGTONE) which acquired AUDIOFOCUS_GAIN_TRANSIENT
                // but was never abandoned (no INCOMING_CALL_STOP exists in the protocol), causing
                // permanent media silence after phone calls.
                logInfo("[AUDIO_CMD] Incoming call ring (AudioCmd 14)", tag = Logger.Tags.AUDIO)
                // Fallback ringing signal for firmware that does not emit CALL_STATUS.
                // Only promotes from a no-call state, so it cannot overwrite the richer
                // CALL_STATUS view of the same call.
                callStateTracker.onIncomingCallRing()?.let {
                    logInfo("[CALL_STATE] → ${it.state} ${it.direction} (from ring)", tag = Logger.Tags.PHONE)
                    updateCrashlyticsCallState(it.state, it.direction.name)
                }
            }

            AudioCommand.AUDIO_INPUT_CONFIG -> {
                logDebug("[AUDIO_CMD] AUDIO_INPUT_CONFIG received (decodeType=$messageDecodeType)", tag = Logger.Tags.AUDIO)
                lastIncomingDecodeType = messageDecodeType
                // If mic is active, restart capture at the adapter's requested format
                // (mirrors Autokit: case 3 → a.i = w.a → h.h(c(w.a, true)))
                if (isMicrophoneCapturing && currentMicDecodeType != messageDecodeType) {
                    logInfo("[AUDIO_CMD] INPUT_CONFIG: switching mic from decodeType=$currentMicDecodeType to $messageDecodeType", tag = Logger.Tags.MIC)
                    stopMicrophoneCapture()
                    startMicrophoneCapture(decodeType = messageDecodeType, audioType = currentMicAudioType)
                }
            }

            AudioCommand.UNKNOWN -> {
                unknownAudioCommandCount++
                unknownAudioCommandIds.add(rawCommandId)
                logWarn(
                    "[AUDIO_CMD] Unknown audio command rawId=$rawCommandId (0x${rawCommandId.toString(16)})",
                    tag = Logger.Tags.PROTO_UNKNOWN,
                )
            }
        }
    }

    /** Request AudioFocus for a stream purpose. */
    private fun setPurpose(purpose: StreamPurpose, trigger: AudioCommand) {
        if (!config.audioTransferMode) {
            audioManager?.onPurposeChanged(purpose)
        }
        logDebug(
            "[AUDIO_PURPOSE] → $purpose (trigger: ${trigger.name} voiceMode: $activeVoiceMode)",
            tag = Logger.Tags.AUDIO_DEBUG,
        )
    }

    /** Abandon AudioFocus for a stream purpose. */
    private fun endPurpose(purpose: StreamPurpose, trigger: AudioCommand) {
        if (!config.audioTransferMode) {
            audioManager?.onPurposeEnded(purpose)
        }
        logDebug(
            "[AUDIO_PURPOSE] Ended $purpose (trigger: ${trigger.name})",
            tag = Logger.Tags.AUDIO_DEBUG,
        )
    }

    private fun startMicrophoneCapture(
        decodeType: Int,
        audioType: Int,
    ) {
        if (isMicrophoneCapturing) {
            if (currentMicDecodeType == decodeType && currentMicAudioType == audioType) {
                return
            }
            stopMicrophoneCapture()
        }

        val started = microphoneManager?.start(decodeType) ?: false
        if (started) {
            isMicrophoneCapturing = true
            currentMicDecodeType = decodeType
            currentMicAudioType = audioType

            // Start send loop
            // HAZARD: java.util.Timer.scheduleAtFixedRate silently terminates the Timer if
            // the TimerTask.run() throws an uncaught exception. If sendMicrophoneData ever
            // throws (e.g., adapterDriver?.sendAudio RuntimeException on concurrent close),
            // the mic pipeline dies permanently for this session — isMicrophoneCapturing
            // stays true, blocking restart. Wrap the run() body in try/catch if this becomes
            // a real failure mode. Compare to AdapterDriver.kt's HeartbeatTimer which does wrap.
            // 20ms period paired with the 320B/640B chunk sizes in sendMicrophoneData (both
            // derived from 20ms @ 8kHz/16kHz mono PCM). If either changes without the other,
            // the mic stream underruns.
            micSendTimer =
                Timer().apply {
                    scheduleAtFixedRate(
                        object : TimerTask() {
                            override fun run() {
                                sendMicrophoneData()
                            }
                        },
                        0,
                        20,
                    ) // 20ms interval
                }

            logInfo("Microphone capture started", tag = Logger.Tags.MIC)
        }
    }

    private fun stopMicrophoneCapture() {
        if (!isMicrophoneCapturing) return

        micSendTimer?.cancel()
        micSendTimer = null

        microphoneManager?.stop()
        isMicrophoneCapturing = false

        logInfo("Microphone capture stopped", tag = Logger.Tags.MIC)
    }

    private fun sendMicrophoneData() {
        if (!isMicrophoneCapturing) return

        val chunkSize = if (currentMicDecodeType == 3) 320 else 640 // 20ms at 8kHz or 16kHz mono
        val data = microphoneManager?.readChunk(maxBytes = chunkSize) ?: return
        if (data.isNotEmpty()) {
            adapterDriver?.sendAudio(
                data = data,
                decodeType = currentMicDecodeType,
                audioType = currentMicAudioType,
            )
        }
    }

    // DEBUG helper: emit a possibly-long iAP2 hex string across multiple log lines so the
    // full payload survives logcat's per-line ~4000 char cap. Single short strings fit in
    // one line. Strip together with processMediaMetadata's [NAVI_JSON_RX] block before
    // production release.
    private fun logIap2Field(
        name: String,
        hex: String,
    ) {
        val chunkSize = 3500
        val total = (hex.length + chunkSize - 1) / chunkSize
        if (total <= 1) {
            logInfo("[NAVI_JSON_RX:$name len=${hex.length}] $hex", tag = Logger.Tags.NAVI)
            return
        }
        for (i in 0 until total) {
            val s = i * chunkSize
            val e = minOf(s + chunkSize, hex.length)
            logInfo(
                "[NAVI_JSON_RX:$name len=${hex.length} chunk=${i + 1}/$total] ${hex.substring(s, e)}",
                tag = Logger.Tags.NAVI,
            )
        }
    }

    private fun processMediaMetadata(message: MediaDataMessage) {
        if (message.type == MediaType.NAVI_JSON) {
            if (!AdapterConfigPreference.getInstance(context).getClusterNavigationSync()) return

            val payload = message.payload
            val stateHex = payload["_iap2"] as? String
            val routeHex = payload["_iap2m"] as? String
            if (BuildConfig.DEBUG) {
                stateHex?.let { logIap2Field("_iap2", it) }
                routeHex?.let { logIap2Field("_iap2m", it) }
            }
            val status = (payload["NaviStatus"] as? Number)?.toInt()
            val newRoute = status != 0 && status != 2 && routeHex != null &&
                com.carlink.navigation.compose.ComposedIconStore.submitRoute(routeHex)
            NavigationStateManager.onNaviJson(
                payload,
                stateHex?.takeUnless(com.carlink.navigation.Iap2LaneParser::isLaneFrame)
                    ?.let(com.carlink.navigation.Iap2StateParser::parse),
                newRoute = newRoute,
            )
            return
        }

        // Route AA maneuver icons to NavigationStateManager (sub-type 201)
        if (message.type == MediaType.NAVI_IMAGE) {
            // NOTE: getClusterNavigationSync() is read at message time, NOT cached —
            // a user toggling cluster navigation in AdapterConfigurationDialog takes effect
            // on the next NAVI_* message, no restart needed.
            if (AdapterConfigPreference.getInstance(context).getClusterNavigationSync()) {
                val imageData = message.payload["NaviImage"] as? ByteArray
                if (imageData != null) {
                    NavigationStateManager.onNaviImage(imageData)
                } else {
                    logWarn("[NAVI_ICON] NAVI_IMAGE message with no image data", tag = Logger.Tags.NAVI)
                }
            }
            return
        }

        // Android Auto album art arrives as a standalone MEDIA_DATA subtype 2 message (PNG).
        // Cache it and push a metadata update so MediaSession gets the cover immediately,
        // without waiting for the next subtype-1 JSON tick which carries no image bytes.
        if (message.type == MediaType.ALBUM_COVER_AA) {
            val coverBytes = message.payload["AlbumCover"] as? ByteArray
            if (coverBytes != null) {
                lastAlbumCover = coverBytes
                mediaSessionManager?.updateMetadata(
                    title = lastMediaSongName,
                    artist = lastMediaArtistName,
                    album = lastMediaAlbumName,
                    appName = lastMediaAppName,
                    albumArt = lastAlbumCover,
                    duration = lastDuration,
                )
            }
            return
        }

        // CallStatus JSON (subtype 100) — iAP2 CallStateEngine forwarding.
        //
        // This is the authoritative call-state feed and the only one that carries direction,
        // which is what lets the end-call button distinguish "reject an incoming call" from
        // "hang up an active one" (see VehicleKeyRouter). It used to be logged and thrown
        // away, which is why call control had to forward hang-ups blind.
        //
        // PRIVACY: CallName / CallNumber are present in the payload and are deliberately
        // neither stored nor logged. Only status and direction feed the tracker.
        if (message.type == MediaType.CALL_STATUS) {
            val status = message.payload["CallStatus"] as? Int ?: -1
            val direction = message.payload["CallDirection"] as? Int
            val changed = callStateTracker.onCallStatus(status, direction)
            if (status == -1) {
                DiagnosticJournal.warn(Channel.CALL, "call_status_unparsed", "keys" to message.payload.keys.sorted().joinToString(","))
            }
            if (changed != null) {
                DiagnosticJournal.record(Channel.CALL, "call_status_raw", "status" to status, "direction" to direction)
                logInfo(
                    "[CALL_STATUS] ${changed.state} ${changed.direction} (raw status=$status direction=$direction)",
                    tag = Logger.Tags.PHONE,
                )
                updateCrashlyticsCallState(changed.state, changed.direction?.name)
            }
            return
        }

        // Unknown MediaData subtype — log everything for protocol discovery
        if (message.type == MediaType.UNKNOWN) {
            unknownMediaSubtypeCount++
            val subtype = message.payload["_unknownSubtype"]
            if (subtype is Int) unknownMediaSubtypes.add(subtype)
            val hex = message.payload["_hexPreview"] ?: ""
            logWarn(
                "[MEDIA_UNKNOWN] Unrecognized MediaData subtype=$subtype " +
                    "(${message.header.length}B) payload=$hex",
                tag = Logger.Tags.PROTO_UNKNOWN,
            )
            return
        }

        val payload = message.payload

        // Extract new song title (if present)
        val newSongName = (payload["MediaSongName"] as? String)?.takeIf { it.isNotEmpty() }

        // WHY we snapshot previous state before the song-change reset:
        // Android Auto sends metadata in split increments across consecutive
        // frames (frame 1: title only; frame 2: artist only; frame 3: album).
        // The prior metadataChanged predicate compared only title+cover, so
        // artist/album/appName-only updates were silently dropped — cluster
        // showed title without artist until the next song change. Capturing
        // previous* here lets metadataChanged below detect incremental changes
        // even after lastMediaArtistName/etc. have been overwritten.
        val previousSongName = lastMediaSongName
        val previousArtist = lastMediaArtistName
        val previousAlbum = lastMediaAlbumName
        val previousAppName = lastMediaAppName
        val previousDuration = lastDuration

        // Detect song change — clear all cached metadata to prevent stale data mixing
        if (newSongName != null && newSongName != previousSongName) {
            lastMediaSongName = null
            lastMediaArtistName = null
            lastMediaAlbumName = null
            lastAlbumCover = null
            lastDuration = 0L
            lastPosition = 0L
            // Keep appName - typically doesn't change mid-session
        }

        // Extract text metadata
        newSongName?.let {
            lastMediaSongName = it
        }
        val newArtist = (payload["MediaArtistName"] as? String)?.takeIf { it.isNotEmpty() }
        newArtist?.let { lastMediaArtistName = it }
        val newAlbum = (payload["MediaAlbumName"] as? String)?.takeIf { it.isNotEmpty() }
        newAlbum?.let { lastMediaAlbumName = it }
        val newAppName = (payload["MediaAPPName"] as? String)?.takeIf { it.isNotEmpty() }
        newAppName?.let { lastMediaAppName = it }

        // Process album cover after song change detection
        val albumCover = payload["AlbumCover"] as? ByteArray
        if (albumCover != null) {
            lastAlbumCover = albumCover
        }

        // Extract playback fields (missing before: position, duration, play status)
        val duration = (payload["MediaSongDuration"] as? Number)?.toLong() ?: lastDuration
        val position = (payload["MediaSongPlayTime"] as? Number)?.toLong() ?: lastPosition
        val playStatus = (payload["MediaPlayStatus"] as? Number)?.toInt()
        val isPlaying = if (playStatus != null) playStatus == 1 else lastIsPlaying

        // Cache playback fields
        lastDuration = duration
        lastPosition = position
        lastIsPlaying = isPlaying

        val mediaInfo =
            MediaInfo(
                songTitle = lastMediaSongName,
                songArtist = lastMediaArtistName,
                albumName = lastMediaAlbumName,
                appName = lastMediaAppName,
                albumCover = lastAlbumCover,
                duration = duration,
                position = position,
                isPlaying = isPlaying,
            )

        // WHY this broader predicate: AA's incremental metadata stream would
        // otherwise suppress legitimate artist/album/appName/duration-only
        // updates. Position-only ticks (~95% of messages) still short-circuit
        // because none of the guarded fields change between them.
        val metadataChanged =
            (newSongName != null && newSongName != previousSongName) ||
                (newArtist != null && newArtist != previousArtist) ||
                (newAlbum != null && newAlbum != previousAlbum) ||
                (newAppName != null && newAppName != previousAppName) ||
                albumCover != null ||
                (duration > 0 && duration != previousDuration)

        if (metadataChanged) {
            // Full metadata update (title/artist/album/cover/duration)
            mediaSessionManager?.updateMetadata(
                title = mediaInfo.songTitle,
                artist = mediaInfo.songArtist,
                album = mediaInfo.albumName,
                appName = mediaInfo.appName,
                albumArt = mediaInfo.albumCover,
                duration = duration,
            )

            // Update foreground notification with current now-playing
            CarlinkMediaBrowserService.updateNowPlaying(mediaInfo.songTitle, mediaInfo.songArtist)
        }

        // Always update playback state (position ticks are the common case)
        mediaSessionManager?.updatePlaybackState(playing = isPlaying, position = position)

        if (BuildConfig.DEBUG) {
            val songChanged = newSongName != null && newSongName != previousSongName
            logDebug(
                "[MEDIA_DATA] " +
                    (if (songChanged) "[SONG_CHANGE] " else "") +
                    "title=${newSongName ?: "·"} artist=${newArtist ?: "·"} album=${newAlbum ?: "·"} " +
                    "app=${newAppName ?: "·"} art=${albumCover?.size ?: 0}B " +
                    "dur=${duration}ms pos=${position}ms playing=$isPlaying " +
                    "→ pushedMetadata=$metadataChanged",
                tag = Logger.Tags.MEDIA,
            )
        }
    }

    /**
     * Error handler for adapter communication failures.
     *
     * Performs full session cleanup (matching stop()) so that start() called
     * from reconnect sees a clean slate. Without this, start() finds a non-null
     * adapterDriver, calls stop(), which calls cancelReconnect() — killing the
     * very coroutine that invoked start().
     *
     * For USB disconnects, schedules auto-reconnect with exponential backoff.
     */
    @Synchronized
    private fun handleError(error: String, device: UsbDeviceWrapper) {
        if (released || usbDevice !== device) return
        val failedDriver = adapterDriver
        usbDevice = null
        adapterDriver = null
        _ocbmWiredOnly.value = null
        _ocbmPairing.value = null
        _ocbmPhones.value = null

        clearPairTimeout()

        logError("Adapter error: $error", tag = Logger.Tags.ADAPTR)
        val callAtError = callStateTracker.snapshot.state
        DiagnosticJournal.warn(Channel.SESSION, "session_error", "error" to error, "state" to state, "call" to callAtError)
        if (callAtError != CallState.IDLE && callAtError != CallState.UNKNOWN) {
            DiagnosticJournal.warn(Channel.CALL, "session_lost_mid_call", "call" to callAtError)
        }

        // Full session state reset (mirrors stop() minus cancelReconnect/graceful teardown)
        cancelDelayedKeyframe()
        negotiationRejected = false
        pendingConnectTarget = null
        lastConnectTargetMac = null
        currentPhoneType = null
        currentWifi = null
        videoPhoneTypeInferred = false
        codecDeferred = true
        videoEncoderType = 2
        videoOffScreen = 0
        callback?.onPhoneTypeChanged(PhoneType.UNKNOWN)
        clearCachedMediaMetadata()
        activeVoiceMode = VoiceMode.NONE
        isSiriAudioActive = false
        isPhoneCallAudioActive = false
        isAlertAudioActive = false
        resetInputAndCallState()
        nightModeSync.onSessionEnded() // Next session must re-send appearance state
        stopMicrophoneCapture()
        gnssForwarder?.stop()

        // Stop adapter driver (heartbeat, reading loop) and close USB.
        // Skip graceful teardown — USB is likely dead.
        failedDriver?.stop()
        device.close()

        if (audioInitialized) {
            audioManager?.release()
            audioInitialized = false
        }

        val failure = recovery.onTransportFailure(error.contains("no initial response"), SystemClock.elapsedRealtime())
        CrashReporter.setKey("consecutive_no_response", failure.noResponses)
        CrashReporter.setKey("short_lived_sessions", failure.shortSessions)

        setState(State.DISCONNECTED)
        when (failure.reason) {
            AdapterRecoveryPolicy.Reason.NO_RESPONSE -> {
                setStatusText("Adapter not responding — reboot adapter")
                logWarn("[ESCALATION] Pattern A: ${failure.noResponses} consecutive no-response errors", tag = Logger.Tags.USB)
            }
            AdapterRecoveryPolicy.Reason.SHORT_SESSIONS -> {
                setStatusText("Connection unstable — reboot adapter")
                logWarn("[ESCALATION] Pattern C: ${failure.shortSessions} short-lived sessions", tag = Logger.Tags.USB)
            }
            else -> if (failure.noResponses == 1) setStatusText("Adapter not responding — reconnecting...")
        }

        // Always reconnect. Every path into handleError originates in the AdapterDriver
        // read loop's onError (UsbDeviceWrapper read-timeout branches, or a raw
        // `e.message` from the loop's catch), so all of them are transport failures and
        // all of them are recoverable by re-running start().
        //
        // This used to be gated on isUsbDisconnectError(error), which pattern-matched the
        // message text for "disconnect"/"detach"/"transfer"/"usb". The generic catch in
        // UsbDeviceWrapper forwards an arbitrary exception message, so any failure whose
        // text missed all four substrings (e.g. an IllegalStateException, or a message of
        // just "null") scheduled NO reconnect at all and parked the app in DISCONNECTED
        // until the user intervened — a root cause of issue #1. Classifying recoverability
        // by substring-matching human-readable text was the defect; the call site knows
        // the error class, so the gate is gone rather than extended with more substrings.
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        val retry = recovery.nextRetry()
        if (retry == null) {
            val giveUpMessage = when (recovery.giveUpReason()) {
                AdapterRecoveryPolicy.Reason.NO_RESPONSE -> "Adapter not responding — reboot adapter"
                AdapterRecoveryPolicy.Reason.SHORT_SESSIONS -> "Connection unstable — reboot adapter"
                AdapterRecoveryPolicy.Reason.PHONE_NOT_RECONNECTING -> "Phone not reconnecting — reboot adapter"
                AdapterRecoveryPolicy.Reason.ADAPTER_UNAVAILABLE -> "Adapter not responding — unplug and replug adapter"
            }
            logWarn("[RECONNECT] Max attempts reached: $giveUpMessage", tag = Logger.Tags.USB)
            setStatusText(giveUpMessage)
            CarlinkMediaBrowserService.stopConnectionForeground(context)
            return
        }

        CarlinkMediaBrowserService.startConnectionForeground(context)
        val progress = "${retry.attempt}/${AdapterRecoveryPolicy.MAX_ATTEMPTS}"
        logInfo("[RECONNECT] Scheduling attempt $progress in ${retry.delayMs}ms", tag = Logger.Tags.USB)
        setStatusText("Reconnecting ($progress)...")

        reconnectJob = scope.launch {
            delay(retry.delayMs)
            if (state == State.DISCONNECTED) {
                logInfo("[RECONNECT] Attempting reconnection...", tag = Logger.Tags.USB)
                try {
                    withContext(Dispatchers.IO) { start("reconnect") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError("[RECONNECT] Reconnection failed: ${e.message}", tag = Logger.Tags.USB)
                }
            } else {
                logInfo("[RECONNECT] Already connected, cancelling reconnect", tag = Logger.Tags.USB)
                recovery.resetAttempts()
            }
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        recovery.resetAttempts()
    }

    private fun clearPairTimeout() {
        pairTimeout?.cancel()
        pairTimeout = null
    }

    /**
     * Schedule keyframe requests for CarPlay sessions.
     *
     * 1. Initial delayed request (2.5s): The adapter sends a natural SPS+PPS+IDR at session
     *    start which the codec decodes immediately. This delayed request serves as a cold-start
     *    safety net — if the decoder is poisoned (observed on Intel hardware, first session only),
     *    the fresh IDR on a now-warm codec clears the poisoned state.
     *
     * 2. Periodic interval (30s): Passive self-healing against mid-session decoder corruption
     *    from platform instability. The GM Info 3.7 Intel Atom x7-A3960 platform has a
     *    poorly designed VPU/USB subsystem where silent decoder corruption can occur from
     *    USB bulk stalls, GHS hypervisor interrupts, or Intel VPU firmware bugs — factors
     *    outside the app's control. The watchdog only catches complete decode failure (Rx>0,
     *    Dec=0), NOT progressive quality degradation from corrupted reference frames.
     *    A periodic IDR is the only fix for silent corruption.
     *    NOTE: the GM Info 3.7 / Intel Atom x7-A3960 rationale was observed on real hardware
     *    during development; there is no in-tree capture or datasheet reference that proves
     *    the VPU/USB failure modes listed above. Treat it as the author's best explanation
     *    for why the periodic keyframe exists — the *behavior* (30s IDR cures silent
     *    corruption in the field) is what's load-bearing.
     *
     *    CarPlay encoder teardown is invisible to the user at any reasonable interval.
     *    The 30s value is configurable per-platform — 2s was used historically with no
     *    user-visible impact. Shorter intervals trade iPhone encoder overhead for faster
     *    corruption recovery. Adjust the delay value below as needed.
     *
     * Cancels any pending request first. AA must NOT use this — FRAME resets phone UI.
     */
    @Synchronized
    private fun scheduleDelayedKeyframe() {
        frameIntervalJob?.cancel()
        frameIntervalJob =
            scope.launch(Dispatchers.IO) {
                logInfo("[FRAME_INTERVAL] CarPlay keyframe scheduled (2.5s initial, 30s periodic)", tag = Logger.Tags.VIDEO)

                // Initial delayed keyframe — cold-start safety net
                delay(2500)
                val initialSent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
                logInfo("[FRAME_INTERVAL] CarPlay initial keyframe sent=$initialSent", tag = Logger.Tags.VIDEO)

                // Periodic keyframe — mid-session self-healing for unstable platforms (GM Intel VPU)
                var requestCount = 0
                while (isActive) {
                    delay(30000)
                    requestCount++
                    val sent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
                    logDebug("[FRAME_INTERVAL] CarPlay periodic keyframe #$requestCount sent=$sent", tag = Logger.Tags.VIDEO)
                }
            }
    }

    /**
     * Cancel any pending delayed keyframe request.
     */
    @Synchronized
    private fun cancelDelayedKeyframe() {
        val wasActive = frameIntervalJob?.isActive == true
        if (wasActive) {
            logDebug("[FRAME_INTERVAL] Cancelling pending delayed keyframe", tag = Logger.Tags.VIDEO)
            frameIntervalJob?.cancel()
        }
        frameIntervalJob = null
    }

    /**
     * Create a video processor for direct USB -> codec data flow.
     * [DIRECT_HANDOFF]: Data is already in a buffer. Feed codec directly or drop.
     *
     * Video header structure (20 bytes):
     * - offset 0: width (4 bytes)
     * - offset 4: height (4 bytes)
     * - offset 8: encoderState (4 bytes) - flags bitmask: bit 0=offScreen, bits 2-3=encoderType (raw→0=H265, 1=H264, 2=MJPEG; mapping verified against AutoKit source). Echoed in touch-payload flag word for AutoKit compat.
     * - offset 12: pts (4 bytes) - SOURCE PRESENTATION TIMESTAMP (milliseconds, logged only — codec uses elapsed-time PTS)
     * - offset 16: flags (4 bytes) - usually 0 (reserved)
     */
    private fun createVideoProcessor(device: UsbDeviceWrapper): UsbDeviceWrapper.VideoDataProcessor {
        return object : UsbDeviceWrapper.VideoDataProcessor {
            override fun processVideoDirect(
                data: ByteArray,
                dataLength: Int,
                sourcePtsMs: Int,
            ) {
                if (usbDevice !== device) return
                val renderer =
                    h264Renderer ?: run {
                        // Data already read by UsbDeviceWrapper — just discard by returning
                        val now = System.currentTimeMillis()
                        if (now - lastVideoDiscardWarningTime > 2000) {
                            lastVideoDiscardWarningTime = now
                            logWarn("Video frame discarded - H264Renderer not initialized.", tag = Logger.Tags.VIDEO)
                        }
                        return
                    }

                // Start codec on first video if still deferred (PLUGGED arrived but was CarPlay,
                // or fallback for protocols that send video before PLUGGED).
                if (codecDeferred) {
                    startCodecIfDeferred()
                }

                if (++videoFrameCount % 30 == 0L) {
                    logVideoUsb { "processVideoDirect: frame=$videoFrameCount dataLength=$dataLength, pts=$sourcePtsMs" }
                }

                // Parse encoder state from video header for touch flags (AutoKit compatibility).
                // Offset 8: bitmask convention — bit 0 = offScreen, bits 2-3 = encoderType.
                // Confirmed against AutoKit: its video-header parser extracts `(i9 >> 2) & 3` and
                // applies the exact mapping below (0→H265, 1→H264, 2→MJPEG), then stores both
                // values in member fields and packs them into the touch payload at offset 12
                // as `encoderType | (offScreen << 16)` — identical to [MessageSerializer.serializeSingleTouch].
                // Values echoed in touch payload only — not used for codec decisions.
                if (dataLength >= 12) {
                    val flags =
                        (data[8].toInt() and 0xFF) or ((data[9].toInt() and 0xFF) shl 8) or
                            ((data[10].toInt() and 0xFF) shl 16) or ((data[11].toInt() and 0xFF) shl 24)
                    videoOffScreen = flags and 1
                    val rawEncoder = (flags shr 2) and 3
                    videoEncoderType =
                        when (rawEncoder) {
                            0 -> 2

                            // H265
                            1 -> 1

                            // H264
                            2 -> 4

                            // MJPEG
                            else -> 2
                        }
                }

                // Infer phone type from video header if PLUGGED was missed (mid-session rejoin).
                // Video header: [0..3]=width, [4..7]=height (LE int32). AA tiers are exactly
                // 800x480, 1280x720, or 1920x1080. CarPlay uses arbitrary display dims.
                if (!videoPhoneTypeInferred && currentPhoneType == null && dataLength >= 8) {
                    videoPhoneTypeInferred = true
                    val w =
                        (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8) or
                            ((data[2].toInt() and 0xFF) shl 16) or ((data[3].toInt() and 0xFF) shl 24)
                    val h =
                        (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8) or
                            ((data[6].toInt() and 0xFF) shl 16) or ((data[7].toInt() and 0xFF) shl 24)
                    val isAaTier = (w == 1920 && h == 1080) || (w == 1280 && h == 720) || (w == 800 && h == 480)
                    if (isAaTier) {
                        logInfo("[VIDEO] Inferred ANDROID_AUTO from video header ${w}x$h (mid-session)", tag = Logger.Tags.VIDEO)
                        currentPhoneType = PhoneType.ANDROID_AUTO
                        h264Renderer?.setAndroidAutoMode(true)
                        callback?.onPhoneTypeChanged(PhoneType.ANDROID_AUTO)
                    } else {
                        logInfo("[VIDEO] Inferred CARPLAY from video header ${w}x$h (mid-session)", tag = Logger.Tags.VIDEO)
                        currentPhoneType = PhoneType.CARPLAY
                        h264Renderer?.setAndroidAutoMode(false)
                        callback?.onPhoneTypeChanged(PhoneType.CARPLAY)
                        scheduleDelayedKeyframe()
                    }
                }

                // Skip 20-byte video header, feed H.264 data directly to codec
                if (dataLength > 20) {
                    renderer.feedDirect(data, 20, dataLength - 20)
                }
            }
        }
    }

    private fun tryPrestageCodecCsd(btMac: String) {
        val cacheKey = "${btMac}_${config.width}x${config.height}"
        val prefs = context.getSharedPreferences("carlink_csd_cache", Context.MODE_PRIVATE)
        val spsB64 = prefs.getString("sps_$cacheKey", null) ?: return
        val ppsB64 = prefs.getString("pps_$cacheKey", null) ?: return

        val sps = android.util.Base64.decode(spsB64, android.util.Base64.NO_WRAP)
        val pps = android.util.Base64.decode(ppsB64, android.util.Base64.NO_WRAP)

        logInfo("[DEVICE] CSD cache hit for $cacheKey — pre-warming codec", tag = Logger.Tags.VIDEO)
        h264Renderer?.configureWithCsd(sps, pps)
    }

    private fun parseDevList(json: JSONObject): List<DeviceInfo> {
        val arr = json.optJSONArray("DevList") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id", "")
            if (id.isEmpty()) return@mapNotNull null
            DeviceInfo(
                btMac = id,
                name = obj.optString("name", id), // fallback to MAC if no name
                type = obj.optString("type", ""),
                lastConnected = obj.optString("time", "").ifEmpty { null },
                rfcomm = obj.optString("rfcomm", "").ifEmpty { null },
            )
        }
    }

    private fun log(message: String) {
        logDebug(message, tag = Logger.Tags.ADAPTR)
    }

    // NOTE: [dumpUnknownSummary] fires only from [stop]. Both [handleError] and
    // [rebootAdapter] silently discard the per-session unknown-message counters when they
    // reset state. If you ever need PROTO_UNKNOWN forensics from an error-recovery path
    // (e.g. debugging why a session died from an unrecognized command), add a
    // dumpUnknownSummary() call on those exit paths too — today only "clean" stops emit
    // the [SESSION_SUMMARY] log.
    private fun resetUnknownCounters() {
        unknownMessageTypeCount = 0
        unknownMediaSubtypeCount = 0
        unknownCommandCount = 0
        unknownAudioCommandCount = 0
        unknownPhoneTypeCount = 0
        unknownBoxSettingsKeyCount = 0
        unknownMessageTypes.clear()
        unknownMediaSubtypes.clear()
        unknownCommandIds.clear()
        unknownAudioCommandIds.clear()
        videoFrameCount = 0L
    }

    private fun dumpUnknownSummary() {
        val total = unknownMessageTypeCount + unknownMediaSubtypeCount +
            unknownCommandCount + unknownAudioCommandCount +
            unknownPhoneTypeCount + unknownBoxSettingsKeyCount
        if (total == 0) return

        val parts = mutableListOf<String>()
        if (unknownMessageTypeCount > 0)
            parts += "msgTypes=${unknownMessageTypeCount}x${unknownMessageTypes.map { "0x${it.toString(16)}" }}"
        if (unknownMediaSubtypeCount > 0)
            parts += "mediaSubtypes=${unknownMediaSubtypeCount}x$unknownMediaSubtypes"
        if (unknownCommandCount > 0)
            parts += "commands=${unknownCommandCount}x${unknownCommandIds.map { "0x${it.toString(16)}" }}"
        if (unknownAudioCommandCount > 0)
            parts += "audioCmds=${unknownAudioCommandCount}x$unknownAudioCommandIds"
        if (unknownPhoneTypeCount > 0)
            parts += "phoneTypes=${unknownPhoneTypeCount}x"
        if (unknownBoxSettingsKeyCount > 0)
            parts += "boxSettingsKeys=${unknownBoxSettingsKeyCount}x"
        logWarn(
            "[SESSION_SUMMARY] Unknown data received this session ($total total): ${parts.joinToString(", ")}",
            tag = Logger.Tags.PROTO_UNKNOWN,
        )
    }
}
