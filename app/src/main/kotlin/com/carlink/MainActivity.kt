package com.carlink

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.carlink.cluster.ClusterBindingController
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.diagnostics.LiveDiagnostics
import com.carlink.input.SteeringWheelKeyMapper
import com.carlink.logging.FileLogManager
import com.carlink.logging.LogPreset
import com.carlink.logging.Logger
import com.carlink.logging.LoggingPreferences
import com.carlink.logging.apply
import com.carlink.logging.logDebug
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import com.carlink.media.MediaSessionManager
import com.carlink.platform.OcbmDriveStateMonitor
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.KnownDevices
import com.carlink.ui.MainScreen
import com.carlink.ui.SettingsScreen
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.DisplayMode
import com.carlink.ui.settings.DisplayModePreference
import com.carlink.ui.theme.CarlinkTheme
import com.carlink.usb.UsbAuthorization
import com.carlink.usb.UsbDeviceIdentity
import com.carlink.util.IconAssets
import com.carlink.util.LogCallback
import com.carlink.util.WindowMetricsCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Main Activity — Entry Point for Carlink Native.
 *
 * The sole Activity in the app; owns every long-lived session object.
 *
 * Responsibilities:
 *  - Boot sequencing (logging → cluster component toggle → display mode → deferred
 *    CarlinkManager init) on the main thread.
 *  - Ownership of [CarlinkManager] and [FileLogManager] (nullable to survive being
 *    destroyed before init completes).
 *  - Runtime permission chain (mic → location; Android system dialogs are sequential,
 *    so the mic callback triggers the location request rather than firing in parallel).
 *  - Display-mode policy: four [DisplayMode] branches control system-bar visibility,
 *    cutout clipping, and SafeArea metadata. See [applyDisplayMode] + [initializeCarlinkManager].
 *  - In-place session reinit on display-mode change via [reinitializeForDisplayMode]
 *    (tier-2 restart; replaces the historical Process.killProcess approach).
 *  - USB attach (onNewIntent, via manifest intent-filter) + detach (BroadcastReceiver)
 *    handling for faster disconnect detection than USB-transfer error paths provide.
 *  - Cluster binding lifecycle through [ClusterBindingController].
 *  - Compose UI host: the top-level [CarlinkApp] composable keeps [MainScreen]
 *    continuously composed (to preserve the VideoSurface / HWC plane) and slides
 *    [SettingsScreen] on top via AnimatedVisibility rather than replacing it.
 */
class MainActivity : ComponentActivity() {
    // Nullable to prevent UninitializedPropertyAccessException if Activity
    // is destroyed before initialization completes (e.g., low memory kill)
    private var carlinkManager: CarlinkManager? = null
    private var fileLogManager: FileLogManager? = null

    /**
     * App-scope MediaSession reference. Owned and lifecycle-managed by
     * [CarlinkMediaBrowserService] — this Activity only reads the live singleton via
     * [MediaSessionManager.instance] / [MediaSessionManager.getOrCreate] to pass into
     * [CarlinkManager]. Never released from here; the MBS releases on its own
     * `onDestroy`. Survival across tier-2 CarlinkManager rebuilds is now a property of
     * the Service lifecycle (Service stays alive across Activity destruction), not a
     * property of this field.
     *
     * Boot-race fix (2026-05-03): previously this Activity created the manager, which
     * meant the session didn't exist until the user tapped the launcher icon — AAOS
     * auto-launches the MBS at boot and probes onGetSession within ~50ms, so the
     * Activity-scoped initialize never won the race. Ownership moved to MBS.onCreate.
     */
    private var mediaSessionManager: MediaSessionManager? = null

    /**
     * LogCallback routed to the app's [com.carlink.logging.Logger] + any active file log.
     * Passed to [MediaSessionManager] so its lifecycle events surface through the same
     * infrastructure that [CarlinkManager] uses. Stable singleton — one instance per
     * Activity lifetime, safe to share across rebuilds.
     */
    private val mediaSessionLogCallback =
        object : LogCallback {
            override fun log(message: String) {
                logInfo(message, tag = "MEDIA_SESSION")
            }

            override fun log(tag: String, message: String) {
                logInfo(message, tag = tag)
            }
        }
    // Main-thread-only invariant: written in reinitializeForDisplayMode() and read from
    // initializeCarlinkManager()/onResume(). Both sides dispatch on the main thread
    // (decorView.post, postDelayed, lifecycle callbacks), so no @Volatile needed.
    private var currentDisplayMode: DisplayMode = DisplayMode.SYSTEM_UI_VISIBLE

    // Observable state for Compose — replacement triggers recomposition of CarlinkApp
    private val carlinkManagerState = mutableStateOf<CarlinkManager?>(null)
    private val displayModeState = mutableStateOf(DisplayMode.SYSTEM_UI_VISIBLE)

    private var reinitJob: Job? = null
    private val reinitializing = mutableStateOf(false)
    private var drivingRestricted by mutableStateOf(true)
    private var driveStateMonitor: OcbmDriveStateMonitor? = null
    private val clusterBinding = ClusterBindingController(this) { !drivingRestricted }

    private companion object {
        // Accessed on main. A recreated Activity waits for its predecessor to release USB.
        private var managerReleaseJob: Job? = null
    }



    /**
     * BroadcastReceiver for USB device attachment events.
     *
     * This is what makes reconnect work **without** depending on the app being the system's
     * default handler for the Auto Box. The platform's
     * `UsbProfileGroupSettingsManager.deviceAttached()` sends the
     * `ACTION_USB_DEVICE_ATTACHED` broadcast to all users *before* it resolves which
     * activity (if any) to launch — so a runtime-registered receiver sees the attach whether
     * or not the "always open Carlink" association exists or matches.
     *
     * Without it, the only attach signal was the manifest intent-filter on this activity,
     * which the system only delivers once the association is in place. That made the two
     * reported USB problems compound each other: the association is exactly what is not
     * working, so the app never learned the adapter had come back.
     *
     * Registered at runtime rather than in the manifest on purpose — a manifest receiver
     * would additionally cause the app to be started on attach, racing the launcher
     * activity and the system's own attach-launch.
     */
    private val usbAttachReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (UsbManager.ACTION_USB_DEVICE_ATTACHED != intent.action) return
                val device =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    } ?: return

                val identity = UsbDeviceIdentity.snapshot(device)
                if (!KnownDevices.isKnownDevice(device.vendorId, device.productId)) {
                    logDebug(
                        "[USB_ATTACH] Ignoring non-Carlinkit device " +
                            "VID=0x${device.vendorId.toString(16)} PID=0x${device.productId.toString(16)}",
                        tag = "MAIN",
                    )
                    // Still journaled: an Auto Box that enumerates under an unlisted VID/PID
                    // (bootloader or staged mode) is only visible here.
                    DiagnosticJournal.record(Channel.USB, "attach_broadcast_other", "device" to identity.describe(), "node" to device.deviceName)
                    return
                }

                logInfo(
                    "[USB_ATTACH] ${identity.describe()} path=${device.deviceName}",
                    tag = "MAIN",
                )
                UsbAuthorization.onAttachBroadcast(identity, device.deviceName)
                // Idempotent by contract: onUsbDeviceAttached() no-ops unless the manager is
                // DISCONNECTED, so a duplicate attach broadcast (or an attach that arrives
                // while the session is already live) cannot tear anything down.
                carlinkManager?.onUsbDeviceAttached("attach-broadcast")
            }
        }

    /**
     * BroadcastReceiver for USB device detachment events.
     *
     * Provides immediate detection when the Carlinkit adapter is physically
     * disconnected, enabling faster recovery than waiting for USB transfer errors
     * to surface. Filters to known Carlinkit VID/PID pairs before signaling
     * [CarlinkManager.onUsbDeviceDetached] — other USB device events are ignored.
     */
    private val usbDetachReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (UsbManager.ACTION_USB_DEVICE_DETACHED == intent.action) {
                    val device =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                        }

                    device?.let {
                        val known = KnownDevices.isKnownDevice(it.vendorId, it.productId)
                        DiagnosticJournal.record(
                            Channel.USB,
                            if (known) "detach_broadcast" else "detach_broadcast_other",
                            "vid" to "0x${it.vendorId.toString(16)}",
                            "pid" to "0x${it.productId.toString(16)}",
                            "node" to it.deviceName,
                        )
                        // Only handle if it's a known Carlinkit device
                        if (known) {
                            logWarn(
                                "[USB_DETACH] Carlinkit device detached: VID=0x${it.vendorId.toString(16)} " +
                                    "PID=0x${it.productId.toString(16)} path=${it.deviceName}",
                                tag = "MAIN",
                            )
                            // Notify CarlinkManager of the detachment (null-safe)
                            carlinkManager?.onUsbDeviceDetached(it.deviceName)
                        }
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticJournal.markActive("MainActivity.onCreate")
        DiagnosticJournal.record(
            Channel.LIFECYCLE,
            "activity_create",
            "action" to intent?.action,
            "restored" to (savedInstanceState != null),
            "taskRoot" to isTaskRoot,
        )

        // Enable edge-to-edge display
        enableEdgeToEdge()

        // Keep screen on during projection
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Initialize logging
        initializeLogging()

        // Apply cluster service component state before Templates Host discovers it
        AdapterConfigPreference.getInstance(this).applyClusterComponentState(this)

        // Load display mode preference and apply BEFORE calculating display dimensions
        // This ensures correct viewport sizing - fullscreen immersive uses full screen (1920x1080),
        // other modes use usable area excluding visible system bars
        loadAndApplyDisplayMode()

        // Defer CarlinkManager creation to the next main-looper tick so the decorView is
        // attached before initializeCarlinkManager() reads insets. WindowMetricsCompat
        // .stableWindowInsets requires an attached decorView; otherwise it returns CONSUMED
        // (all-zero) insets and the resolution mis-computes.
        // NOTE: currentWindowMetrics.bounds is the FULL display (2400x960) regardless of
        // decorFitsSystemWindows — verified via dumpsys (mBounds/mAppBounds = 2400x960 in
        // SYSTEM_UI_VISIBLE). The 788 usable height comes from subtracting the system-bar
        // insets exactly ONCE in initializeCarlinkManager()'s when-branch, not from a clipped
        // bounds. (Prior comment claimed bounds reflected a post-clip 2400x788 rect — false;
        // that would double-count with the inset subtraction and yield 616.)
        // Compose renders `if (manager != null)` while we wait, so the UI boots with
        // the loading overlay and swaps in as soon as the manager is ready.
        window.decorView.post {
            lifecycleScope.launch {
                managerReleaseJob?.join()
                if (!isDestroyed && !isFinishing) initializeCarlinkManager()
            }
        }

        observeDrivingRestrictions()

        // Register USB attach/detach receivers for immediate connect/disconnect detection
        registerUsbDetachReceiver()


        // Record whether the system started us by delivering the USB attach intent. That is
        // the ground truth for "does a default-handler association exist for the Auto Box" —
        // the platform only routes ACTION_USB_DEVICE_ATTACHED to an activity after it has
        // resolved this package as the device's default handler. Read it in the [USB_AUTH]
        // line to tell a lost checkbox tick from a head unit that never persisted it.
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val attached = attachIntentDevice(intent)
            UsbAuthorization.onAttachIntentDelivered("onCreate", attached?.let(UsbDeviceIdentity::snapshot), attached?.deviceName)
            logInfo("[USB_AUTH] Launched by USB attach intent — default-handler association is live", tag = "MAIN")
        } else {
            logInfo(
                "[USB_AUTH] Launched via ${intent?.action ?: "no action"} (not the USB attach intent)",
                tag = "MAIN",
            )
        }

        clusterBinding.start { carlinkManager?.state }

        // Set up Compose UI
        // CarlinkManager is observed via mutableStateOf — replacement during display mode
        // reinit triggers full recomposition without Activity restart.
        setContent {
            val manager = carlinkManagerState.value
            val displayMode = displayModeState.value
            CarlinkTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    if (manager != null) {
                        CarlinkApp(
                            carlinkManager = manager,
                            fileLogManager = fileLogManager,
                            displayMode = displayMode,
                            onResetCluster = clusterBinding::reset,
                            onReinitForDisplayMode = ::reinitializeForDisplayMode,
                            // Reset Connection now rebuilds the full manager via the same
                            // path display-mode changes use. Turns a probabilistic repair
                            // into a deterministic one: new SurfaceView, fresh HWC plane,
                            // fresh WindowMetrics, renegotiated Open() — every time.
                            onResetConnection = { reinitializeForDisplayMode(currentDisplayMode) },
                        )
                    } else if (reinitializing.value) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Resetting connection…")
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Restore display mode when returning to app
        // System may have shown bars while app was in background
        applyDisplayMode(currentDisplayMode)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) carlinkManager?.onUsbWindowFocused()
    }

    override fun onStart() {
        super.onStart()
        // Resume video decoding when app returns to foreground
        // On AAOS, Surface may remain valid while app is in background, but
        // BufferQueue can stall. Resume codec and request keyframe for immediate video.
        logInfo("[LIFECYCLE] onStart - resuming video", tag = "MAIN")
        DiagnosticJournal.record(Channel.LIFECYCLE, "activity_start")
        carlinkManager?.resumeVideo()
    }

    override fun onStop() {
        super.onStop()
        // Pause video decoding when app goes to background
        // On AAOS, when another app covers this app (Maps, Phone, etc.), the Surface
        // may remain valid but SurfaceFlinger stops consuming frames. This causes
        // BufferQueue to fill up, stalling the decoder. Flushing prevents this.
        // USB connection and audio continue unaffected.
        logInfo("[LIFECYCLE] onStop - pausing video", tag = "MAIN")
        DiagnosticJournal.record(Channel.LIFECYCLE, "activity_stop")
        carlinkManager?.pauseVideo()
    }

    /**
     * Forwards steering-wheel / hard-key presses to the projected phone (issues #4, #5, #6).
     *
     * Implemented on [dispatchKeyEvent] rather than `onKeyDown`/`onKeyUp` because the latter
     * pair only runs for keys nothing else in the window consumed. Call and media keys are
     * routinely claimed earlier in dispatch, so hooking here is what gives the projection
     * session first refusal while the app is foreground.
     *
     * Read [com.carlink.input.SteeringWheelKeyMapper]'s KDoc before debugging a
     * "button still does nothing" report: several of these key codes are never dispatched to
     * a normal-privilege app on AAOS, and no amount of mapping changes that. The
     * unmapped-key debug log below is the diagnostic — it records every code that does reach
     * this window, which is how to tell a wrong mapping from a key that never arrives.
     *
     * This method only *identifies* the key. Whether to act on it, what to send, and whether
     * to consume it are all decided by [com.carlink.input.VehicleKeyRouter] inside
     * [CarlinkManager.routeVehicleKey] — the previous version unconditionally returned true
     * for every mapped key, which is what made the end-call button swallow the vehicle's
     * mute even when there was no call to hang up.
     */
    // Preserve ComponentActivity's normal dispatch for keys the projection does not consume.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val manager = carlinkManager
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val isUp = event.action == KeyEvent.ACTION_UP

        // ACTION_MULTIPLE is deprecated and never generated for these keys (held keys arrive
        // as ACTION_DOWN with a rising repeatCount, which the router handles).
        val action = if (isDown || isUp) SteeringWheelKeyMapper.map(event.keyCode, isDown) else null
        journalKeyEvent(event, action, managerReady = manager != null)

        if (manager == null || (!isDown && !isUp)) {
            return super.dispatchKeyEvent(event)
        }

        if (action == null) {
            logDebug(
                "[KEY] Unmapped key code=${event.keyCode} (${KeyEvent.keyCodeToString(event.keyCode)}) " +
                    "action=${if (isDown) "DOWN" else "UP"} repeat=${event.repeatCount} " +
                    "source=0x${event.source.toString(16)} device=${event.deviceId} " +
                    "longPress=${event.isLongPress} downDuration=${event.eventTime - event.downTime}ms",
                tag = "MAIN",
            )
            return super.dispatchKeyEvent(event)
        }

        val consumed = manager.routeVehicleKey(event.keyCode, action, event.repeatCount)
        return if (consumed) true else super.dispatchKeyEvent(event)
    }

    /**
     * Every key that reaches this window, mapped or not. A steering-wheel button with no
     * record here was consumed before app dispatch (CarInputService, or a vendor handler).
     * Auto-repeats are reduced to the first one, which marks the key as held.
     */
    private fun journalKeyEvent(
        event: KeyEvent,
        action: SteeringWheelKeyMapper.Action?,
        managerReady: Boolean,
    ) {
        if (event.repeatCount > 1) return
        val name = KeyEvent.keyCodeToString(event.keyCode)
        val phase =
            when {
                event.action == KeyEvent.ACTION_UP -> "UP"
                event.repeatCount == 1 -> "HELD"
                event.action == KeyEvent.ACTION_DOWN -> "DOWN"
                else -> "action=${event.action}"
            }
        DiagnosticJournal.record(
            Channel.INPUT,
            "key_event",
            "key" to name,
            "code" to event.keyCode,
            "phase" to phase,
            "scan" to event.scanCode,
            "source" to "0x${event.source.toString(16)}",
            "device" to event.deviceId,
            "flags" to "0x${event.flags.toString(16)}",
            "heldMs" to (event.eventTime - event.downTime),
            "mapped" to (action != null),
            "managerReady" to managerReady,
        )
        LiveDiagnostics.lastKeyEvent = "$name $phase (mapped=${action != null})"
    }

    /**
     * Forwards host day/night changes to the projected phone (issue #3).
     *
     * `uiMode` is listed in this activity's `android:configChanges`, so AAOS delivers the
     * vehicle's day/night transition here instead of recreating the activity. Compose picks
     * the change up on its own through `isSystemInDarkTheme()`.
     *
     * This is the secondary path: it only fires while the activity is visible.
     * [CarlinkManager] also listens at application level, and deduplicates the two.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        carlinkManager?.onHostConfigurationChanged(newConfig, source = "activity")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Only re-launch cluster binding for actual USB re-attach events.
        // The "bring back" REORDER_TO_FRONT intent from cluster binding
        // also arrives here (singleTop) — must NOT re-trigger the launch cycle.
        DiagnosticJournal.record(Channel.LIFECYCLE, "activity_new_intent", "action" to intent.action)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val attached = attachIntentDevice(intent)
            UsbAuthorization.onAttachIntentDelivered("onNewIntent", attached?.let(UsbDeviceIdentity::snapshot), attached?.deviceName)
            logInfo(
                "[USB_AUTH] onNewIntent USB_DEVICE_ATTACHED — the system DID route this attach to us, " +
                    "so a default-app association exists for this device",
                tag = "MAIN",
            )

            // Only launch cluster binding if cluster navigation is enabled
            if (AdapterConfigPreference.getInstance(this).getClusterNavigationSync()) {
                logInfo("[LIFECYCLE] onNewIntent: USB_DEVICE_ATTACHED — re-launching cluster binding", tag = "MAIN")
                clusterBinding.ensureBound()
            }

            // Connect through the same entry point the attach broadcast uses, instead of
            // calling start() directly on an ad-hoc GlobalScope-equivalent. That gives one
            // idempotency guard and one escalation-reset rule for both routes, and stops the
            // coroutine from outliving the Activity that launched it — which previously let
            // a second connect (and a second permission dialog) run after onDestroy.
            carlinkManager?.onUsbDeviceAttached("attach-intent")
        }
    }

    private fun attachIntentDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    override fun onDestroy() {
        retireCarlinkManager()
        super.onDestroy()
        DiagnosticJournal.record(
            Channel.LIFECYCLE,
            "activity_destroy",
            "finishing" to isFinishing,
            "configChange" to isChangingConfigurations,
        )
        if (isFinishing && !isChangingConfigurations) DiagnosticJournal.markCleanShutdown("activity finished")

        unregisterUsbDetachReceiver()
        clusterBinding.close()
        driveStateMonitor?.stop()
        driveStateMonitor = null

        mediaSessionManager = null
        fileLogManager?.release()

        logInfo("MainActivity destroyed", tag = "MAIN")
    }

    private fun initializeLogging() {
        // Initialize file logging
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val appVersion = "${packageInfo.versionName}+${packageInfo.longVersionCode}"

        fileLogManager =
            FileLogManager(
                context = this,
                sessionPrefix = "carlink",
                appVersion = appVersion,
            )

        // Configure debug-only logging based on build type
        // In release builds, verbose pipeline logging is disabled for performance
        // Users can re-enable via Pipeline Debug preset in settings
        val isDebugBuild = BuildConfig.DEBUG
        Logger.setDebugLoggingEnabled(isDebugBuild)

        // Apply default log preset based on build type
        // Release: SILENT (errors only) - user can override via settings
        // Debug: NORMAL (standard logging)
        if (!isDebugBuild) {
            LogPreset.SILENT.apply()
        }

        // Auto-restore user's log preset and file logging from previous session.
        // Must restore preset BEFORE enabling file logging — otherwise SILENT
        // filters everything and the log file stays header-only.
        CoroutineScope(Dispatchers.IO).launch {
            val prefs = LoggingPreferences.getInstance(this@MainActivity)
            val preset = prefs.logLevelFlow.first()
            preset.apply()
            val enabled = prefs.loggingEnabledFlow.first()
            if (enabled) {
                fileLogManager?.enable()
            }
        }

        logInfo("Carlink Native starting - version $appVersion", tag = "MAIN")
        logInfo("[LOGGING] Debug logging: ${if (isDebugBuild) "ENABLED" else "DISABLED (release build)"}", tag = "MAIN")
    }

    private fun initializeCarlinkManager() {
        // Get window metrics to determine USABLE area (excluding system UI).
        // WindowMetricsCompat falls back to Display.getRealMetrics + WindowInsetsCompat
        // on API 29 (AAOS 10); the API 30+ path is unchanged.
        val bounds = WindowMetricsCompat.displayBounds(windowManager)
        val windowInsets = WindowMetricsCompat.stableWindowInsets(windowManager, window.decorView)

        // Separate inset sources for per-mode SafeArea computation
        val systemBarInsets =
            windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
        val cutoutInsets =
            windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())

        // Compute video resolution and SafeArea insets per display mode
        val videoWidth: Int
        val videoHeight: Int
        val safeInsetTop: Int
        val safeInsetBottom: Int
        val safeInsetLeft: Int
        val safeInsetRight: Int

        when (currentDisplayMode) {
            DisplayMode.SYSTEM_UI_VISIBLE -> {
                // Match Compose's consumed insets. A cutout covered by a bar counts once.
                val protectedInsets = windowInsets.getInsetsIgnoringVisibility(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                )
                videoWidth = bounds.width() - protectedInsets.left - protectedInsets.right
                videoHeight = bounds.height() - protectedInsets.top - protectedInsets.bottom
                safeInsetTop = 0
                safeInsetBottom = 0
                safeInsetLeft = 0
                safeInsetRight = 0
            }

            DisplayMode.STATUS_BAR_HIDDEN -> {
                // Nav bar visible (subtract from video), status bar hidden (cutout exposed top/sides)
                videoWidth = bounds.width() - systemBarInsets.left - systemBarInsets.right
                videoHeight = bounds.height() - systemBarInsets.bottom
                safeInsetTop = cutoutInsets.top
                safeInsetBottom = 0 // nav bar covers bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }

            DisplayMode.NAV_BAR_HIDDEN -> {
                // Status bar visible (subtract from video), nav bar hidden (cutout exposed bottom/sides)
                videoWidth = bounds.width()
                videoHeight = bounds.height() - systemBarInsets.top
                safeInsetTop = 0 // status bar covers top
                safeInsetBottom = cutoutInsets.bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }

            DisplayMode.FULLSCREEN_IMMERSIVE -> {
                // Full screen, all cutout areas exposed
                videoWidth = bounds.width()
                videoHeight = bounds.height()
                safeInsetTop = cutoutInsets.top
                safeInsetBottom = cutoutInsets.bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }
        }

        // Get DPI from display metrics
        val displayMetrics = resources.displayMetrics
        val dpi = displayMetrics.densityDpi

        // Round to even numbers for H.264 compatibility
        val evenWidth = videoWidth and 1.inv()
        val evenHeight = videoHeight and 1.inv()

        // Load icons from assets for adapter initialization
        val (icon120, icon180, icon256) = IconAssets.loadIcons(this)
        val iconsLoaded = icon120 != null && icon180 != null && icon256 != null

        // Load bundled aa_gps_fix.sh — pushed to adapter /tmp on every init (full + minimal).
        // Inline single-asset load; no dedicated util warranted for one file.
        val gpsFixScriptBytes =
            try {
                this.assets.open("aa_gps_fix.sh").use { it.readBytes() }
            } catch (e: java.io.IOException) {
                logWarn("[GPS_FIX] Failed to load aa_gps_fix.sh asset: ${e.message}")
                null
            }

        // Load bundled patched ARMiPhoneIAP2 — pushed to adapter /tmp/bin on every init to
        // preempt phone_link_deamon's first-spawn factory copy. 233 KiB, single SendFile.
        val patchedIap2BinaryBytes =
            try {
                this.assets.open("ARMiPhoneIAP2.patched").use { it.readBytes() }
            } catch (e: java.io.IOException) {
                logWarn("[IAP2_PATCH] Failed to load ARMiPhoneIAP2.patched asset: ${e.message}")
                null
            }

        // Load user-configured adapter settings from sync cache (instant, no I/O blocking)
        // These are optional - only configured settings are sent to the adapter
        val userConfig = AdapterConfigPreference.getInstance(this).getUserConfigSync()

        // Apply video resolution preference (must be before ViewArea/SafeArea construction)
        // AUTO = use detected usable dimensions, otherwise use user-selected resolution
        val userSelectedResolution = !userConfig.videoResolution.isAuto
        val (configWidth, configHeight) =
            if (userConfig.videoResolution.isAuto) {
                Pair(evenWidth, evenHeight)
            } else {
                // User selected a specific resolution - use it for adapter config
                // Note: Surface size remains the actual display size for touch normalization
                Pair(userConfig.videoResolution.width, userConfig.videoResolution.height)
            }

        // Build binary ViewArea/SafeArea data using the configured resolution.
        // ViewArea/SafeArea must match OPEN message dimensions (safeArea ⊆ viewArea ⊆ display).
        val viewAreaData = buildViewAreaData(configWidth, configHeight)
        val safeAreaData =
            if (userSelectedResolution) {
                // Scale cutout insets from display coordinates to custom resolution coordinates.
                // Linear scaling assumes cutouts are rectangular window-edge margins (true on
                // AAOS displays we've seen). Non-uniform X/Y scaling is OK here because cutout
                // insets are axis-aligned.
                val scaleX = configWidth.toFloat() / evenWidth.toFloat()
                val scaleY = configHeight.toFloat() / evenHeight.toFloat()
                buildSafeAreaData(
                    configWidth,
                    configHeight,
                    (safeInsetTop * scaleY).toInt(),
                    (safeInsetBottom * scaleY).toInt(),
                    (safeInsetLeft * scaleX).toInt(),
                    (safeInsetRight * scaleX).toInt(),
                )
            } else {
                buildSafeAreaData(configWidth, configHeight, safeInsetTop, safeInsetBottom, safeInsetLeft, safeInsetRight)
            }

        // Map user config enums to AdapterConfig values
        val micType =
            when (userConfig.micSource) {
                com.carlink.ui.settings.MicSourceConfig.APP -> "os"
                com.carlink.ui.settings.MicSourceConfig.PHONE -> "box"
            }
        val wifiType =
            when (userConfig.wifiBand) {
                com.carlink.ui.settings.WiFiBandConfig.BAND_5GHZ -> "5ghz"
                com.carlink.ui.settings.WiFiBandConfig.BAND_24GHZ -> "24ghz"
            }

        val config =
            AdapterConfig(
                width = configWidth,
                height = configHeight,
                fps = userConfig.fps.fps,
                dpi = dpi,
                // Mark if user explicitly selected a resolution (non-AUTO)
                userSelectedResolution = userSelectedResolution,
                icon120Data = icon120,
                icon180Data = icon180,
                icon256Data = icon256,
                gpsFixScriptData = gpsFixScriptBytes,
                patchedIap2BinaryData = patchedIap2BinaryBytes,
                // User-configured audio transfer mode (false=adapter, true=bluetooth)
                audioTransferMode = userConfig.audioTransferMode,
                // Hardcoded to 48kHz - professional quality audio for GM AAOS
                sampleRate = 48000,
                // User-configured mic, wifi, call quality, and media delay
                micType = micType,
                wifiType = wifiType,
                callQuality = userConfig.callQuality.value,
                mediaDelay = userConfig.mediaDelay.delayMs,
                viewAreaData = viewAreaData,
                safeAreaData = safeAreaData,
                gpsForwarding = userConfig.gpsForwarding,
            )

        logInfo(
            "[WINDOW] Bounds: ${bounds.width()}x${bounds.height()}, " +
                "Video: ${evenWidth}x$evenHeight, " +
                "Cutout: T:${cutoutInsets.top} B:${cutoutInsets.bottom} " +
                "L:${cutoutInsets.left} R:${cutoutInsets.right}, " +
                "DisplayMode: ${currentDisplayMode.name}",
            tag = "MAIN",
        )
        logInfo("Display config: ${config.width}x${config.height}@${config.fps}fps, ${config.dpi}dpi", tag = "MAIN")
        logInfo(
            "Icons loaded: $iconsLoaded " +
                "(120: ${icon120?.size ?: 0}B, 180: ${icon180?.size ?: 0}B, " +
                "256: ${icon256?.size ?: 0}B)",
            tag = "MAIN",
        )
        logInfo(
            "[ADAPTER_CONFIG] User config: " +
                "audioTransferMode=${if (userConfig.audioTransferMode) "bluetooth" else "adapter"}, " +
                "sampleRate=48000Hz (hardcoded), mic=$micType, wifi=$wifiType, " +
                "callQuality=${userConfig.callQuality.name}, " +
                "mediaDelay=${userConfig.mediaDelay.name}(${userConfig.mediaDelay.delayMs}ms), " +
                "resolution=${userConfig.videoResolution.toStorageString()} (adapter: ${configWidth}x$configHeight)",
            tag = "MAIN",
        )

        applyAudioTransferModeToMediaSession(config.audioTransferMode)

        carlinkManager = CarlinkManager(this, config, mediaSessionManager).also {
            it.onDrivingRestrictionsChanged(drivingRestricted)
        }
        carlinkManagerState.value = carlinkManager
        displayModeState.value = currentDisplayMode
    }

    /**
     * Map the new config's `audioTransferMode` onto the app-scope [MediaSessionManager]
     * singleton (owned by [CarlinkMediaBrowserService]).
     *
     * - ADAPTER mode: take a reference to the singleton so [CarlinkManager] can publish
     *   metadata. The MBS already initialized it at boot; we never call `initialize()`
     *   from the Activity anymore.
     * - BLUETOOTH mode: drop our local reference and flip the session to placeholder
     *   via [MediaSessionManager.setInactive]. Crucially we do NOT call `release()` —
     *   destroying the session token here would re-trigger the boot-race-equivalent
     *   stale-card bug if the user toggles back to ADAPTER.
     *
     * Defensive bootstrap: if the singleton somehow isn't present yet (MBS not started
     * for any reason), we call [MediaSessionManager.getOrCreate] + `initialize()` to
     * cover the gap. In normal flow this branch is never taken.
     *
     * @param audioTransferMode `false` = ADAPTER (audio routed via USB, media session
     *   actively published), `true` = BLUETOOTH (audio via phone BT, session stays
     *   registered but inactive).
     */
    private fun applyAudioTransferModeToMediaSession(audioTransferMode: Boolean) {
        if (!audioTransferMode) {
            if (mediaSessionManager == null) {
                mediaSessionManager = MediaSessionManager.instance()
                    ?: try {
                        // Defensive — should not be reached in normal flow because MBS.onCreate
                        // already bootstrapped the singleton. Pass applicationContext for the
                        // same StaticFieldLeak-free lifetime guarantees as the MBS path.
                        MediaSessionManager.getOrCreate(applicationContext, mediaSessionLogCallback).apply {
                            initialize()
                        }.also {
                            logWarn(
                                "[MEDIA_SESSION] singleton missing — bootstrapped from Activity (unexpected)",
                                tag = "MAIN",
                            )
                        }
                    } catch (e: Exception) {
                        logWarn(
                            "[MEDIA_SESSION] bootstrap failed — running without AAOS media integration: ${e.message}",
                            tag = "MAIN",
                        )
                        null
                    }
                if (mediaSessionManager != null) {
                    logInfo("[MEDIA_SESSION] Singleton acquired (ADAPTER mode)", tag = "MAIN")
                }
            }
        } else {
            mediaSessionManager?.let {
                logInfo("[MEDIA_SESSION] Audio mode switched to BLUETOOTH — flipping session inactive", tag = "MAIN")
                it.setInactive()
            }
            mediaSessionManager = null
        }
    }

    /**
     * Reinitialize the adapter session for a new display mode WITHOUT killing the app.
     *
     * Replaces the old Process.killProcess() approach. Performs a Tier-2 session restart:
     * 1. Save new display mode preference
     * 2. Stop adapter session (graceful teardown)
     * 3. Release old CarlinkManager
     * 4. Apply new system bar visibility
     * 5. Recalculate resolution from fresh WindowMetrics
     * 6. Create new CarlinkManager with new AdapterConfig
     * 7. Compose recomposes via carlinkManagerState → new surface → initialize() → start()
     *
     * The adapter sees a clean disconnect + reconnect with correct new resolution.
     * End state is identical to kill+relaunch.
     */
    fun reinitializeForDisplayMode(newMode: DisplayMode) {
        if (reinitJob?.isActive == true || isFinishing || isDestroyed) return
        reinitializing.value = true

        val displayModeChanged = newMode != currentDisplayMode
        logInfo(
            "[DISPLAY_REINIT] Begin — switching from ${currentDisplayMode.name} to ${newMode.name}" +
                " (displayModeChanged=$displayModeChanged)",
            tag = "MAIN",
        )

        // When display mode changes, reset video resolution to Auto.
        // The old custom resolution was calculated for the old display bounds —
        // keeping it would cause stretch/shrink with the new bounds.
        // Write sync cache directly (not DataStore) to guarantee getUserConfigSync()
        // reads the updated value when initializeCarlinkManager() runs after 200ms.
        if (displayModeChanged) {
            val adapterConfigPref = AdapterConfigPreference.getInstance(this)
            val currentRes = adapterConfigPref.getUserConfigSync().videoResolution
            if (!currentRes.isAuto) {
                logInfo(
                    "[DISPLAY_REINIT] Resetting video resolution from ${currentRes.toStorageString()} to AUTO" +
                        " (display mode changed, old resolution invalid for new bounds)",
                    tag = "MAIN",
                )
                // Sync cache write is immediate — guarantees initializeCarlinkManager reads AUTO
                adapterConfigPref.setVideoResolutionSync(
                    com.carlink.ui.settings.VideoResolutionConfig.AUTO,
                )
            }
        }

        retireCarlinkManager()
        currentDisplayMode = newMode
        applyDisplayMode(newMode)

        reinitJob = lifecycleScope.launch {
            try {
                managerReleaseJob?.join()
                // Give the system bar animation and WindowMetrics time to settle.
                if (displayModeChanged) delay(200)
                if (!isDestroyed && !isFinishing) {
                    initializeCarlinkManager()
                    logInfo("[DISPLAY_REINIT] Complete — CarlinkManager recreated", tag = "MAIN")
                }
            } finally {
                reinitializing.value = false
            }
        }
    }

    private fun retireCarlinkManager() {
        val manager = carlinkManager ?: return
        managerReleaseJob = manager.release()
        carlinkManager = null
        carlinkManagerState.value = null
    }

    /** Build HU_VIEWAREA_INFO (24 bytes): [screen_w, screen_h, view_w, view_h, originX, originY] */
    private fun buildViewAreaData(
        width: Int,
        height: Int,
    ): ByteArray =
        ByteBuffer
            .allocate(24)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(width)
            .putInt(height) // screen dims
            .putInt(width)
            .putInt(height) // viewarea dims (same)
            .putInt(0)
            .putInt(0) // origin
            .array()

    /** Build HU_SAFEAREA_INFO (20 bytes): [safe_w, safe_h, originX, originY, drawOutside] */
    private fun buildSafeAreaData(
        videoW: Int,
        videoH: Int,
        insetTop: Int,
        insetBottom: Int,
        insetLeft: Int,
        insetRight: Int,
    ): ByteArray {
        val safeW = videoW - insetLeft - insetRight
        val safeH = videoH - insetTop - insetBottom
        val hasInsets = (insetTop or insetBottom or insetLeft or insetRight) != 0
        return ByteBuffer
            .allocate(20)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(safeW)
            .putInt(safeH)
            .putInt(insetLeft)
            .putInt(insetTop)
            .putInt(if (hasInsets) 1 else 0) // wallpaper outside safe area only when cutouts exist
            .array()
    }

    private fun observeDrivingRestrictions() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) {
            drivingRestricted = false
            return
        }
        try {
            driveStateMonitor = OcbmDriveStateMonitor(this) { restricted ->
                drivingRestricted = restricted
                carlinkManager?.onDrivingRestrictionsChanged(restricted)
                if (!restricted && !isDestroyed && !isFinishing) {
                    if (hasWindowFocus()) carlinkManager?.onUsbWindowFocused()
                    clusterBinding.onVehicleParked()
                }
            }.also { it.start() }
        } catch (_: LinkageError) {
            DiagnosticJournal.warn(Channel.LIFECYCLE, "vehicle_restrictions_unavailable")
        }
    }

    /**
     * Loads display mode preference and applies it.
     * Uses synchronous SharedPreferences cache to avoid ANR.
     *
     * No try/catch: a SharedPreferences read exception here would propagate through
     * onCreate and crash the Activity. Low probability (the file is tiny and local),
     * but a failure path exists. The read's default is `DisplayMode.SYSTEM_UI_VISIBLE`
     * (see DisplayModePreference.getDisplayModeSync), matching the field initializer.
     */
    private fun loadAndApplyDisplayMode() {
        // Read preference from sync cache (instant, no I/O blocking)
        // This ensures the viewport is correctly sized before the first build
        currentDisplayMode = DisplayModePreference.getInstance(this).getDisplayModeSync()
        displayModeState.value = currentDisplayMode

        applyDisplayMode(currentDisplayMode)
        logInfo("[DISPLAY_MODE] Applied mode: ${currentDisplayMode.name}", tag = "MAIN")
    }

    /**
     * Applies the specified display mode by showing/hiding system bars.
     *
     * @param mode The display mode to apply
     */
    private fun applyDisplayMode(mode: DisplayMode) {
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        val lp = window.attributes
        // LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS is API 30; SHORT_EDGES (API 28) is the
        // pre-30 equivalent. gminfo3.7 has no display cutout, so the two are identical
        // on the target hardware.
        val edgeToEdgeCutoutMode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

        when (mode) {
            DisplayMode.SYSTEM_UI_VISIBLE -> {
                // Edge-to-edge (window stays full-display); Compose windowInsetsPadding in
                // MainScreen subtracts the system bars exactly once. Using decorFits=true here
                // double-counts the bars on warm re-dispatch (788 -> 616). [FIX UNDER TEST]
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                window.attributes = lp
                windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
            }

            DisplayMode.STATUS_BAR_HIDDEN -> {
                // Edge-to-edge: video extends into hidden-bar + cutout regions.
                // SafeArea metadata tells the phone to keep clickable UI out of those zones.
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.hide(WindowInsetsCompat.Type.statusBars())
                windowInsetsController.show(WindowInsetsCompat.Type.navigationBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            DisplayMode.NAV_BAR_HIDDEN -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.show(WindowInsetsCompat.Type.statusBars())
                windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            DisplayMode.FULLSCREEN_IMMERSIVE -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    /**
     * Registers the USB detachment BroadcastReceiver.
     *
     * This enables immediate detection of physical adapter removal,
     * providing faster recovery than waiting for USB transfer errors.
     */
    private fun registerUsbDetachReceiver() {
        val detachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        val attachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // NOT_EXPORTED is correct despite these being system broadcasts: the exported
            // flag governs which *senders* may reach the receiver, and these are sent by
            // the system, which is exempt.
            registerReceiver(usbDetachReceiver, detachFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(usbAttachReceiver, attachFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbDetachReceiver, detachFilter)
            registerReceiver(usbAttachReceiver, attachFilter)
        }
        logInfo("[USB] Registered USB attach + detach receivers", tag = "MAIN")
    }

    /**
     * Unregisters the USB attach + detach BroadcastReceivers.
     *
     * Unregistered independently so a failure on the first does not leak the second.
     */
    private fun unregisterUsbDetachReceiver() {
        listOf("detach" to usbDetachReceiver, "attach" to usbAttachReceiver).forEach { (name, receiver) ->
            try {
                unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                // Receiver was not registered or already unregistered
                logWarn("[USB] $name receiver already unregistered: ${e.message}", tag = "MAIN")
            }
        }
        logInfo("[USB] Unregistered USB attach + detach receivers", tag = "MAIN")
    }
}

/**
 * Main Composable App with Overlay Navigation
 *
 * ARCHITECTURE: Uses overlay/stack pattern instead of screen replacement.
 * MainScreen stays composed when SettingsScreen is pushed on top.
 *
 * WHY: The VideoSurface in MainScreen uses a SurfaceView.
 * When MainScreen is replaced (disposed), the Surface is destroyed,
 * causing "BufferQueue has been abandoned" errors if the MediaCodec is still
 * running. By keeping MainScreen always in composition and overlaying
 * SettingsScreen on top, the video continues playing uninterrupted.
 *
 * BEHAVIOR:
 * - MainScreen is ALWAYS rendered (video keeps playing)
 * - SettingsScreen slides in ON TOP when showSettings is true
 * - Back button closes SettingsScreen overlay
 * - Video is never stopped during navigation
 */
@Composable
fun CarlinkApp(
    carlinkManager: CarlinkManager,
    fileLogManager: FileLogManager?,
    displayMode: DisplayMode,
    onResetCluster: () -> Unit,
    onReinitForDisplayMode: (DisplayMode) -> Unit = {},
    onResetConnection: () -> Unit,
) {
    // Survives normal recomposition via remember{}, but discarded on manager rebuild
    // because CarlinkApp itself is gated by `if (manager != null)` at the Activity
    // setContent — tier-2 reinit disposes the whole composable, so every reinit
    // lands back in MainScreen regardless of prior overlay state. Intentional UX.
    var showSettings by remember { mutableStateOf(false) }
    val settingsVisibility = remember { MutableTransitionState(false) }
    settingsVisibility.targetState = showSettings
    var recoverAfterSettings by remember { mutableStateOf(false) }
    val settingsClosed = settingsVisibility.isIdle && !settingsVisibility.currentState
    LaunchedEffect(showSettings, settingsClosed) {
        if (showSettings) {
            recoverAfterSettings = true
        } else if (settingsClosed && recoverAfterSettings) {
            // SurfaceFlinger can resume consuming decoder output once the overlay has left.
            recoverAfterSettings = false
            carlinkManager.recoverVideoFromOverlay()
        }
    }

    // Handle back button to close settings overlay
    BackHandler(enabled = showSettings) {
        logInfo("[UI_NAV] Back pressed: Closing SettingsScreen overlay", tag = "UI")
        showSettings = false
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // MainScreen is ALWAYS in composition - VideoSurface never gets disposed
        // This keeps the Surface alive and video playing uninterrupted
        MainScreen(
            carlinkManager = carlinkManager,
            displayMode = displayMode,
            onNavigateToSettings = { showSettings = true },
            onResetConnection = onResetConnection,
        )

        // SettingsScreen slides in ON TOP of MainScreen
        // MainScreen remains visible underneath (just covered)
        AnimatedVisibility(
            visibleState = settingsVisibility,
            enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
            exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
        ) {
            SettingsScreen(
                carlinkManager = carlinkManager,
                fileLogManager = fileLogManager,
                onNavigateBack = {
                    logInfo("[UI_NAV] Closing SettingsScreen overlay", tag = "UI")
                    showSettings = false
                },
                onResetCluster = onResetCluster,
                onReinitForDisplayMode = onReinitForDisplayMode,
                onResetConnection = onResetConnection,
            )
        }
    }
}
