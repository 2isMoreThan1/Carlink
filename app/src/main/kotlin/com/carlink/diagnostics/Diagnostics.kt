package com.carlink.diagnostics

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.carlink.BuildConfig
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.usb.UsbPlatformInfo
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Brings up the three diagnostic layers in dependency order, once per process:
 * Crashlytics status and base keys, then the uncaught-exception capture (which must chain in
 * front of Crashlytics' handler), then the journal.
 */
object Diagnostics {
    private val initialized = AtomicBoolean(false)

    fun initialize(app: Application) {
        if (!initialized.compareAndSet(false, true)) return
        CrashReporter.initialize(app)
        FailureCapture.install()
        DiagnosticJournal.initialize(app) { previous -> onJournalOpened(app, previous) }

        DiagnosticJournal.record(
            Channel.LIFECYCLE,
            "process_start",
            "session" to DiagnosticSession.id,
            "process" to DiagnosticSession.processName,
            "pid" to DiagnosticSession.pid,
            "user" to DiagnosticSession.androidUserId,
            "app" to app.packageName,
            "version" to "${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})",
            "build" to "${BuildConfig.BUILD_TYPE}/${BuildConfig.FLAVOR}",
            "sdk" to Build.VERSION.SDK_INT,
            "os" to Build.DISPLAY,
            "sinceBootMs" to SystemClock.elapsedRealtime(),
            "awakeSinceBootMs" to SystemClock.uptimeMillis(),
        )

        val status = CrashReporter.status
        val firebaseFields =
            arrayOf<Pair<String, Any?>>(
                "state" to status.state.name,
                "detail" to status.detail,
                "project" to status.firebaseProjectId,
                "firebaseAppId" to status.firebaseAppId,
                "collectionEnabled" to status.crashlyticsCollectionEnabled,
                "manifestFlag" to status.manifestCollectionFlag,
                "googleAppIdResource" to status.googleAppIdResourcePresent,
                "buildIdResource" to status.crashlyticsBuildIdPresent,
                "crashedLastRun" to status.didCrashOnPreviousExecution,
            )
        if (status.state == CrashReporter.State.INITIALIZED && status.crashlyticsCollectionEnabled == true) {
            DiagnosticJournal.record(Channel.FIREBASE, "status", *firebaseFields)
        } else {
            DiagnosticJournal.error(Channel.FIREBASE, "status", null, *firebaseFields)
        }

        val handler = UsbPlatformInfo.fixedConnectionHandler(app)?.flattenToShortString() ?: "none"
        DiagnosticJournal.record(Channel.USB_AUTH, "platform_usb_routing", "fixedHandler" to handler)
        CrashReporter.setKey("usb_fixed_handler", handler)
        if (DiagnosticSession.isHeadlessSystemUser(app)) {
            DiagnosticJournal.warn(Channel.LIFECYCLE, "running_as_headless_system_user", "user" to DiagnosticSession.androidUserId)
            CrashReporter.setKey("headless_system_user", true)
        }

        registerShutdownReceiver(app)
    }

    /**
     * A full power-off delivers ACTION_SHUTDOWN; recording it lets the next process tell a
     * shutdown from a kill. Suspend-to-RAM delivers nothing (the process is frozen and resumes),
     * which the journal shows as one session spanning the ignition cycle.
     */
    private fun registerShutdownReceiver(app: Application) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    DiagnosticJournal.markCleanShutdown("system shutdown")
                    val pending = goAsync()
                    Thread({
                        try {
                            DiagnosticJournal.flushBlocking(SHUTDOWN_FLUSH_TIMEOUT_MS)
                        } finally {
                            pending.finish()
                        }
                    }, "carlink-diag-shutdown").start()
                }
            }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(Intent.ACTION_SHUTDOWN), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private const val SHUTDOWN_FLUSH_TIMEOUT_MS = 2_000L

    // Runs on the journal writer thread.
    private fun onJournalOpened(
        app: Application,
        previous: DiagnosticJournal.PreviousSession?,
    ) {
        CrashReporter.setKey("launch_count", DiagnosticJournal.launchCount)
        CrashReporter.setKey("boot_count", DiagnosticJournal.bootCount)
        DiagnosticJournal.openError?.let { DiagnosticJournal.error(Channel.DIAG, "journal_unavailable", null, "error" to it) }

        if (previous == null) {
            DiagnosticJournal.record(Channel.LIFECYCLE, "previous_session", "state" to "none on record")
        } else {
            val fields =
                arrayOf<Pair<String, Any?>>(
                    "session" to previous.sessionId,
                    "finalState" to previous.finalState,
                    "reason" to previous.reason,
                    "lastRecord" to previous.lastRecord,
                )
            if (previous.finalState == "RUNNING") {
                DiagnosticJournal.warn(Channel.LIFECYCLE, "previous_session_ended_uncleanly", *fields)
            } else {
                DiagnosticJournal.record(Channel.LIFECYCLE, "previous_session", *fields)
            }
            CrashReporter.setKey("prev_session_state", previous.finalState ?: "unknown")
        }

        ProcessExitHistory.recent(app, 3).forEachIndexed { i, exit ->
            DiagnosticJournal.record(
                Channel.LIFECYCLE,
                "platform_exit_record",
                "n" to i,
                "at" to exit.timestamp,
                "reason" to exit.reason,
                "status" to exit.status,
                "importance" to exit.importance,
                "description" to exit.description,
            )
            if (i == 0) CrashReporter.setKey("prev_exit_reason", exit.reason)
        }

        previous?.armedTestCrash?.let { proof ->
            DiagnosticJournal.warn(
                Channel.DIAG,
                "restarted_after_test_crash",
                "proof" to proof,
                "crashlyticsSawCrash" to CrashReporter.status.didCrashOnPreviousExecution,
            )
            CrashReporter.setKey("diag_prev_test_crash", proof)
        }
    }
}
