package com.carlink.diagnostics

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.carlink.BuildConfig
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The only place in the app that talks to Firebase Crashlytics (layer 3).
 *
 * Before this existed, every call site did `try { FirebaseCrashlytics.getInstance()… }
 * catch (_: Exception) {}`. When Firebase is not initialized in the process — no
 * `google-services.json` applied to the build, a variant without a registered Firebase app,
 * a process where `FirebaseInitProvider` did not run — `getInstance()` throws
 * `IllegalStateException`, and those empty catches turned "Crashlytics cannot work at all"
 * into complete silence. Here that state is detected once, kept in [status], written to
 * logcat and the journal at ERROR, and shown on the Diagnostics screen.
 *
 * Delivery facts the rest of the app has to respect (Firebase Crashlytics documentation):
 *  - Recorded non-fatals are batched on disk and uploaded on the **next app launch**, not
 *    when recorded. Fatal reports are also finalized and sent on a later launch. A head unit
 *    that is offline, or that never relaunches Carlink, never uploads anything.
 *  - Only the most recent eight recorded exceptions per session are kept, hence the
 *    [NonFatalRateLimiter] budget.
 *  - [FirebaseCrashlytics.log] entries and custom keys are context attached to a report.
 *    They are not a log stream and are never uploaded on their own.
 */
object CrashReporter {
    private const val TAG = "CL.CRASHLYTICS"
    private const val NONFATAL_KEY_INTERVAL_MS = 10 * 60_000L
    private const val NONFATAL_PROCESS_CAP = 6
    private const val BUILD_ID_RESOURCE = "com.google.firebase.crashlytics.build_id"
    private const val BUILD_ID_RESOURCE_LEGACY = "com.google.firebase.crashlytics.mapping_file_id"
    private const val MANIFEST_COLLECTION_FLAG = "firebase_crashlytics_collection_enabled"

    enum class State {
        NOT_STARTED,
        INITIALIZED,

        /** No Firebase configuration in this APK / process. Nothing can ever be reported. */
        NOT_CONFIGURED,
        FAILED,
    }

    data class Status(
        val state: State,
        val detail: String,
        val firebaseProjectId: String? = null,
        val firebaseAppId: String? = null,
        val firebaseSenderId: String? = null,
        val apiKeyPresent: Boolean? = null,
        val dataCollectionDefaultEnabled: Boolean? = null,
        val crashlyticsCollectionEnabled: Boolean? = null,
        val didCrashOnPreviousExecution: Boolean? = null,
        val googleAppIdResourcePresent: Boolean = false,
        val crashlyticsBuildIdPresent: Boolean = false,
        val manifestCollectionFlag: String? = null,
    )

    data class ProofResult(
        val proofId: String?,
        val message: String,
    )

    @Volatile
    var status: Status = Status(State.NOT_STARTED, "CrashReporter.initialize() has not run")
        private set

    @Volatile
    private var crashlytics: FirebaseCrashlytics? = null

    private val keys = ConcurrentHashMap<String, String>()
    private val limiter = NonFatalRateLimiter(NONFATAL_KEY_INTERVAL_MS, NONFATAL_PROCESS_CAP)
    private var recordedProofId: String? = null
    private val sdkFailureLogged = AtomicBoolean(false)

    /** Custom keys set this process, as last written. Shown in diagnostics and the support bundle. */
    fun keySnapshot(): Map<String, String> = keys.toSortedMap()

    fun initialize(context: Context) {
        if (status.state != State.NOT_STARTED) return
        val app = context.applicationContext
        val googleAppIdPresent = hasStringResource(app, "google_app_id")
        val buildIdPresent =
            hasStringResource(app, BUILD_ID_RESOURCE) ||
                hasStringResource(app, BUILD_ID_RESOURCE.replace('.', '_')) ||
                hasStringResource(app, BUILD_ID_RESOURCE_LEGACY) ||
                hasStringResource(app, BUILD_ID_RESOURCE_LEGACY.replace('.', '_'))
        val manifestFlag = readManifestBoolean(app, MANIFEST_COLLECTION_FLAG)
        try {
            val firebaseApp =
                if (FirebaseApp.getApps(app).isNotEmpty()) FirebaseApp.getInstance() else FirebaseApp.initializeApp(app)
            if (firebaseApp == null) {
                val why =
                    if (googleAppIdPresent) {
                        "FirebaseApp.initializeApp() returned null although google_app_id is present"
                    } else {
                        "google_app_id resource is missing: google-services.json was not applied to this build variant"
                    }
                status =
                    Status(
                        State.NOT_CONFIGURED,
                        why,
                        googleAppIdResourcePresent = googleAppIdPresent,
                        crashlyticsBuildIdPresent = buildIdPresent,
                        manifestCollectionFlag = manifestFlag,
                    )
                Log.e(TAG, "Firebase is NOT configured in this process; no crash report can ever be produced. $why")
                return
            }
            val c = FirebaseCrashlytics.getInstance()
            val options = firebaseApp.options
            status =
                Status(
                    state = State.INITIALIZED,
                    detail = "Firebase SDK initialized locally. Upload status is verified by a received report.",
                    firebaseProjectId = options.projectId,
                    firebaseAppId = options.applicationId,
                    firebaseSenderId = options.gcmSenderId,
                    apiKeyPresent = options.apiKey.isNotBlank(),
                    dataCollectionDefaultEnabled = firebaseApp.isDataCollectionDefaultEnabled,
                    crashlyticsCollectionEnabled = c.isCrashlyticsCollectionEnabled,
                    didCrashOnPreviousExecution = c.didCrashOnPreviousExecution(),
                    googleAppIdResourcePresent = googleAppIdPresent,
                    crashlyticsBuildIdPresent = buildIdPresent,
                    manifestCollectionFlag = manifestFlag,
                )
            crashlytics = c
            Log.i(
                TAG,
                "Crashlytics SDK initialized locally: project=${options.projectId} app=${options.applicationId} " +
                    "collection=${c.isCrashlyticsCollectionEnabled} crashedLastRun=${status.didCrashOnPreviousExecution} " +
                    "buildId=${if (buildIdPresent) "present" else "MISSING"}",
            )
            runSafely("setUserId") { c.setUserId(DiagnosticSession.id) }
            setBaseKeys(app)
        } catch (e: RuntimeException) {
            fail(e, googleAppIdPresent, buildIdPresent, manifestFlag)
        } catch (e: LinkageError) {
            fail(e, googleAppIdPresent, buildIdPresent, manifestFlag)
        }
    }

    fun setKey(
        key: String,
        value: String,
    ) {
        val safe = Redactor.scrub(value)
        keys[key] = safe
        crashlytics?.let { c -> runSafely("setCustomKey") { c.setCustomKey(key, safe) } }
    }

    fun setKey(
        key: String,
        value: Boolean,
    ) {
        keys[key] = value.toString()
        crashlytics?.let { c -> runSafely("setCustomKey") { c.setCustomKey(key, value) } }
    }

    fun setKey(
        key: String,
        value: Int,
    ) {
        keys[key] = value.toString()
        crashlytics?.let { c -> runSafely("setCustomKey") { c.setCustomKey(key, value) } }
    }

    fun setKey(
        key: String,
        value: Long,
    ) {
        keys[key] = value.toString()
        crashlytics?.let { c -> runSafely("setCustomKey") { c.setCustomKey(key, value) } }
    }

    /** Context line attached to the next report. Called for every journal record. */
    fun breadcrumb(message: String) {
        val c = crashlytics ?: return
        runSafely("log") { c.log(message) }
    }

    /**
     * Record a non-fatal, subject to [NonFatalRateLimiter]. Returns true when it was handed
     * to Crashlytics (which uploads it on the next launch).
     */
    fun recordNonFatal(
        category: String,
        throwable: Throwable,
        dedupKey: String = "$category|${throwable.javaClass.name}",
    ): Boolean {
        val decision = limiter.tryAcquire(dedupKey, SystemClock.elapsedRealtime())
        if (!decision.allowed) {
            if (decision.firstSuppression) {
                DiagnosticJournal.record(Channel.ERROR, "nonfatal_suppressed", "category" to category, "why" to decision.reason)
            }
            return false
        }
        val c = crashlytics
        if (c == null) {
            DiagnosticJournal.warn(
                Channel.ERROR,
                "nonfatal_not_reportable",
                "category" to category,
                "crashlytics" to status.state.name,
                "err" to throwable.javaClass.name,
            )
            return false
        }
        val accepted = runSafely("recordException") {
            c.setCustomKey("last_nonfatal_category", category)
            c.recordException(throwable)
        }
        DiagnosticJournal.warn(
            Channel.ERROR,
            if (accepted) "nonfatal_recorded" else "nonfatal_sdk_failed",
            "category" to category,
            "err" to throwable.javaClass.name,
        )
        return accepted
    }

    /** A state the code treats as impossible or unsupported, reported without a caught exception. */
    fun reportInvariant(
        category: String,
        message: String,
        dedupKey: String = category,
    ): Boolean = recordNonFatal(category, DiagnosticException(category, message), dedupKey)

    /**
     * Controlled non-fatal carrying a unique proof id in the exception message, a custom key
     * and a log line. Crashlytics is proven only when this id is visible in the console for
     * the matching app id and version.
     */
    @Synchronized
    fun runProof(): ProofResult {
        val c =
            crashlytics
                ?: return ProofResult(null, "Crashlytics unavailable (${status.state}): ${status.detail}")
        if (!c.isCrashlyticsCollectionEnabled) {
            return ProofResult(null, "Crashlytics automatic collection is disabled for this installation.")
        }
        val proofId = "${DiagnosticSession.id}-P1"
        recordedProofId?.let { return ProofResult(it, proofInstructions(it)) }
        val ok =
            runSafely("proof") {
                c.setCustomKey("diag_proof_id", proofId)
                c.log(
                    "[DIAG_PROOF] proof=$proofId session=${DiagnosticSession.id} app=${BuildConfig.APPLICATION_ID} " +
                        "version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) " +
                        "build=${BuildConfig.BUILD_TYPE}/${BuildConfig.FLAVOR}",
                )
                c.recordException(DiagnosticProofException(proofId))
            }
        if (!ok) {
            DiagnosticJournal.warn(Channel.DIAG, "crashlytics_proof_failed", "proof" to proofId)
            return ProofResult(null, "Crashlytics could not queue the test report. See the diagnostic journal.")
        }
        recordedProofId = proofId
        keys["diag_proof_id"] = proofId
        DiagnosticJournal.record(Channel.DIAG, "crashlytics_proof_recorded", "proof" to proofId)
        return ProofResult(proofId, proofInstructions(proofId))
    }

    private fun proofInstructions(proofId: String): String =
        "Queued test report $proofId. Force stop Carlink from Android’s app info, then reopen it with internet access. " +
            "Look for the proof ID in the Crashlytics event’s custom keys."

    /** Debug builds only: arm, flush, then throw an uncaught exception on the main thread. */
    fun forceTestCrash() {
        check(BuildConfig.DEBUG) { "The forced test crash is only available in debug builds" }
        val proofId = "${DiagnosticSession.id}-C1"
        crashlytics?.let { c ->
            runSafely("crashProof") {
                c.setCustomKey("diag_proof_id", proofId)
                c.log("[DIAG_PROOF] forced fatal proof=$proofId")
            }
        }
        DiagnosticJournal.warn(Channel.DIAG, "test_crash_armed", "proof" to proofId)
        DiagnosticJournal.armTestCrash(proofId)
        Thread({
            DiagnosticJournal.flushBlocking(2_000)
            Handler(Looper.getMainLooper()).post { throw DiagnosticTestCrash(proofId) }
        }, "carlink-diag-crash").start()
    }

    fun checkForUnsentReports(onResult: (String) -> Unit) {
        val c = crashlytics ?: return onResult("Crashlytics unavailable (${status.state})")
        try {
            c.checkForUnsentReports().addOnCompleteListener { task ->
                val text =
                    if (task.isSuccessful) {
                        "unsentReports=${task.result} (always false while automatic collection is enabled)"
                    } else {
                        "check failed: ${task.exception?.javaClass?.simpleName}: ${task.exception?.message}"
                    }
                DiagnosticJournal.record(Channel.DIAG, "unsent_reports_check", "result" to text)
                onResult(text)
            }
        } catch (e: RuntimeException) {
            onResult("checkForUnsentReports threw ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun sendUnsentReports(): String {
        val c = crashlytics ?: return "Crashlytics unavailable (${status.state})"
        val ok = runSafely("sendUnsentReports") { c.sendUnsentReports() }
        val text =
            if (ok) {
                "sendUnsentReports() called. It only acts when automatic collection is disabled; " +
                    "with collection enabled, queued reports upload on the next launch."
            } else {
                "sendUnsentReports() threw; see logcat tag $TAG"
            }
        DiagnosticJournal.record(Channel.DIAG, "send_unsent_reports", "result" to text)
        return text
    }

    private fun setBaseKeys(app: Context) {
        setKey("diag_session_id", DiagnosticSession.id)
        setKey("app_version", BuildConfig.VERSION_NAME)
        setKey("app_version_code", BuildConfig.VERSION_CODE)
        setKey("build_type", BuildConfig.BUILD_TYPE)
        setKey("flavor", BuildConfig.FLAVOR)
        setKey("application_id", app.packageName)
        setKey("process", DiagnosticSession.processName)
        setKey("android_user", DiagnosticSession.androidUserId)
        setKey("sdk_int", android.os.Build.VERSION.SDK_INT)
        setKey("os_build", android.os.Build.DISPLAY)
    }

    private fun fail(
        e: Throwable,
        googleAppIdPresent: Boolean,
        buildIdPresent: Boolean,
        manifestFlag: String?,
    ) {
        crashlytics = null
        status =
            Status(
                State.FAILED,
                "${e.javaClass.simpleName}: ${e.message}",
                googleAppIdResourcePresent = googleAppIdPresent,
                crashlyticsBuildIdPresent = buildIdPresent,
                manifestCollectionFlag = manifestFlag,
            )
        Log.e(TAG, "Crashlytics could not be initialized in this process; nothing will be reported", e)
    }

    /** Returns false when the SDK call threw. The first failure is logged; later ones are counted silently. */
    private inline fun runSafely(
        op: String,
        block: () -> Unit,
    ): Boolean =
        try {
            block()
            true
        } catch (e: RuntimeException) {
            if (sdkFailureLogged.compareAndSet(false, true)) {
                Log.e(TAG, "Crashlytics call '$op' failed; later failures are not logged", e)
            }
            false
        }

    private fun hasStringResource(
        context: Context,
        name: String,
    ): Boolean = context.resources.getIdentifier(name, "string", context.packageName) != 0

    private fun readManifestBoolean(
        context: Context,
        key: String,
    ): String? =
        try {
            @Suppress("DEPRECATION")
            val metaData = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
            if (metaData?.containsKey(key) == true) metaData.getBoolean(key).toString() else null
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
}

/** Invariant or unsupported condition reported without an underlying exception. */
class DiagnosticException(
    val category: String,
    message: String,
) : RuntimeException("[$category] $message")

/** Controlled non-fatal used to prove the Crashlytics pipeline end to end. */
class DiagnosticProofException(
    proofId: String,
) : RuntimeException("Carlink Crashlytics proof $proofId (controlled non-fatal, not a defect)")

/** Controlled fatal used to prove the Crashlytics crash pipeline. Debug builds only. */
class DiagnosticTestCrash(
    proofId: String,
) : RuntimeException("Carlink forced test crash $proofId (debug build only, not a defect)")
