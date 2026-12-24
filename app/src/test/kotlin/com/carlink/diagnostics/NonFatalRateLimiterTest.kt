package com.carlink.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crashlytics keeps only the latest eight recorded exceptions per session. A reconnect loop
 * that reported every read timeout would evict the one report that explains the failure.
 */
class NonFatalRateLimiterTest {
    private val limiter = NonFatalRateLimiter(perKeyIntervalMs = 1_000, maxPerProcess = 3)

    @Test
    fun `a repeat inside the interval is suppressed and journaled once`() {
        assertTrue(limiter.tryAcquire("usb.read", 0).allowed)
        val first = limiter.tryAcquire("usb.read", 100)
        val second = limiter.tryAcquire("usb.read", 200)
        assertFalse(first.allowed)
        assertTrue(first.firstSuppression)
        assertFalse(second.allowed)
        assertFalse(second.firstSuppression)
    }

    @Test
    fun `the same key is sent again after the interval`() {
        assertTrue(limiter.tryAcquire("usb.read", 0).allowed)
        assertTrue(limiter.tryAcquire("usb.read", 1_000).allowed)
    }

    @Test
    fun `different keys are independent until the process cap`() {
        assertTrue(limiter.tryAcquire("a", 0).allowed)
        assertTrue(limiter.tryAcquire("b", 0).allowed)
        assertTrue(limiter.tryAcquire("c", 0).allowed)
        val capped = limiter.tryAcquire("d", 0)
        assertFalse(capped.allowed)
        assertTrue(capped.reason, capped.reason.contains("cap"))
    }
}
