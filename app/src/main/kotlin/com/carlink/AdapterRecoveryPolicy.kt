package com.carlink

/** Tracks USB retry budget and failure history across connection attempts. */
internal class AdapterRecoveryPolicy {
    enum class Reason { NO_RESPONSE, SHORT_SESSIONS, PHONE_NOT_RECONNECTING, ADAPTER_UNAVAILABLE }

    data class Failure(val noResponses: Int, val shortSessions: Int, val reason: Reason?)
    data class Retry(val attempt: Int, val delayMs: Long)

    private var attempts = 0
    private var hadPhoneSession = false
    private var noResponses = 0
    private var shortSessions = 0
    private var streamingStartedAtMs: Long? = null

    @Synchronized
    fun reset() {
        attempts = 0
        hadPhoneSession = false
        noResponses = 0
        shortSessions = 0
        streamingStartedAtMs = null
    }

    @Synchronized
    fun resetAttempts() {
        attempts = 0
    }

    @Synchronized
    fun onPhoneConnected() {
        attempts = 0
        noResponses = 0
        hadPhoneSession = true
        streamingStartedAtMs = null
    }

    @Synchronized
    fun onStreamingStarted(nowMs: Long) {
        streamingStartedAtMs = nowMs
    }

    @Synchronized
    fun onTransportFailure(noInitialResponse: Boolean, nowMs: Long): Failure {
        noResponses = if (noInitialResponse) noResponses + 1 else 0
        streamingStartedAtMs?.let { started ->
            shortSessions = if (nowMs - started < SHORT_SESSION_MS) shortSessions + 1 else 0
        }
        streamingStartedAtMs = null
        return Failure(noResponses, shortSessions, adapterFailureReason())
    }

    @Synchronized
    fun attemptWhileRecoveringPriorSession(): Int? = attempts.takeIf { hadPhoneSession && it > 0 }

    @Synchronized
    fun nextRetry(): Retry? {
        if (attempts == MAX_ATTEMPTS) {
            attempts = 0
            return null
        }
        val delayMs = minOf(2_000L shl attempts, 30_000L)
        attempts++
        return Retry(attempts, delayMs)
    }

    @Synchronized
    fun giveUpReason(): Reason =
        adapterFailureReason() ?: if (hadPhoneSession) Reason.PHONE_NOT_RECONNECTING else Reason.ADAPTER_UNAVAILABLE

    private fun adapterFailureReason(): Reason? =
        when {
            noResponses >= 2 -> Reason.NO_RESPONSE
            shortSessions >= 2 -> Reason.SHORT_SESSIONS
            else -> null
        }

    companion object {
        const val MAX_ATTEMPTS = 5
        private const val SHORT_SESSION_MS = 10_000L
    }
}
