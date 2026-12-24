package com.carlink.platform

import com.carlink.platform.NightModeSync.Action
import com.carlink.platform.NightModeSync.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Day/night propagation policy. The vehicle half (does the head unit flip `uiMode` at all,
 * does the adapter and phone honour the command) needs hardware; everything from "a host
 * value or session event arrived" to "a command was written" is decided here.
 */
class NightModeSyncTest {
    private val writes = mutableListOf<Boolean>()
    private var sendSucceeds = true
    private val sync =
        NightModeSync { night ->
            writes += night
            sendSucceeds
        }

    @Test
    fun `saved Light overrides a dark head unit when the adapter and phone connect`() {
        val light = NightModeSync(ProjectionAppearance.LIGHT) { night ->
            writes += night
            true
        }

        light.onAdapterReady(hostNight = true)
        light.onPhoneSessionStarted(hostNight = true)
        light.onSessionEnded()
        light.onPhoneSessionStarted(hostNight = true)

        assertEquals(listOf(false, false, false), writes)
    }

    @Test
    fun `appearance switches live and Auto resumes following the head unit`() {
        sync.onPhoneSessionStarted(hostNight = true)

        sync.onAppearanceChanged(ProjectionAppearance.LIGHT, hostNight = true)
        sync.onHostNightMode(false)
        assertEquals(Action.SKIPPED, sync.onHostNightMode(true).action)
        sync.onAppearanceChanged(ProjectionAppearance.DARK, hostNight = true)
        assertEquals(Action.SKIPPED, sync.onHostNightMode(false).action)
        sync.onAppearanceChanged(ProjectionAppearance.AUTO, hostNight = false)
        sync.onHostNightMode(true)

        assertEquals(listOf(true, false, true, false, true), writes)
    }

    @Test
    fun `selecting the active appearance again reapplies it without reconnecting`() {
        sync.onPhoneSessionStarted(hostNight = true)

        val outcome = sync.onAppearanceChanged(ProjectionAppearance.DARK, hostNight = true)

        assertEquals(Action.SENT, outcome.action)
        assertEquals(listOf(true, true), writes)
    }

    @Test
    fun `host changes before the adapter is ready are held, not written`() {
        val outcome = sync.onHostNightMode(true)

        assertEquals(Action.SKIPPED, outcome.action)
        assertTrue(writes.isEmpty())
        assertEquals(true, sync.snapshot.hostNight)
    }

    @Test
    fun `adapter ready writes the host state as a primer that does not count as reaching the phone`() {
        val outcome = sync.onAdapterReady(hostNight = true)

        assertEquals(Action.SENT, outcome.action)
        assertEquals(listOf(true), writes)
        assertFalse(sync.snapshot.lastSentReachedPhone)
    }

    @Test
    fun `phone session start re-sends the value the primer already wrote`() {
        // The field failure: already dark at ignition, primer written before any phone was
        // connected, and nothing told the phone afterwards because the value never changed.
        sync.onAdapterReady(hostNight = true)

        val outcome = sync.onPhoneSessionStarted(hostNight = true)

        assertEquals(Action.SENT, outcome.action)
        assertEquals(Trigger.PHONE_SESSION_STARTED, outcome.trigger)
        assertEquals(listOf(true, true), writes)
        assertTrue(sync.snapshot.lastSentReachedPhone)
    }

    @Test
    fun `one transition delivered through several callbacks is written once`() {
        sync.onAdapterReady(hostNight = false)
        sync.onPhoneSessionStarted(hostNight = false)
        writes.clear()

        // Application callback, activity callback, then an unrelated configuration change.
        assertEquals(Action.SENT, sync.onHostNightMode(true).action)
        assertEquals(Action.SKIPPED, sync.onHostNightMode(true).action)
        assertEquals(Action.SKIPPED, sync.onHostNightMode(true).action)
        assertEquals(listOf(true), writes)
    }

    @Test
    fun `every real transition during a phone session is written`() {
        sync.onAdapterReady(hostNight = false)
        sync.onPhoneSessionStarted(hostNight = false)
        writes.clear()

        sync.onHostNightMode(true)
        sync.onHostNightMode(false)
        sync.onHostNightMode(true)

        assertEquals(listOf(true, false, true), writes)
    }

    @Test
    fun `a host change while waiting for the phone updates the primer once`() {
        sync.onAdapterReady(hostNight = false)

        assertEquals(Action.SENT, sync.onHostNightMode(true).action)
        assertEquals(Action.SKIPPED, sync.onHostNightMode(true).action)
        assertEquals(listOf(false, true), writes)
        assertFalse(sync.snapshot.lastSentReachedPhone)
    }

    @Test
    fun `a failed phone-session write is retried by the next identical host value`() {
        sync.onAdapterReady(hostNight = true)
        sendSucceeds = false
        assertEquals(Action.SEND_FAILED, sync.onPhoneSessionStarted(hostNight = true).action)
        sendSucceeds = true

        val retry = sync.onHostNightMode(true)

        assertEquals(Action.SENT, retry.action)
        assertEquals("last write did not reach the phone session", retry.reason)
        assertTrue(sync.snapshot.lastSentReachedPhone)
    }

    @Test
    fun `a new session re-sends even when the host value never changed`() {
        sync.onAdapterReady(hostNight = true)
        sync.onPhoneSessionStarted(hostNight = true)
        sync.onSessionEnded()
        writes.clear()

        assertEquals(Action.SKIPPED, sync.onHostNightMode(true).action)
        sync.onAdapterReady(hostNight = true)
        sync.onPhoneSessionStarted(hostNight = true)

        assertEquals(listOf(true, true), writes)
    }

    @Test
    fun `session end keeps the host state and forgets everything sent`() {
        sync.onAdapterReady(hostNight = true)
        sync.onPhoneSessionStarted(hostNight = true)

        sync.onSessionEnded()

        val s = sync.snapshot
        assertEquals(true, s.hostNight)
        assertFalse(s.adapterReady)
        assertFalse(s.phoneSessionLive)
        assertNull(s.lastSent)
        assertFalse(s.lastSentReachedPhone)
    }

    @Test
    fun `a phone already streaming when the adapter reports ready is treated as reached`() {
        sync.onPhoneSessionStarted(hostNight = false)
        writes.clear()

        sync.onAdapterReady(hostNight = false)

        assertTrue(sync.snapshot.lastSentReachedPhone)
        assertEquals(Action.SKIPPED, sync.onHostNightMode(false).action)
        assertEquals(listOf(false), writes)
    }
}
