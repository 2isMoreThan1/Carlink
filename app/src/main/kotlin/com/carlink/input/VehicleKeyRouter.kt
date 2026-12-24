package com.carlink.input

import com.carlink.phone.CallDirection
import com.carlink.phone.CallState
import com.carlink.phone.CallStateTracker
import com.carlink.protocol.CommandMapping

/**
 * Decides what a steering-wheel button press should do, given the live CarPlay session and
 * call state.
 *
 * All the policy that used to be implicit in the keycode table lives here, in one place, as
 * a pure function of (action, session state, call state, timing). That makes it unit
 * testable without a vehicle, which matters because none of the hardware behaviour can be
 * exercised in a build environment.
 *
 * ## The three rules the policy is built around
 *
 * 1. **Never break the vehicle when Carlink is not projecting.** Every decision path that
 *    does not have a live CarPlay session to act on returns [KeyDecision.PassThrough], so
 *    the head unit's own handling — mute, its native assistant prompt, whatever it is —
 *    is exactly what it was before this app existed. This is why the end-call button still
 *    mutes when there is no call: that is not a fallback, it is the required behaviour.
 *
 * 2. **One physical press produces one action.** Auto-repeat is swallowed, the key-up of a
 *    consumed key-down is swallowed, and a repeated press inside [CALL_DEBOUNCE_MS] is
 *    swallowed. A wheel button that bounces, or a head unit that delivers a press twice,
 *    must not hang up a call twice (the second hang-up would land on whatever call the
 *    phone started next).
 *
 * 3. **A key-up mirrors its key-down.** If the key-down was passed through to the system,
 *    the key-up must be too — otherwise a long-press gesture the vehicle owns (end-call
 *    held for mute-toggle on some GM wheels) would see its down but never its up, and the
 *    vehicle's state machine would wedge. [consumedDownKeys] exists solely for this.
 *
 * ## Deliberate short-press / long-press handling
 *
 * - **Voice:** not timed here at all. Down forwards `SIRI`, up forwards `SIRI_BUTTON_UP`,
 *   and CarPlay's own hold-to-talk semantics turn a short tap into a normal Siri session and
 *   a hold into push-to-talk. Timing the press locally would have to pick a threshold, and
 *   any threshold we picked would disagree with the phone's.
 * - **Call keys:** decided on key-down so the call ends the instant the driver presses,
 *   rather than after they let go. The consequence is that press *length* cannot change the
 *   meaning — which is correct, because the only reason to distinguish them would be to
 *   support the vehicle's long-press-to-mute, and that gesture is already fully preserved by
 *   rule 1 in the no-call case, where we never touch the key.
 *
 * ## Threading
 *
 * Single-threaded by construction: the only caller is `dispatchKeyEvent`, which runs on the
 * main thread. The mutable fields are plain, not atomic,
 * because introducing atomics would imply a concurrency contract that does not exist and
 * would not make the multi-field decisions atomic anyway.
 */
class VehicleKeyRouter(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * Everything outside the key event that the decision depends on.
     *
     * @param projectionActive true when a phone is actually projecting through the adapter.
     *   Not "the adapter is plugged in" — a command sent while no phone session exists is
     *   discarded by the adapter and the key would be stolen from the vehicle for nothing.
     * @param call the tracker's aged-out view; see [CallStateTracker.effectiveSnapshot].
     */
    data class Context(
        val projectionActive: Boolean,
        val call: CallStateTracker.Snapshot,
    )

    /**
     * What the caller should do. [consumesKey] tells `dispatchKeyEvent` whether to return
     * true (we handled it) or fall through to the system.
     */
    sealed interface KeyDecision {
        val reason: String
        val consumesKey: Boolean

        /** Send [command] to the adapter and consume the key. */
        data class Forward(
            val command: CommandMapping,
            override val reason: String,
        ) : KeyDecision {
            override val consumesKey: Boolean get() = true
        }

        /** Consume the key but send nothing (repeat suppression, key-up of a consumed down). */
        data class Swallow(
            override val reason: String,
        ) : KeyDecision {
            override val consumesKey: Boolean get() = true
        }

        /** Leave the key entirely to the system — the vehicle's own behaviour applies. */
        data class PassThrough(
            override val reason: String,
        ) : KeyDecision {
            override val consumesKey: Boolean get() = false
        }
    }

    /** Key codes whose key-down this router consumed, so the key-up can mirror it. */
    private val consumedDownKeys = mutableSetOf<Int>()

    /** True between a forwarded `SIRI` and its `SIRI_BUTTON_UP`. */
    private var siriSessionOpen = false

    /** Timestamp of the last forwarded call-control command, for [CALL_DEBOUNCE_MS]. */
    private var lastCallCommandAtMs = 0L

    /** True when a Siri press has been forwarded and not yet released. */
    val isSiriPressed: Boolean get() = siriSessionOpen

    /**
     * Route one key event.
     *
     * @param keyCode the `KeyEvent.KEYCODE_*` value, used only to pair a key-up with its
     *   key-down.
     * @param action the mapped intent, or null when this key is not ours.
     * @param repeatCount `KeyEvent.getRepeatCount()`; anything above zero is auto-repeat.
     */
    fun route(
        keyCode: Int,
        action: SteeringWheelKeyMapper.Action?,
        repeatCount: Int,
        context: Context,
    ): KeyDecision {
        if (action == null) return KeyDecision.PassThrough("key not mapped")

        if (action.isDown && repeatCount > 0) {
            // A held key auto-repeats at the system repeat rate. The initial down already
            // decided; re-deciding would re-send on every tick (voice would re-open Siri,
            // end-call would hang up repeatedly). Mirror the initial decision instead.
            return if (keyCode in consumedDownKeys) {
                KeyDecision.Swallow("auto-repeat of a consumed key-down")
            } else {
                KeyDecision.PassThrough("auto-repeat of a passed-through key-down")
            }
        }

        if (!action.isDown) return routeKeyUp(keyCode, action, context)

        val decision = decideKeyDown(action, context)
        if (decision.consumesKey) consumedDownKeys.add(keyCode) else consumedDownKeys.remove(keyCode)
        if (decision is KeyDecision.Forward) {
            if (decision.command == CommandMapping.SIRI) siriSessionOpen = true
            if (decision.command.isCallControl()) lastCallCommandAtMs = clock()
        }
        return decision
    }

    private fun routeKeyUp(
        keyCode: Int,
        action: SteeringWheelKeyMapper.Action,
        context: Context,
    ): KeyDecision {
        val downWasConsumed = consumedDownKeys.remove(keyCode)

        if (action is SteeringWheelKeyMapper.Action.VoiceAssist) {
            // The release must go out even if the session died between press and release:
            // CarPlay leaves Siri listening until SiriButtonUp arrives, and a Siri session
            // stuck open holds the microphone and the assistant audio focus.
            if (siriSessionOpen) {
                siriSessionOpen = false
                return KeyDecision.Forward(
                    CommandMapping.SIRI_BUTTON_UP,
                    "voice button released — closing Siri session",
                )
            }
            return if (downWasConsumed) {
                KeyDecision.Swallow("voice key-up with no open Siri session")
            } else {
                KeyDecision.PassThrough("voice key-down was not ours")
            }
        }

        // Call keys act on key-down. The key-up carries no additional intent; it only has to
        // agree with what the key-down did (rule 3).
        return if (downWasConsumed) {
            KeyDecision.Swallow("key-up of a consumed key-down")
        } else {
            KeyDecision.PassThrough("key-up of a passed-through key-down")
        }
    }

    private fun decideKeyDown(
        action: SteeringWheelKeyMapper.Action,
        context: Context,
    ): KeyDecision {
        if (!context.projectionActive) {
            return KeyDecision.PassThrough("no active CarPlay session")
        }

        return when (action) {
            is SteeringWheelKeyMapper.Action.VoiceAssist -> decideVoiceDown()
            is SteeringWheelKeyMapper.Action.CallAccept -> decideCallAccept(context)
            is SteeringWheelKeyMapper.Action.CallEnd -> decideCallEnd(context)
            is SteeringWheelKeyMapper.Action.CallHookToggle -> decideHookToggle(context)
        }
    }

    private fun decideVoiceDown(): KeyDecision =
        if (siriSessionOpen) {
            // Two downs without an intervening up means the up was lost (window focus
            // change during a hold, key-up delivered to another window). Re-sending SIRI
            // would nest a second session on the phone.
            KeyDecision.Swallow("Siri session already open")
        } else {
            KeyDecision.Forward(CommandMapping.SIRI, "voice button pressed with active session")
        }

    private fun decideCallAccept(context: Context): KeyDecision {
        debounced()?.let { return it }
        return when (context.call.state) {
            CallState.RINGING ->
                KeyDecision.Forward(CommandMapping.PHONE_ANSWER, "answering ringing CarPlay call")
            CallState.UNKNOWN ->
                // No call information on this session. Forwarding a hook switch would be a
                // guess made on the phone's behalf, and it would take the key away from the
                // vehicle; the caller records the condition instead.
                KeyDecision.PassThrough("call state unknown — not guessing, key left to the vehicle")
            else -> KeyDecision.PassThrough("no ringing call to answer (${context.call.state})")
        }
    }

    private fun decideCallEnd(context: Context): KeyDecision {
        debounced()?.let { return it }
        return when {
            context.call.state == CallState.RINGING && context.call.direction == CallDirection.INCOMING ->
                KeyDecision.Forward(CommandMapping.PHONE_HANG_UP, "rejecting incoming CarPlay call")

            context.call.state == CallState.RINGING ->
                // Ringing with an unknown direction still means "make it stop"; the adapter's
                // PhoneHungUp covers reject and end alike.
                KeyDecision.Forward(CommandMapping.PHONE_HANG_UP, "ending ringing CarPlay call")

            context.call.state == CallState.DIALING ->
                KeyDecision.Forward(CommandMapping.PHONE_HANG_UP, "cancelling outgoing CarPlay call")

            context.call.state == CallState.ACTIVE ->
                KeyDecision.Forward(CommandMapping.PHONE_HANG_UP, "hanging up active CarPlay call")

            context.call.state == CallState.DISCONNECTING ->
                // The phone is already tearing the call down. Forwarding another hang-up
                // could land on the next call; passing through restores the vehicle's mute,
                // which is the harmless option.
                KeyDecision.PassThrough("call already disconnecting")

            // CallState.IDLE and CallState.UNKNOWN. Requirement is explicit: with no call in
            // progress the button must keep doing what the vehicle makes it do (mute).
            else -> KeyDecision.PassThrough("no CarPlay call in progress (${context.call.state})")
        }
    }

    private fun decideHookToggle(context: Context): KeyDecision {
        debounced()?.let { return it }
        return when (context.call.state) {
            CallState.RINGING ->
                KeyDecision.Forward(CommandMapping.PHONE_ANSWER, "hook toggle answering ringing call")
            CallState.ACTIVE, CallState.DIALING ->
                KeyDecision.Forward(CommandMapping.PHONE_HANG_UP, "hook toggle ending call")
            CallState.UNKNOWN ->
                KeyDecision.PassThrough("call state unknown — not guessing, key left to the vehicle")
            // With no call, the hook key is a media play/pause on most head units and the
            // MediaSession route already owns that.
            else -> KeyDecision.PassThrough("no call for hook toggle (${context.call.state})")
        }
    }

    private fun debounced(): KeyDecision? {
        val since = clock() - lastCallCommandAtMs
        return if (lastCallCommandAtMs != 0L && since < CALL_DEBOUNCE_MS) {
            KeyDecision.Swallow("call command debounced (${since}ms since last)")
        } else {
            null
        }
    }

    /**
     * Forget all in-flight key state.
     *
     * Called when the CarPlay session ends. Without it, a Siri hold that was interrupted by
     * an unplug would leave [siriSessionOpen] true, and the next press after reconnect would
     * be swallowed as "already open".
     */
    fun reset() {
        consumedDownKeys.clear()
        siriSessionOpen = false
        lastCallCommandAtMs = 0L
    }

    companion object {
        /**
         * Minimum spacing between forwarded call-control commands.
         *
         * Covers physical switch bounce and head units that deliver one press as two events,
         * and is short enough that a deliberate second press (reject, then immediately
         * answer a second incoming call) still gets through.
         */
        const val CALL_DEBOUNCE_MS = 600L

        private fun CommandMapping.isCallControl(): Boolean =
            this == CommandMapping.PHONE_ANSWER ||
                this == CommandMapping.PHONE_HANG_UP ||
                this == CommandMapping.PHONE_HOOK_SWITCH
    }
}
