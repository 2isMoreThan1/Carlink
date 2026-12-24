package com.carlink.diagnostics

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.UserManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Identity of this process's diagnostic session.
 *
 * [id] is the value to search for everywhere. It prefixes every journal record, is the
 * Crashlytics user identifier and `diag_session_id` custom key, and is shown on the
 * Diagnostics screen, so a Crashlytics report, a journal excerpt and a logcat capture from
 * the same run join on one string instead of on guessed timestamps. One id per process.
 */
object DiagnosticSession {
    val id: String =
        "DS-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "-" +
            UUID.randomUUID().toString().take(4)

    val processStartWallMs: Long = System.currentTimeMillis()
    val processStartElapsedMs: Long = SystemClock.elapsedRealtime()

    val processName: String by lazy { Application.getProcessName() ?: "unknown" }

    val pid: Int get() = Process.myPid()

    /** Android user this process runs as (`uid / PER_USER_RANGE`, which is 100000). */
    val androidUserId: Int get() = Process.myUid() / 100_000

    /**
     * True when the device runs Headless System User Mode and this process belongs to that
     * headless user 0, rather than to the driver's foreground user. USB grants and settings
     * made in one user are invisible to the other.
     */
    fun isHeadlessSystemUser(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        if (!UserManager.isHeadlessSystemUserMode()) return false
        return context.getSystemService(UserManager::class.java)?.isSystemUser == true
    }
}
