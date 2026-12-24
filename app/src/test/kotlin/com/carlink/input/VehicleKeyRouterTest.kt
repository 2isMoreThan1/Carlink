package com.carlink.input

import android.view.KeyEvent
import com.carlink.phone.CallDirection
import com.carlink.phone.CallState
import com.carlink.phone.CallStateTracker
import com.carlink.protocol.CommandMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The steering-wheel policy, exercised against every scenario in the validation plan that
 * does not need a vehicle.
 *
 * These are the tests that stand in for on-vehicle voice- and call-control verification:
 * the hardware half (does the key reach the app at all) cannot be simulated, but everything
 * downstream of "a key arrived" is decided here and is fully covered.
 */
class VehicleKeyRouterTest {
    private var now = 10_000L
    private val router = VehicleKeyRouter { now }

    private fun ctx(
        projecting: Boolean = true,
        state: CallState = CallState.IDLE,
        direction: CallDirection = CallDirection.UNKNOWN,
    ) = VehicleKeyRouter.Context(
        projectionActive = projecting,
        call = CallStateTracker.Snapshot(state, direction, now, CallStateTracker.Source.CALL_STATUS),
    )

    private fun down(
        keyCode: Int,
        context: VehicleKeyRouter.Context,
        repeat: Int = 0,
    ) = router.route(keyCode, SteeringWheelKeyMapper.map(keyCode, isDown = true), repeat, context)

    private fun up(
        keyCode: Int,
        context: VehicleKeyRouter.Context,
    ) = router.route(keyCode, SteeringWheelKeyMapper.map(keyCode, isDown = false), 0, context)

    private fun forwarded(decision: VehicleKeyRouter.KeyDecision): CommandMapping? =
        (decision as? VehicleKeyRouter.KeyDecision.Forward)?.command

    // ============================================================ no projection session

    @Test
    fun `with no session the vehicle keeps every one of its keys`() {
        // Requirement: normal vehicle behaviour must be untouched when Carlink is not
        // projecting. Consuming a key here would break mute and the native assistant
        // prompt for a command that the adapter would discard anyway.
        val c = ctx(projecting = false)
        listOf(
            KeyEvent.KEYCODE_VOICE_ASSIST,
            KeyEvent.KEYCODE_ENDCALL,
            KeyEvent.KEYCODE_CALL,
            KeyEvent.KEYCODE_HEADSETHOOK,
        ).forEach { key ->
            val d = down(key, c)
            assertTrue("$key should pass through", d is VehicleKeyRouter.KeyDecision.PassThrough)
            assertFalse("$key must not be consumed", d.consumesKey)
        }
    }

    @Test
    fun `a key-up passes through when its key-down did`() {
        // Rule 3: a vehicle gesture that saw its down must also see its up, or the head
        // unit's own state machine wedges half-pressed.
        val c = ctx(projecting = false)
        down(KeyEvent.KEYCODE_ENDCALL, c)
        assertFalse(up(KeyEvent.KEYCODE_ENDCALL, c).consumesKey)
    }

    // ============================================================ voice button

    @Test
    fun `voice press opens Siri and release closes it`() {
        val c = ctx()
        assertEquals(CommandMapping.SIRI, forwarded(down(KeyEvent.KEYCODE_VOICE_ASSIST, c)))
        assertEquals(CommandMapping.SIRI_BUTTON_UP, forwarded(up(KeyEvent.KEYCODE_VOICE_ASSIST, c)))
    }

    @Test
    fun `holding the voice button does not re-open Siri on every repeat tick`() {
        val c = ctx()
        assertEquals(CommandMapping.SIRI, forwarded(down(KeyEvent.KEYCODE_VOICE_ASSIST, c)))
        repeat(5) { i ->
            val d = down(KeyEvent.KEYCODE_VOICE_ASSIST, c, repeat = i + 1)
            assertTrue(d is VehicleKeyRouter.KeyDecision.Swallow)
            assertTrue(d.consumesKey)
        }
        // The hold still releases correctly — this is what makes a long press behave as
        // push-to-talk without the app timing the press itself.
        assertEquals(CommandMapping.SIRI_BUTTON_UP, forwarded(up(KeyEvent.KEYCODE_VOICE_ASSIST, c)))
    }

    @Test
    fun `a second press without an intervening release does not nest a Siri session`() {
        val c = ctx()
        down(KeyEvent.KEYCODE_VOICE_ASSIST, c)
        val second = down(KeyEvent.KEYCODE_VOICE_ASSIST, c)
        assertTrue(second is VehicleKeyRouter.KeyDecision.Swallow)
    }

    @Test
    fun `the release is still sent when the session dies mid-hold`() {
        // CarPlay leaves Siri listening until SiriButtonUp arrives. Dropping the release
        // because projection went away would leave the mic and assistant focus held on
        // the phone until the user intervened.
        down(KeyEvent.KEYCODE_VOICE_ASSIST, ctx())
        val release = up(KeyEvent.KEYCODE_VOICE_ASSIST, ctx(projecting = false))
        assertEquals(CommandMapping.SIRI_BUTTON_UP, forwarded(release))
    }

    @Test
    fun `a voice release with no open session is not forwarded`() {
        val d = up(KeyEvent.KEYCODE_VOICE_ASSIST, ctx())
        assertFalse(d is VehicleKeyRouter.KeyDecision.Forward)
    }

    // ============================================================ end-call button

    @Test
    fun `end-call with no call leaves the vehicle's mute alone`() {
        // The headline bug: this key used to be consumed unconditionally, so pressing it
        // outside a call both muted nothing and sent a meaningless hang-up.
        val d = down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.IDLE))
        assertTrue(d is VehicleKeyRouter.KeyDecision.PassThrough)
        assertFalse(d.consumesKey)
    }

    @Test
    fun `end-call rejects an incoming call`() {
        val d = down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.RINGING, direction = CallDirection.INCOMING))
        assertEquals(CommandMapping.PHONE_HANG_UP, forwarded(d))
        assertTrue(d.reason.contains("reject", ignoreCase = true))
    }

    @Test
    fun `end-call hangs up an active call`() {
        val d = down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.ACTIVE))
        assertEquals(CommandMapping.PHONE_HANG_UP, forwarded(d))
    }

    @Test
    fun `end-call cancels an outgoing call that has not been answered`() {
        val d = down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.DIALING, direction = CallDirection.OUTGOING))
        assertEquals(CommandMapping.PHONE_HANG_UP, forwarded(d))
    }

    @Test
    fun `end-call does not chase a call that is already tearing down`() {
        // A second hang-up during teardown could land on whatever call the phone starts
        // next; passing through restores mute, which is the harmless option.
        val d = down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.DISCONNECTING))
        assertTrue(d is VehicleKeyRouter.KeyDecision.PassThrough)
    }

    @Test
    fun `a call that ended remotely before the press is treated as no call`() {
        val d = down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.IDLE))
        assertFalse(d.consumesKey)
    }

    // ============================================================ answer / hook

    @Test
    fun `call key answers a ringing call`() {
        val d = down(KeyEvent.KEYCODE_CALL, ctx(state = CallState.RINGING, direction = CallDirection.INCOMING))
        assertEquals(CommandMapping.PHONE_ANSWER, forwarded(d))
    }

    @Test
    fun `call key with nothing ringing is left to the vehicle`() {
        assertFalse(down(KeyEvent.KEYCODE_CALL, ctx(state = CallState.IDLE)).consumesKey)
    }

    @Test
    fun `with no call information no call key is guessed at`() {
        // UNKNOWN means this session never reported call state. Requirement: do not guess,
        // keep the existing vehicle behaviour. Every call key passes through unconsumed.
        listOf(KeyEvent.KEYCODE_CALL, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_ENDCALL).forEach { key ->
            val d = down(key, ctx(state = CallState.UNKNOWN))
            assertTrue("$key should pass through", d is VehicleKeyRouter.KeyDecision.PassThrough)
            assertFalse("$key must not be consumed", d.consumesKey)
            assertFalse("$key key-up must mirror the pass-through", up(key, ctx(state = CallState.UNKNOWN)).consumesKey)
        }
    }

    @Test
    fun `hook key answers when ringing and hangs up when connected`() {
        assertEquals(
            CommandMapping.PHONE_ANSWER,
            forwarded(down(KeyEvent.KEYCODE_HEADSETHOOK, ctx(state = CallState.RINGING))),
        )
        now += VehicleKeyRouter.CALL_DEBOUNCE_MS
        assertEquals(
            CommandMapping.PHONE_HANG_UP,
            forwarded(down(KeyEvent.KEYCODE_HEADSETHOOK, ctx(state = CallState.ACTIVE))),
        )
    }

    @Test
    fun `hook key with no call is left to the MediaSession play-pause route`() {
        assertFalse(down(KeyEvent.KEYCODE_HEADSETHOOK, ctx(state = CallState.IDLE)).consumesKey)
    }

    @Test
    fun `a hook press seen by both the window and the media session is decided the same way twice`() {
        // A key the focused window passes through falls back to the media session, which
        // routes it again. Only a forwarded command may arm the debounce, or the second look
        // would swallow the vehicle's own play/pause.
        val idle = ctx(state = CallState.IDLE)
        repeat(2) {
            assertTrue(down(KeyEvent.KEYCODE_HEADSETHOOK, idle) is VehicleKeyRouter.KeyDecision.PassThrough)
        }
        repeat(2) {
            assertTrue(up(KeyEvent.KEYCODE_HEADSETHOOK, idle) is VehicleKeyRouter.KeyDecision.PassThrough)
        }

        assertEquals(
            CommandMapping.PHONE_HANG_UP,
            forwarded(down(KeyEvent.KEYCODE_HEADSETHOOK, ctx(state = CallState.ACTIVE))),
        )
    }

    // ============================================================ debounce

    @Test
    fun `a bouncing switch produces one hang-up, not two`() {
        val c = ctx(state = CallState.ACTIVE)
        assertEquals(CommandMapping.PHONE_HANG_UP, forwarded(down(KeyEvent.KEYCODE_ENDCALL, c)))
        now += 50
        val second = down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.ACTIVE))
        assertTrue(second is VehicleKeyRouter.KeyDecision.Swallow)
        assertTrue(second.consumesKey)
    }

    @Test
    fun `a deliberate second press after the debounce window gets through`() {
        // Reject one call, then answer the next: both must work.
        down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.RINGING, direction = CallDirection.INCOMING))
        now += VehicleKeyRouter.CALL_DEBOUNCE_MS + 1
        assertEquals(
            CommandMapping.PHONE_ANSWER,
            forwarded(down(KeyEvent.KEYCODE_CALL, ctx(state = CallState.RINGING))),
        )
    }

    @Test
    fun `the voice button is not subject to the call debounce`() {
        // Two unrelated controls sharing one debounce clock would make a hang-up
        // silently eat the Siri press that follows it.
        down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.ACTIVE))
        now += 50
        assertEquals(CommandMapping.SIRI, forwarded(down(KeyEvent.KEYCODE_VOICE_ASSIST, ctx())))
    }

    // ============================================================ session teardown

    @Test
    fun `reset clears a Siri hold interrupted by an unplug`() {
        // Without this the next press after reconnect is swallowed as "already open" and
        // the voice button looks dead until the app is restarted.
        down(KeyEvent.KEYCODE_VOICE_ASSIST, ctx())
        assertTrue(router.isSiriPressed)
        router.reset()
        assertFalse(router.isSiriPressed)
        assertEquals(CommandMapping.SIRI, forwarded(down(KeyEvent.KEYCODE_VOICE_ASSIST, ctx())))
    }

    @Test
    fun `reset clears the debounce clock`() {
        down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.ACTIVE))
        router.reset()
        assertEquals(
            CommandMapping.PHONE_HANG_UP,
            forwarded(down(KeyEvent.KEYCODE_ENDCALL, ctx(state = CallState.ACTIVE))),
        )
    }

    // ============================================================ unmapped keys

    @Test
    fun `an unmapped key is never consumed`() {
        val d = router.route(KeyEvent.KEYCODE_VOLUME_UP, null, 0, ctx())
        assertTrue(d is VehicleKeyRouter.KeyDecision.PassThrough)
        assertFalse(d.consumesKey)
    }
}
