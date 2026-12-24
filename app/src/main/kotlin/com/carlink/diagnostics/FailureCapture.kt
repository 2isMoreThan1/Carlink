package com.carlink.diagnostics

import android.os.Process
import com.carlink.diagnostics.DiagnosticJournal.Channel
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Process-wide uncaught-exception capture.
 *
 * Installed in front of the handler that is already there, which is Crashlytics' handler
 * when Firebase initialized (it chains to the platform's in turn). The crash is journaled,
 * the journal is flushed within [FLUSH_BUDGET_MS], and the same throwable is passed on
 * unchanged, so Crashlytics still records the fatal and the platform still kills the
 * process. Nothing here keeps a crashed process alive.
 *
 * Coroutine failures arrive here too: an uncaught exception in a `launch` without a
 * `CoroutineExceptionHandler` is delivered to the thread's uncaught-exception handler.
 */
object FailureCapture {
    private const val FLUSH_BUDGET_MS = 1_500L
    private val installed = AtomicBoolean(false)

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                DiagnosticJournal.error(Channel.ERROR, "uncaught_exception", throwable, "thread" to thread.name)
                DiagnosticJournal.markCrashed(throwable)
                DiagnosticJournal.flushBlocking(FLUSH_BUDGET_MS)
            } catch (_: Throwable) {
                // Recording the crash must never prevent it from reaching Crashlytics and the
                // platform handler below.
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
        DiagnosticJournal.record(
            Channel.LIFECYCLE,
            "uncaught_handler_installed",
            "chainsTo" to (previous?.javaClass?.name ?: "none"),
        )
    }
}
