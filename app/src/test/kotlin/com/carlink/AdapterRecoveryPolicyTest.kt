package com.carlink

import com.carlink.AdapterRecoveryPolicy.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdapterRecoveryPolicyTest {
    @Test
    fun retryBudgetUsesCappedBackoffAndRecoversAfterFreshAttach() {
        val recovery = AdapterRecoveryPolicy()
        val delays = listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L)

        delays.forEachIndexed { index, delay ->
            assertEquals(AdapterRecoveryPolicy.Retry(index + 1, delay), recovery.nextRetry())
        }
        assertNull(recovery.nextRetry())
        assertEquals(Reason.ADAPTER_UNAVAILABLE, recovery.giveUpReason())
        recovery.reset()
        assertEquals(AdapterRecoveryPolicy.Retry(1, 2_000L), recovery.nextRetry())
    }

    @Test
    fun repeatedNoResponseTakesPrecedenceOverLostPhone() {
        val recovery = AdapterRecoveryPolicy()
        recovery.onPhoneConnected()
        recovery.nextRetry()
        assertEquals(1, recovery.attemptWhileRecoveringPriorSession())
        assertNull(recovery.onTransportFailure(true, 1_000L).reason)
        assertEquals(Reason.NO_RESPONSE, recovery.onTransportFailure(true, 2_000L).reason)
        assertEquals(Reason.NO_RESPONSE, recovery.giveUpReason())
        recovery.onTransportFailure(false, 3_000L)
        assertEquals(Reason.PHONE_NOT_RECONNECTING, recovery.giveUpReason())
    }

    @Test
    fun shortStreamingFailuresSurvivePhoneReconnectUntilAStableSession() {
        val recovery = AdapterRecoveryPolicy()
        recovery.onPhoneConnected()
        recovery.onStreamingStarted(0L)
        assertNull(recovery.onTransportFailure(false, 9_999L).reason)

        recovery.onPhoneConnected()
        recovery.onStreamingStarted(20_000L)
        assertEquals(Reason.SHORT_SESSIONS, recovery.onTransportFailure(false, 21_000L).reason)

        recovery.onPhoneConnected()
        recovery.onStreamingStarted(30_000L)
        val failure = recovery.onTransportFailure(false, 40_000L)
        assertEquals(0, failure.shortSessions)
        assertNull(failure.reason)
    }
}
