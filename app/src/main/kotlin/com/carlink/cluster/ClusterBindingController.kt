package com.carlink.cluster

import android.app.ActivityManager
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.carlink.CarlinkManager
import com.carlink.MainActivity
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import com.carlink.navigation.NavigationStateManager
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.usb.UsbAuthorization
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Owns the AAOS Templates Host task and coordinates its launch with USB permission prompts. */
internal class ClusterBindingController(
    private val activity: MainActivity,
    private val canLaunch: () -> Boolean,
) {
    private var clusterBindJob: Job? = null
    private var clusterResetJob: Job? = null
    private var launchDeferredWhileDriving = false

    private companion object {
        const val CONNECT_SETTLE_TIMEOUT_MS = 15_000L
        const val CONNECT_SETTLE_POLL_MS = 250L
        const val CLUSTER_BIND_ATTEMPTS = 3
        const val CLUSTER_BIND_TIMEOUT_MS = 5_000L
        const val CLUSTER_TEARDOWN_TIMEOUT_MS = 10_000L
        const val CLUSTER_ACTIVITY = "androidx.car.app.activity.CarAppActivity"
    }

    /**
     * Set when [ensureBound] was called while the USB permission dialog was up.
     *
     * Only ever read and written on the main thread — [usbDialogListener] hops there first,
     * because it is notified from whichever thread answered the permission request.
     */
    private var carAppLaunchPendingOnDialog = false

    /**
     * Resumes work that [ensureBound] deferred so it would not cover the system's
     * USB permission dialog. See that method for why the deferral exists.
     */
    private val usbDialogListener =
        object : UsbAuthorization.DialogListener {
            override fun onPermissionDialogVisibilityChanged(visible: Boolean) {
                if (visible) return
                activity.lifecycleScope.launch(Dispatchers.Main) {
                    if (!carAppLaunchPendingOnDialog || activity.isDestroyed || activity.isFinishing) return@launch
                    carAppLaunchPendingOnDialog = false
                    logInfo("[CLUSTER] USB permission dialog closed — resuming deferred launch", tag = "MAIN")
                    ensureBound()
                }
            }
        }

    fun start(currentState: () -> CarlinkManager.State?) {
        UsbAuthorization.addDialogListener(usbDialogListener)
        observeClusterRelay()
        if (!AdapterConfigPreference.getInstance(activity).getClusterNavigationSync()) return
        activity.lifecycleScope.launch {
            // Give the first USB attempt time to start. Binding still works without an adapter.
            withTimeoutOrNull(CONNECT_SETTLE_TIMEOUT_MS) {
                while (currentState().let { it == null || it == CarlinkManager.State.DISCONNECTED }) {
                    delay(CONNECT_SETTLE_POLL_MS)
                }
                while (currentState() == CarlinkManager.State.CONNECTING) delay(CONNECT_SETTLE_POLL_MS)
            }
            ensureBound()
        }
    }

    fun close() {
        UsbAuthorization.removeDialogListener(usbDialogListener)
    }

    private fun observeClusterRelay() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(ClusterBindingState.available, NavigationStateManager.state) { available, state ->
                    !available && state.hasGuidance && !state.isEndManeuver && !state.isAtDestination
                }.distinctUntilChanged().collect { needsRelay ->
                    if (needsRelay) ensureBound()
                }
            }
        }
    }

    fun onVehicleParked() {
        if (launchDeferredWhileDriving) ensureBound()
    }

    fun ensureBound() {
        if (clusterBindJob?.isActive == true || clusterResetJob?.isActive == true ||
            ClusterBindingState.available.value
        ) return
        if (!canLaunch()) {
            launchDeferredWhileDriving = true
            return
        }
        launchDeferredWhileDriving = false
        clusterBindJob = activity.lifecycleScope.launch { bindCluster() }
    }

    private suspend fun bindCluster() {
        repeat(CLUSTER_BIND_ATTEMPTS) { attempt ->
            if (!canLaunch()) {
                launchDeferredWhileDriving = true
                return
            }
            if (ClusterBindingState.available.value || activity.isDestroyed || activity.isFinishing ||
                !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                !AdapterConfigPreference.getInstance(activity).getClusterNavigationSync()
            ) {
                return
            }

            // CarAppActivity takes window focus and would cover the adapter's
            // permission prompt. Resume from usbDialogListener after it closes.
            if (UsbAuthorization.permissionDialogVisible) {
                carAppLaunchPendingOnDialog = true
                return
            }

            if (attempt > 0) finishClusterTask()
            startClusterActivity()
            val bound = withTimeoutOrNull(CLUSTER_BIND_TIMEOUT_MS) { ClusterBindingState.available.first { it } }
            if (bound == true) return

            DiagnosticJournal.warn(Channel.LIFECYCLE, "cluster_bind_timeout", "attempt" to (attempt + 1))
        }
    }

    private fun startClusterActivity() {
        try {
            val intent =
                Intent().apply {
                    setClassName(activity, CLUSTER_ACTIVITY)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION
                }
            activity.startActivity(intent)
            logInfo("[CLUSTER] Launched CarAppActivity for Templates Host binding", tag = "MAIN")

            activity.lifecycleScope.launch {
                delay(1_000L)
                if (!UsbAuthorization.permissionDialogVisible && !activity.isDestroyed && !activity.isFinishing) {
                    val bringBack =
                        Intent(activity, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION
                        }
                    try {
                        activity.startActivity(bringBack)
                    } catch (e: RuntimeException) {
                        logWarn("[CLUSTER] Could not return to projection: ${e.message}", tag = "MAIN")
                    }
                }
            }
        } catch (e: Exception) {
            logWarn("[CLUSTER] Failed to launch CarAppActivity: ${e.message}", tag = "MAIN")
        }
    }

    /** Reconnect the HUD while retaining the active route from the phone. */
    fun reset() {
        if (!canLaunch() || clusterResetJob?.isActive == true) return
        val previousBind = clusterBindJob
        previousBind?.cancel()
        clusterResetJob = activity.lifecycleScope.launch {
            previousBind?.join()
            DiagnosticJournal.record(Channel.LIFECYCLE, "cluster_reset_requested")
            finishClusterTask()
            val released = withTimeoutOrNull(CLUSTER_TEARDOWN_TIMEOUT_MS) {
                ClusterBindingState.available.first { !it }
                true
            }
            if (released == true) {
                bindCluster()
            } else {
                DiagnosticJournal.warn(Channel.LIFECYCLE, "cluster_teardown_timeout")
                ClusterMainSession.replayActiveRoute()
            }
        }
    }

    private fun finishClusterTask() {
        val activityManager = activity.getSystemService(ActivityManager::class.java)
        val task = activityManager.appTasks.firstOrNull {
            it.taskInfo.baseActivity?.className == CLUSTER_ACTIVITY
        }
        task?.finishAndRemoveTask()
    }
}
