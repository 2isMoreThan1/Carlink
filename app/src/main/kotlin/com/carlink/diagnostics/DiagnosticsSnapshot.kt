package com.carlink.diagnostics

import android.app.UiModeManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import com.carlink.BuildConfig
import com.carlink.input.VoiceAssistBridge
import com.carlink.navigation.NavigationStateManager
import com.carlink.protocol.KnownDevices
import com.carlink.usb.UsbAuthorization
import com.carlink.usb.UsbDeviceIdentity
import com.carlink.usb.UsbPlatformInfo
import com.carlink.voice.CarlinkVoiceInteractionService
import java.security.MessageDigest
import java.time.Instant
import java.time.Year

/**
 * Point-in-time answers to the questions the investigation could not answer without a
 * device: which build is really running, whether Firebase is configured in it, how the
 * platform routes USB, whether Carlink is the active assistant, and what happened last.
 *
 * Package-manager, USB and role queries are binder calls: [collect] must run off the main
 * thread.
 */
object DiagnosticsSnapshot {
    data class Section(
        val title: String,
        val rows: List<Pair<String, String>>,
    )

    private const val GMS_PACKAGE = "com.google.android.gms"

    fun collect(context: Context): List<Section> {
        val app = context.applicationContext
        return listOf(runtime(app), firebase(app), usb(app), voice(app), input(), dayNight(app), history(app))
    }

    fun render(sections: List<Section>): String =
        buildString {
            for (s in sections) {
                append("== ").append(s.title).append(" ==\n")
                for ((k, v) in s.rows) append(k).append(": ").append(Redactor.scrub(v)).append('\n')
                append('\n')
            }
        }

    private fun runtime(app: Context): Section {
        val rows = mutableListOf<Pair<String, String>>()
        rows += "Diagnostic session" to DiagnosticSession.id
        rows += "Package (runtime)" to app.packageName
        rows += "applicationId (BuildConfig)" to BuildConfig.APPLICATION_ID
        rows += "Version (BuildConfig)" to "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        rows += "Build type / flavor" to "${BuildConfig.BUILD_TYPE} / ${BuildConfig.FLAVOR} (debuggable=${BuildConfig.DEBUG})"
        try {
            val pi = packageInfo(app.packageManager, app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            rows += "Installed version" to "${pi.versionName} (${pi.longVersionCode})"
            rows += "Installed / updated" to "${Instant.ofEpochMilli(pi.firstInstallTime)} / ${Instant.ofEpochMilli(pi.lastUpdateTime)}"
            rows += "Signing certificate" to signingSummary(pi)
        } catch (e: PackageManager.NameNotFoundException) {
            rows += "Installed package" to "lookup failed: ${e.message}"
        }
        rows += "Process" to "${DiagnosticSession.processName} pid=${DiagnosticSession.pid}"
        val headless = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) UserManager.isHeadlessSystemUserMode().toString() else "n/a"
        val systemUserNote = if (DiagnosticSession.isHeadlessSystemUser(app)) " — running as the HEADLESS SYSTEM USER" else ""
        rows += "Android user" to "${DiagnosticSession.androidUserId} (headless system user mode: $headless)$systemUserNote"
        rows += "Launch count / boot count" to "${DiagnosticJournal.launchCount} / ${DiagnosticJournal.bootCount}"
        rows += "Process started" to Instant.ofEpochMilli(DiagnosticSession.processStartWallMs).toString()
        rows += "Device" to "${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT} / ${Build.DEVICE})"
        rows += "OS" to "Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT}, build ${Build.DISPLAY}, patch ${Build.VERSION.SECURITY_PATCH}"
        val clockNote = if (Year.now().value < 2024) " — CLOCK LOOKS WRONG: TLS to Firebase will fail" else ""
        rows += "Wall clock" to "${Instant.now()}$clockNote"
        rows += "HUD lane guidance" to NavigationStateManager.laneGuidanceStatus()
        val segments = DiagnosticJournal.segmentFiles()
        rows += "Journal" to (
            DiagnosticJournal.openError?.let { "UNAVAILABLE: $it" }
                ?: "${segments.sumOf { it.length() } / 1024} KB in ${segments.size} segment(s)"
        )
        return Section("Runtime", rows)
    }

    private fun firebase(app: Context): Section {
        val s = CrashReporter.status
        val rows = mutableListOf<Pair<String, String>>()
        rows += "Crashlytics state" to "${s.state}: ${s.detail}"
        rows += "Firebase project ID" to (s.firebaseProjectId ?: "—")
        rows += "Firebase app ID" to (s.firebaseAppId ?: "—")
        rows += "Sender ID" to (s.firebaseSenderId ?: "—")
        // Presence only: the project and app IDs above already identify the Firebase app, and
        // this section is exported in the support bundle.
        rows += "API key" to (s.apiKeyPresent?.let { if (it) "present (not shown)" else "MISSING" } ?: "—")
        rows += "google_app_id resource in APK" to s.googleAppIdResourcePresent.toString()
        rows += "Crashlytics build ID resource in APK" to s.crashlyticsBuildIdPresent.toString()
        rows += "Manifest firebase_crashlytics_collection_enabled" to (s.manifestCollectionFlag ?: "not set")
        rows += "Firebase data collection default" to (s.dataCollectionDefaultEnabled?.toString() ?: "—")
        rows += "Crashlytics collection enabled" to (s.crashlyticsCollectionEnabled?.toString() ?: "—")
        rows += "Crashlytics saw a crash last run" to (s.didCrashOnPreviousExecution?.toString() ?: "—")
        rows += "Google Play services" to packageState(app, GMS_PACKAGE)
        rows += "Active network" to FirebaseReachability.describeActiveNetwork(app)
        return Section("Firebase / Crashlytics", rows)
    }

    private fun usb(app: Context): Section {
        val rows = mutableListOf<Pair<String, String>>()
        val handler = UsbPlatformInfo.fixedConnectionHandler(app)
        rows += "Platform USB connection handler" to (handler?.flattenToShortString() ?: "none (standard default-handler routing)")
        rows += "Handler package" to UsbPlatformInfo.handlerPackageState(app, handler)
        rows += "This process launched by attach intent" to UsbAuthorization.wasLaunchedByAttachIntent.toString()
        rows += "Permission dialog outstanding" to UsbAuthorization.permissionDialogVisible.toString()
        rows += "Since install" to UsbAuthorization.counters(app)
        rows += "Last permission request" to LiveDiagnostics.lastPermissionRequest
        rows += "Adapter firmware / last reported" to LiveDiagnostics.lastAdapterFirmware
        val usbManager = app.getSystemService(UsbManager::class.java)
        val devices = usbManager?.deviceList?.values.orEmpty()
        if (devices.isEmpty()) rows += "Attached USB devices" to "none"
        devices.forEachIndexed { i, d ->
            rows += "USB device $i" to
                "${UsbDeviceIdentity.snapshot(d).describe()} id=${d.deviceId} node=${d.deviceName} " +
                "knownAutoBox=${KnownDevices.isKnownDevice(d.vendorId, d.productId)} " +
                "ocbm=${KnownDevices.isOcbmDevice(d.vendorId, d.productId)} hasPermission=${usbManager?.hasPermission(d)}"
        }
        return Section("USB", rows)
    }

    private fun voice(app: Context): Section {
        val rows = mutableListOf<Pair<String, String>>()
        val roles = app.getSystemService(RoleManager::class.java)
        rows += "Assistant role available" to (roles?.isRoleAvailable(RoleManager.ROLE_ASSISTANT)?.toString() ?: "RoleManager unavailable")
        rows += "Carlink holds assistant role" to (roles?.isRoleHeld(RoleManager.ROLE_ASSISTANT)?.toString() ?: "—")
        val self = ComponentName(app, CarlinkVoiceInteractionService::class.java)
        rows += "Carlink is the active VoiceInteractionService" to VoiceInteractionService.isActiveService(app, self).toString()
        rows += "Secure.voice_interaction_service" to secureSetting(app, "voice_interaction_service")
        rows += "Secure.assistant" to secureSetting(app, "assistant")
        rows += "CarPlay projection active" to VoiceAssistBridge.isProjectionActive().toString()
        rows += "Last voice session" to LiveDiagnostics.lastVoiceSession
        rows += "Last Siri request" to LiveDiagnostics.lastSiriRequest
        return Section("Voice", rows)
    }

    private fun input(): Section =
        Section(
            "Session, input and call state",
            listOf(
                "CarPlay session state" to LiveDiagnostics.carplayState,
                "Last key event at window" to LiveDiagnostics.lastKeyEvent,
                "Last key routing decision" to LiveDiagnostics.lastKeyDecision,
                "Last media-button event" to LiveDiagnostics.lastMediaButton,
                "Car media services that reached the session" to LiveDiagnostics.carMediaControllers,
                "Last call state" to LiveDiagnostics.lastCallState,
            ),
        )

    /**
     * What the head unit is publishing for day/night right now, next to what Carlink last did
     * with it. If the vehicle's display switches between day and night while the first row and
     * [LiveDiagnostics.lastHostNightMode] never change, the head unit is not publishing its
     * day/night state through `Configuration.uiMode` and nothing Carlink sends can follow it.
     */
    private fun dayNight(app: Context): Section {
        val rows = mutableListOf<Pair<String, String>>()
        val uiMode = app.resources.configuration.uiMode
        rows += "Configuration night flag (process)" to "${nightFlag(uiMode)} (uiMode=0x${uiMode.toString(16)})"
        rows += "UiModeManager" to
            try {
                val ui = app.getSystemService(UiModeManager::class.java)
                if (ui == null) "unavailable" else "night setting=${nightSetting(ui.nightMode)} mode type=${ui.currentModeType}"
            } catch (e: RuntimeException) {
                "query failed: ${e.javaClass.simpleName}"
            }
        rows += "Last host value seen" to LiveDiagnostics.lastHostNightMode
        rows += "Last night-mode decision" to LiveDiagnostics.lastNightModeDecision
        return Section("Day/night", rows)
    }

    private fun nightFlag(uiMode: Int): String =
        when (uiMode and Configuration.UI_MODE_NIGHT_MASK) {
            Configuration.UI_MODE_NIGHT_YES -> "NIGHT"
            Configuration.UI_MODE_NIGHT_NO -> "DAY"
            else -> "UNDEFINED"
        }

    private fun nightSetting(mode: Int): String =
        when (mode) {
            UiModeManager.MODE_NIGHT_AUTO -> "AUTO"
            UiModeManager.MODE_NIGHT_NO -> "NO"
            UiModeManager.MODE_NIGHT_YES -> "YES"
            UiModeManager.MODE_NIGHT_CUSTOM -> "CUSTOM"
            else -> "unknown($mode)"
        }

    private fun history(app: Context): Section {
        val rows = mutableListOf<Pair<String, String>>()
        val prev = DiagnosticJournal.previousSession
        rows += "Previous session" to (
            prev?.let { "${it.sessionId} ended ${it.finalState} (${it.reason})" } ?: "none on record"
        )
        rows += "Previous session last record" to (prev?.lastRecord ?: "—")
        ProcessExitHistory.recent(app, 5).forEachIndexed { i, e ->
            rows += "Platform exit record $i" to "${e.timestamp} ${e.reason} status=${e.status} importance=${e.importance} ${e.description ?: ""}"
        }
        CrashReporter.keySnapshot().forEach { (k, v) -> rows += "key $k" to v }
        return Section("History and Crashlytics keys", rows)
    }

    private fun secureSetting(
        app: Context,
        name: String,
    ): String =
        try {
            Settings.Secure.getString(app.contentResolver, name) ?: "unset"
        } catch (e: SecurityException) {
            "not readable by apps (${e.javaClass.simpleName})"
        }

    private fun packageState(
        app: Context,
        pkg: String,
    ): String =
        try {
            val pi = packageInfo(app.packageManager, pkg, 0)
            "installed, version ${pi.versionName}"
        } catch (_: PackageManager.NameNotFoundException) {
            "not installed, or not visible to this app"
        }

    // Only the fingerprint and whether it is the SDK's debug key: the subject of a real
    // release certificate can carry the developer's name.
    private fun signingSummary(pi: PackageInfo): String {
        val signer = pi.signingInfo?.apkContentsSigners?.firstOrNull() ?: return "unavailable"
        val bytes = signer.toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString(":") { "%02X".format(it) }
        val subject =
            try {
                val factory = java.security.cert.CertificateFactory.getInstance("X.509")
                (factory.generateCertificate(bytes.inputStream()) as java.security.cert.X509Certificate).subjectX500Principal.name
            } catch (_: java.security.cert.CertificateException) {
                ""
            }
        val debug = if (subject.contains("CN=Android Debug")) "  — ANDROID DEBUG KEYSTORE" else ""
        return "sha256 $sha…$debug"
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(
        pm: PackageManager,
        pkg: String,
        flags: Int,
    ): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(pkg, flags)
        }
}
