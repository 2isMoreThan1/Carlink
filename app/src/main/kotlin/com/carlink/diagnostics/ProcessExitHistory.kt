package com.carlink.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.time.Instant

/**
 * Why previous Carlink processes ended, as recorded by the platform
 * (`ActivityManager.getHistoricalProcessExitReasons`, API 30+).
 *
 * This is the only source that can say "killed for low memory", "stopped by the user",
 * "ANR" or "native crash" for a process that died without running any of our code. Combined
 * with the journal's clean/unclean state it separates app defects from the head unit
 * tearing the process down around ignition and radio power transitions.
 */
object ProcessExitHistory {
    data class Exit(
        val timestamp: String,
        val reason: String,
        val status: Int,
        val importance: Int,
        val description: String?,
    )

    fun recent(
        context: Context,
        max: Int,
    ): List<Exit> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
            am.getHistoricalProcessExitReasons(null, 0, max).map {
                Exit(
                    timestamp = Instant.ofEpochMilli(it.timestamp).toString(),
                    reason = reasonName(it.reason),
                    status = it.status,
                    importance = it.importance,
                    description = it.description,
                )
            }
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    @Suppress("InlinedApi")
    private fun reasonName(reason: Int): String =
        when (reason) {
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
            ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
            else -> "UNKNOWN($reason)"
        }
}
