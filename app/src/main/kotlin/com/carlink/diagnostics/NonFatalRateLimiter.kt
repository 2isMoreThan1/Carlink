package com.carlink.diagnostics

/**
 * Decides whether a non-fatal may be sent to Crashlytics.
 *
 * Two limits, both needed on a head unit:
 *  - **Per key**: the same failure repeating (a read timeout every reconnect cycle) is sent
 *    once per [perKeyIntervalMs]; the journal still records every occurrence.
 *  - **Per process**: Crashlytics keeps only the most recent eight recorded exceptions per
 *    session and drops older ones. [maxPerProcess] stays below that so an explicit proof
 *    non-fatal (which bypasses this limiter) is never evicted by automatic reports.
 */
class NonFatalRateLimiter(
    private val perKeyIntervalMs: Long,
    private val maxPerProcess: Int,
) {
    data class Decision(
        val allowed: Boolean,
        val reason: String,
        /** True the first time a key is suppressed since it was last sent; used to journal once. */
        val firstSuppression: Boolean,
    )

    private val lastSent = HashMap<String, Long>()
    private val suppressed = HashSet<String>()
    private var sent = 0

    @Synchronized
    fun tryAcquire(
        key: String,
        nowMs: Long,
    ): Decision {
        val last = lastSent[key]
        if (last != null && nowMs - last < perKeyIntervalMs) {
            return Decision(false, "duplicate within ${perKeyIntervalMs}ms", suppressed.add(key))
        }
        if (sent >= maxPerProcess) {
            return Decision(false, "per-process cap of $maxPerProcess reached", suppressed.add(key))
        }
        lastSent[key] = nowMs
        suppressed.remove(key)
        sent++
        return Decision(true, "sent", false)
    }
}
