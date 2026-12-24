package com.carlink.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Behaviour of the call-state model that [com.carlink.input.VehicleKeyRouter] depends on.
 *
 * Pure JVM — no Android classes are touched, so these run without Robolectric. The clock is
 * injected so the ageing-out rule can be exercised without sleeping.
 */
class CallStateTrackerTest {
    private var now = 1_000L
    private val tracker = CallStateTracker { now }

    // ---------------------------------------------------------------- wire decoding

    @Test
    fun `wire values map to the documented states`() {
        assertEquals(CallState.IDLE, CallState.fromWireValue(0))
        assertEquals(CallState.DIALING, CallState.fromWireValue(1))
        assertEquals(CallState.RINGING, CallState.fromWireValue(2))
        assertEquals(CallState.ACTIVE, CallState.fromWireValue(3))
        assertEquals(CallState.DISCONNECTING, CallState.fromWireValue(4))
    }

    @Test
    fun `an unrecognised wire value degrades to UNKNOWN rather than a wrong state`() {
        // A firmware that adds a status must not be silently read as an existing one —
        // UNKNOWN routes to the phone's own hook-switch semantics, a wrong value would
        // hang up a live call.
        assertEquals(CallState.UNKNOWN, CallState.fromWireValue(7))
        assertEquals(CallState.UNKNOWN, CallState.fromWireValue(-1))
    }

    @Test
    fun `direction decodes and tolerates an absent field`() {
        assertEquals(CallDirection.INCOMING, CallDirection.fromWireValue(1))
        assertEquals(CallDirection.OUTGOING, CallDirection.fromWireValue(2))
        assertEquals(CallDirection.UNKNOWN, CallDirection.fromWireValue(null))
        assertEquals(CallDirection.UNKNOWN, CallDirection.fromWireValue(99))
    }

    // ---------------------------------------------------------------- CALL_STATUS feed

    @Test
    fun `starts with no knowledge, which is distinct from no call`() {
        assertEquals(CallState.UNKNOWN, tracker.snapshot.state)
    }

    @Test
    fun `an incoming call is recorded with its direction`() {
        val s = tracker.onCallStatus(rawStatus = 2, rawDirection = 1)
        assertNotNull(s)
        assertEquals(CallState.RINGING, tracker.snapshot.state)
        assertEquals(CallDirection.INCOMING, tracker.snapshot.direction)
        assertEquals(CallStateTracker.Source.CALL_STATUS, tracker.snapshot.source)
    }

    @Test
    fun `direction carries forward when a later frame omits it`() {
        // The CallStateEngine reports direction on the alerting frame and can drop it
        // afterwards. Losing it mid-call would turn "reject incoming" into a
        // direction-less hang-up.
        tracker.onCallStatus(rawStatus = 2, rawDirection = 1)
        tracker.onCallStatus(rawStatus = 3, rawDirection = null)
        assertEquals(CallState.ACTIVE, tracker.snapshot.state)
        assertEquals(CallDirection.INCOMING, tracker.snapshot.direction)
    }

    @Test
    fun `direction is dropped when the call goes idle`() {
        tracker.onCallStatus(rawStatus = 2, rawDirection = 1)
        tracker.onCallStatus(rawStatus = 0, rawDirection = null)
        assertEquals(CallState.IDLE, tracker.snapshot.state)
        assertEquals(CallDirection.UNKNOWN, tracker.snapshot.direction)
    }

    @Test
    fun `a repeated frame reports no change so callers only log transitions`() {
        assertNotNull(tracker.onCallStatus(rawStatus = 3, rawDirection = 2))
        assertNull(tracker.onCallStatus(rawStatus = 3, rawDirection = 2))
    }

    // ---------------------------------------------------------------- audio fallback

    @Test
    fun `call audio alone is enough to know a call is up`() {
        // Firmware that never emits CALL_STATUS still has to produce working call control.
        tracker.onCallAudioStarted()
        assertEquals(CallState.ACTIVE, tracker.snapshot.state)
        assertEquals(CallStateTracker.Source.AUDIO_COMMAND, tracker.snapshot.source)
    }

    @Test
    fun `the ring fallback does not overwrite richer CALL_STATUS knowledge`() {
        tracker.onCallStatus(rawStatus = 1, rawDirection = 2) // outgoing, dialing
        assertNull(tracker.onIncomingCallRing())
        assertEquals(CallState.DIALING, tracker.snapshot.state)
        assertEquals(CallDirection.OUTGOING, tracker.snapshot.direction)
    }

    @Test
    fun `promoting to active over a ringing call keeps the known direction`() {
        tracker.onCallStatus(rawStatus = 2, rawDirection = 1)
        tracker.onCallAudioStarted()
        assertEquals(CallState.ACTIVE, tracker.snapshot.state)
        assertEquals(CallDirection.INCOMING, tracker.snapshot.direction)
    }

    @Test
    fun `call audio stopping clears the call even though CALL_STATUS owns the state`() {
        // Deliberate asymmetry: a missed "call ended" is the failure that wedges the
        // end-call button into stealing the vehicle's mute forever.
        tracker.onCallStatus(rawStatus = 3, rawDirection = 1)
        tracker.onCallAudioStopped()
        assertEquals(CallState.IDLE, tracker.snapshot.state)
        assertEquals(CallDirection.UNKNOWN, tracker.snapshot.direction)
    }

    // ---------------------------------------------------------------- wedge guard

    @Test
    fun `a stuck ringing state ages out to UNKNOWN`() {
        tracker.onCallStatus(rawStatus = 2, rawDirection = 1)
        now += CallStateTracker.TRANSIENT_STATE_MAX_AGE_MS + 1
        assertEquals(CallState.UNKNOWN, tracker.effectiveSnapshot().state)
        assertEquals(CallDirection.UNKNOWN, tracker.effectiveSnapshot().direction)
    }

    @Test
    fun `a ringing state inside the window is still honoured`() {
        tracker.onCallStatus(rawStatus = 2, rawDirection = 1)
        now += CallStateTracker.TRANSIENT_STATE_MAX_AGE_MS - 1
        assertEquals(CallState.RINGING, tracker.effectiveSnapshot().state)
    }

    @Test
    fun `a long call never ages out`() {
        // Calls legitimately run for hours; ACTIVE is exempt from the wedge guard.
        tracker.onCallStatus(rawStatus = 3, rawDirection = 1)
        now += CallStateTracker.TRANSIENT_STATE_MAX_AGE_MS * 100
        assertEquals(CallState.ACTIVE, tracker.effectiveSnapshot().state)
    }

    @Test
    fun `ageing out does not mutate the recorded state`() {
        // effectiveSnapshot() is a read-time view. If it wrote back, a late-arriving
        // "call answered" frame would be interpreted against a state it never saw.
        tracker.onCallStatus(rawStatus = 2, rawDirection = 1)
        now += CallStateTracker.TRANSIENT_STATE_MAX_AGE_MS + 1
        tracker.effectiveSnapshot()
        assertEquals(CallState.RINGING, tracker.snapshot.state)
    }

    // ---------------------------------------------------------------- session teardown

    @Test
    fun `reset forgets a call that did not survive its session`() {
        tracker.onCallStatus(rawStatus = 3, rawDirection = 1)
        tracker.reset()
        assertEquals(CallState.UNKNOWN, tracker.snapshot.state)
        assertEquals(CallDirection.UNKNOWN, tracker.snapshot.direction)
    }
}
