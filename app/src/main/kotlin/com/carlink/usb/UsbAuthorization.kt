package com.carlink.usb

import android.content.Context
import android.content.SharedPreferences
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.edit
import com.carlink.diagnostics.CrashReporter
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.diagnostics.DiagnosticSession
import com.carlink.logging.Logger
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide coordination and diagnostics for USB authorization of the Auto Box.
 *
 * ## Where the prompt comes from
 *
 * "Allow Carlink to access Auto Box?" with "Always open Carlink when Auto Box is connected"
 * is SystemUI's `UsbPermissionActivity`. It is started only by
 * `UsbUserPermissionManager.requestPermissionDialog`, i.e. by an app calling
 * [UsbManager.requestPermission]; the app it names is the caller. Every time it appears,
 * Carlink asked for permission while it did not hold it. The only caller in this app is
 * `UsbDeviceWrapper.requestPermission()`.
 *
 * ## The platform state involved, none of it writable by this app
 *
 * 1. **Per-attach permission** — [UsbManager.hasPermission]. Dropped when the device
 *    detaches. Never persistent; re-acquiring it after a replug is by design.
 * 2. **Automatic handling on attach** — what the checkbox is meant to produce. Which
 *    platform component implements it depends on the head unit ([UsbPlatformInfo]):
 *    - **Standard routing** (`UsbProfileGroupSettingsManager.deviceAttached`): the tick
 *      calls `setDevicePackage` (`usb_device_manager.xml`); the next attach grants
 *      permission and starts Carlink with `ACTION_USB_DEVICE_ATTACHED`.
 *    - **Fixed handler** (`deviceAttachedForFixedHandler`): every attach goes to the
 *      configured component. AOSP car builds use CarUsbHandler, which keeps its own table
 *      and grants Carlink permission itself when Carlink is the only matching app. The
 *      association the tick writes is never read on this path.
 *
 * In both paths AOSP sends the `ACTION_USB_DEVICE_ATTACHED` **broadcast first** and grants
 * permission **afterwards**; on the fixed-handler path the grant comes only after a second
 * activity has started, resolved handlers and probed the device.
 *
 * ## Causes this object distinguishes
 *
 *  - **(a) The tick never reached the platform.** `UsbPermissionActivity` saves it only when
 *    the driver taps Allow (`onConfirm` on Android 13+, `onDestroy` after the Allow tap on
 *    Android 12). Covered by another window it cannot be answered,
 *    and a close-system-dialogs event finishes it unanswered (`finishOnCloseSystemDialogs`).
 *    [permissionDialogVisible] keeps this app from covering it.
 *  - **(b) The descriptor changed.** [recordIdentity] diffs every run against the last; the
 *    platform keys associations on these fields.
 *  - **(c) The platform does not consult the standard association** (fixed handler, or a
 *    head unit that does not persist it). Identical descriptor, yet
 *    [wasLaunchedByAttachIntent] stays false.
 *  - **(d) Carlink asked before the platform granted.** The runtime attach receiver reacts
 *    to the broadcast, which precedes any platform grant, and the connect attempt it starts
 *    requests permission straight away. A prompt followed shortly by
 *    `attach_intent_delivered` in the journal is this case.
 *  - **(e) Wrong Android user.** Under headless system user mode a grant made to user 0 does
 *    not exist for the driver's user; every request records the user id.
 *
 * Nothing here writes platform USB state. `grantPermission`, `setDevicePackage` and the
 * CarUsbHandler table all require the `MANAGE_USB` signature permission.
 */
object UsbAuthorization {
    private const val PREFS_NAME = "carlink_usb_authorization"
    private const val KEY_LAST_IDENTITY = "last_identity"
    private const val KEY_LAST_IDENTITY_JSON = "last_identity_fields"
    private const val KEY_ATTACH_LAUNCH_COUNT = "attach_launch_count"
    private const val KEY_MANUAL_LAUNCH_COUNT = "manual_launch_count"
    private const val KEY_PROMPT_COUNT = "permission_prompt_count"

    /**
     * Serializes permission requests process-wide.
     *
     * Every caller re-checks [UsbManager.hasPermission] *after* acquiring this, so a second
     * connect attempt that arrives while a dialog is already up returns the first request's
     * answer instead of stacking a second dialog. A stacked dialog re-prompts the driver right
     * after an answer, and dismissing it reports "denied" although permission is held.
     */
    val permissionMutex = Mutex()

    private val dialogVisible = AtomicBoolean(false)
    private val dialogListeners = CopyOnWriteArrayList<DialogListener>()

    @Volatile
    private var dialogShownAtElapsed = 0L

    /** Notified whenever the system USB permission dialog is shown or dismissed. */
    fun interface DialogListener {
        fun onPermissionDialogVisibilityChanged(visible: Boolean)
    }

    /**
     * True while this app has an outstanding [UsbManager.requestPermission] whose dialog has
     * not yet answered.
     *
     * Anything in this app that starts an activity, moves a task to the front, or otherwise
     * takes window focus MUST check this first. The dialog belongs to SystemUI; a Carlink
     * window over it leaves it unanswerable, and a dialog finished unanswered never saves the
     * "always open" tick.
     */
    val permissionDialogVisible: Boolean get() = dialogVisible.get()

    /**
     * True when the current process received `ACTION_USB_DEVICE_ATTACHED` as an activity
     * intent, which the platform (or its fixed handler) only does after granting permission.
     */
    @Volatile
    var wasLaunchedByAttachIntent: Boolean = false
        private set

    fun addDialogListener(listener: DialogListener) {
        dialogListeners.add(listener)
    }

    fun removeDialogListener(listener: DialogListener) {
        dialogListeners.remove(listener)
    }

    /** The runtime `ACTION_USB_DEVICE_ATTACHED` broadcast arrived for an Auto Box. */
    fun onAttachBroadcast(
        identity: UsbDeviceIdentity,
        deviceName: String,
    ) {
        DiagnosticJournal.record(
            Channel.USB,
            "attach_broadcast",
            "device" to identity.describe(),
            "node" to deviceName,
            "user" to DiagnosticSession.androidUserId,
        )
    }

    /**
     * The platform delivered `ACTION_USB_DEVICE_ATTACHED` to the activity — only done after it
     * granted permission, so this is the ground truth that automatic handling worked.
     */
    fun onAttachIntentDelivered(
        entry: String,
        identity: UsbDeviceIdentity?,
        deviceName: String?,
    ) {
        wasLaunchedByAttachIntent = true
        DiagnosticJournal.record(
            Channel.USB_AUTH,
            "attach_intent_delivered",
            "entry" to entry,
            "device" to identity?.describe(),
            "node" to deviceName,
            "user" to DiagnosticSession.androidUserId,
        )
        CrashReporter.setKey("launched_by_attach", true)
    }

    /**
     * Mark the permission dialog as shown. Balanced by [onPermissionDialogClosed] in a
     * `finally` at the call site so an exception or cancellation cannot leave the gate closed.
     */
    fun onPermissionDialogShown(
        context: Context,
        origin: String,
    ) {
        if (dialogVisible.compareAndSet(false, true)) {
            dialogShownAtElapsed = SystemClock.elapsedRealtime()
            val count = prefs(context).getInt(KEY_PROMPT_COUNT, 0) + 1
            prefs(context).edit { putInt(KEY_PROMPT_COUNT, count) }
            CrashReporter.setKey("prompts_count", count)
            DiagnosticJournal.warn(Channel.USB_AUTH, "permission_dialog_shown", "prompt" to count, "origin" to origin)
            logInfo(
                "[USB_AUTH] Permission dialog shown (prompt #$count since install) — " +
                    "suppressing app-initiated focus changes until it closes",
                tag = Logger.Tags.USB,
            )
            dialogListeners.forEach { it.onPermissionDialogVisibilityChanged(true) }
        }
    }

    fun onPermissionDialogClosed(outcome: String) {
        if (dialogVisible.compareAndSet(true, false)) {
            val openMs = SystemClock.elapsedRealtime() - dialogShownAtElapsed
            DiagnosticJournal.record(Channel.USB_AUTH, "permission_dialog_closed", "outcome" to outcome, "openMs" to openMs)
            logInfo("[USB_AUTH] Permission dialog closed ($outcome after ${openMs}ms)", tag = Logger.Tags.USB)
            dialogListeners.forEach { it.onPermissionDialogVisibilityChanged(false) }
        }
    }

    /**
     * Record how this process was started and what the Auto Box's descriptor looks like now,
     * then report the delta against the previous run. The outcomes map onto causes (b)/(c).
     *
     * @param launchedByAttachIntent true when the activity was started with
     *   `ACTION_USB_DEVICE_ATTACHED`, which only happens after a platform grant.
     */
    fun recordIdentity(
        context: Context,
        identity: UsbDeviceIdentity,
        launchedByAttachIntent: Boolean,
    ) {
        val p = prefs(context)
        val previousDescription = p.getString(KEY_LAST_IDENTITY, null)
        val previous = readIdentity(p)
        val attachLaunches = p.getInt(KEY_ATTACH_LAUNCH_COUNT, 0) + if (launchedByAttachIntent) 1 else 0
        val manualLaunches = p.getInt(KEY_MANUAL_LAUNCH_COUNT, 0) + if (launchedByAttachIntent) 0 else 1
        val prompts = p.getInt(KEY_PROMPT_COUNT, 0)
        val drift = previous?.let { identity.diff(it) }.orEmpty()
        val verdict =
            when {
                previous == null -> "baseline"
                drift.isEmpty() -> "identical"
                else -> "changed"
            }

        logInfo(
            "[USB_AUTH] Auto Box identity: ${identity.describe()} " +
                "launchedByAttachIntent=$launchedByAttachIntent " +
                "(attachLaunches=$attachLaunches manualLaunches=$manualLaunches prompts=$prompts) descriptor=$verdict",
            tag = Logger.Tags.USB,
        )
        DiagnosticJournal.record(
            Channel.USB_AUTH,
            "identity",
            "device" to identity.describe(),
            "launchedByAttach" to launchedByAttachIntent,
            "attachLaunches" to attachLaunches,
            "manualLaunches" to manualLaunches,
            "prompts" to prompts,
            "descriptor" to verdict,
        )
        CrashReporter.setKey("usb_identity", identity.describe())
        CrashReporter.setKey("launched_by_attach", launchedByAttachIntent)
        CrashReporter.setKey("attach_launches", attachLaunches)
        CrashReporter.setKey("manual_launches", manualLaunches)
        CrashReporter.setKey("prompts_count", prompts)

        when (verdict) {
            "baseline" ->
                logInfo(
                    "[USB_AUTH] No previous descriptor on record — this is the baseline.",
                    tag = Logger.Tags.USB,
                )

            "identical" ->
                logInfo(
                    "[USB_AUTH] Descriptor identical to previous run — a repeating prompt is NOT " +
                        "descriptor drift; see causes (a), (c), (d), (e) in the UsbAuthorization KDoc.",
                    tag = Logger.Tags.USB,
                )

            else -> {
                logWarn(
                    "[USB_AUTH] Descriptor CHANGED since previous run — this alone defeats a saved " +
                        "association (cause (b)). Changes: ${drift.joinToString("; ")}. Previous: $previousDescription",
                    tag = Logger.Tags.USB,
                )
                DiagnosticJournal.warn(Channel.USB_AUTH, "descriptor_drift", "changes" to drift.joinToString("; "))
                CrashReporter.setKey("usb_descriptor_drift", true)
                CrashReporter.reportInvariant("usb.descriptor_drift", drift.joinToString("; "))
            }
        }

        p.edit {
            putString(KEY_LAST_IDENTITY, identity.describe())
            putString(KEY_LAST_IDENTITY_JSON, encodeIdentity(identity.copy(serialNumber = identity.serialKey())))
            putInt(KEY_ATTACH_LAUNCH_COUNT, attachLaunches)
            putInt(KEY_MANUAL_LAUNCH_COUNT, manualLaunches)
        }
    }

    fun counters(context: Context): String {
        val p = prefs(context)
        return "prompts=${p.getInt(KEY_PROMPT_COUNT, 0)} attachLaunches=${p.getInt(KEY_ATTACH_LAUNCH_COUNT, 0)} " +
            "manualLaunches=${p.getInt(KEY_MANUAL_LAUNCH_COUNT, 0)}"
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // Field-delimited rather than JSON: the values are a handful of ints and short strings,
    // and pulling in org.json for a diagnostics blob would be the only reason this file
    // needed it. '\u001f' (unit separator) cannot appear in a USB string descriptor.
    private const val FIELD_SEP = "\u001f"

    private fun encodeIdentity(identity: UsbDeviceIdentity): String =
        listOf(
            identity.vendorId.toString(),
            identity.productId.toString(),
            identity.deviceClass.toString(),
            identity.deviceSubclass.toString(),
            identity.deviceProtocol.toString(),
            identity.manufacturerName ?: "",
            identity.productName ?: "",
            identity.serialNumber,
            identity.interfaceCount.toString(),
            identity.interfaceDescriptors.joinToString(","),
        ).joinToString(FIELD_SEP)

    private fun readIdentity(p: SharedPreferences): UsbDeviceIdentity? {
        val raw = p.getString(KEY_LAST_IDENTITY_JSON, null) ?: return null
        val f = raw.split(FIELD_SEP)
        if (f.size != 10) return null
        return try {
            UsbDeviceIdentity(
                vendorId = f[0].toInt(),
                productId = f[1].toInt(),
                deviceClass = f[2].toInt(),
                deviceSubclass = f[3].toInt(),
                deviceProtocol = f[4].toInt(),
                manufacturerName = f[5].ifEmpty { null },
                productName = f[6].ifEmpty { null },
                serialNumber = f[7],
                interfaceCount = f[8].toInt(),
                interfaceDescriptors = f[9].split(",").filter { it.isNotEmpty() },
            )
        } catch (_: NumberFormatException) {
            null
        }
    }
}
