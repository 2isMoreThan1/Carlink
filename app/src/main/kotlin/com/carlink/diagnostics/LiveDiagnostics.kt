package com.carlink.diagnostics

import java.time.LocalTime
import java.time.temporal.ChronoUnit

/**
 * Latest value of each decision point, for the Diagnostics screen and the support bundle.
 * The journal holds the history; this holds "what happened last" without a file read.
 * Assigned values are time-stamped and redacted.
 */
object LiveDiagnostics {
    @Volatile var carplayState: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastKeyEvent: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastKeyDecision: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastMediaButton: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var carMediaControllers: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastVoiceSession: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastSiriRequest: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastCallState: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastPermissionRequest: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastAdapterFirmware: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastHostNightMode: String = "none"
        set(value) {
            field = stamp(value)
        }

    @Volatile var lastNightModeDecision: String = "none"
        set(value) {
            field = stamp(value)
        }

    private fun stamp(value: String): String = "${LocalTime.now().truncatedTo(ChronoUnit.SECONDS)} ${Redactor.scrub(value)}"
}
