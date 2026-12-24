package com.carlink.input

import android.view.KeyEvent

/**
 * Translates Android [KeyEvent] key codes — steering-wheel controls and head-unit hard keys
 * — into the *intent* the driver expressed, with no knowledge of CarPlay, the adapter
 * protocol, or the current session.
 *
 * ## Why the split
 *
 * This used to emit [com.carlink.protocol.CommandMapping] values directly, which meant the
 * keycode table also owned the policy: `KEYCODE_ENDCALL` always became `PHONE_HANG_UP`, so
 * pressing it with no call in progress still stole the key from the vehicle's mute function
 * and forwarded a meaningless hang-up to the phone. Deciding *what to do* needs the CarPlay
 * session state and the call state, neither of which belongs in a keycode table. That policy
 * now lives in [VehicleKeyRouter]; this object answers only "which button is this".
 *
 * ## IMPORTANT — mapping a key does not mean the key arrives
 *
 * On AAOS several of these codes are claimed before any ordinary application sees them:
 *
 *  - Wheel keys reported by the Vehicle HAL (`HW_KEY_INPUT`) reach `CarInputService` first.
 *    It handles `KEYCODE_VOICE_ASSIST` and `KEYCODE_CALL` itself — projection key handler,
 *    then Bluetooth HFP voice recognition, then the selected `VoiceInteractionService` — and
 *    never injects them into the window pipeline. Only the keys it does inject can reach
 *    this app. So [VehicleKeyRouter] is not the voice path on AAOS;
 *    [com.carlink.voice.CarlinkVoiceInteractionService] is.
 *  - `KEYCODE_ASSIST` / `KEYCODE_VOICE_ASSIST` from an ordinary input device are taken by
 *    `PhoneWindowManager.interceptKeyBeforeDispatching` and `KEYCODE_ENDCALL` by
 *    `interceptKeyBeforeQueueing`; none of them is passed to a foreground window.
 *  - A GM vendor input layer may map the wheel's end-call key straight to mute, never
 *    entering the generic Android key pipeline at all.
 *  - Reliable interception is what `android.car.input.CarInputManager.requestInputEventCapture`
 *    exists for, and it requires `android.car.permission.CAR_MONITOR_INPUT`
 *    (`signature|privileged`), which this app cannot hold — it is not installed to
 *    `/system/priv-app/`.
 *
 * So the behaviour to expect is: these mappings fire on a head unit that dispatches the key
 * to the foreground window, and are silently inert on one that does not. The unmapped-key
 * log in [com.carlink.MainActivity.dispatchKeyEvent] is the diagnostic that tells the two
 * apart — it records every code that *does* reach this window.
 *
 * ## What is deliberately NOT mapped
 *
 * **Volume.** Vehicle volume is owned by AAOS `CarAudioService` and applied to the active
 * `AudioTrack` usage. Intercepting it here would fight the head unit's own volume handling
 * and desynchronise the vehicle's volume UI. The adapter protocol has no volume command.
 *
 * **Media transport.** Already covered by the MediaSession route, which works: AAOS
 * translates the wheel key into a `MediaController` transport command, which lands on
 * `UsbAdapterPlayer` and is forwarded by `MediaSessionManager` as PLAY/PAUSE/NEXT/PREV.
 * Mapping the raw keycodes too would create a SECOND route to the same commands — on a head
 * unit that both dispatches the key to the window and routes it to the media session, every
 * press would be forwarded twice. Harmless for play/pause, a visible double-skip for
 * next/previous. If a head unit is ever found that dispatches media keys to the window but
 * NOT to the session (symptom: wheel track-skip dead, and `KEYCODE_MEDIA_NEXT` visible in
 * the unmapped-key log), add them here — on that evidence, not on speculation.
 *
 * **Seek / scrub.** No protocol command exists; the phone owns playback position.
 */
object SteeringWheelKeyMapper {
    /**
     * The driver's intent, independent of session or call state.
     *
     * Press direction is preserved rather than collapsed because the voice button is
     * genuinely press/release-sensitive (CarPlay treats Siri as hold-to-talk) and because
     * the call keys need their key-up decision to mirror whatever their key-down decided —
     * see [VehicleKeyRouter].
     */
    sealed interface Action {
        /** True for the key-down half of a press. */
        val isDown: Boolean

        /**
         * Voice / Siri button.
         *
         * CarPlay opens the Siri session on `SiriButtonDown` and keeps it open until
         * `SiriButtonUp`. Emitting down on `ACTION_DOWN` and up on `ACTION_UP` is what makes
         * BOTH press styles behave like OEM CarPlay — a short tap yields a normal Siri
         * session, a long hold yields push-to-talk — without this layer needing to time the
         * press itself.
         */
        data class VoiceAssist(
            override val isDown: Boolean,
        ) : Action

        /** Answer / accept an incoming call (`KEYCODE_CALL`). */
        data class CallAccept(
            override val isDown: Boolean,
        ) : Action

        /** End an active call, or reject a ringing one (`KEYCODE_ENDCALL`). */
        data class CallEnd(
            override val isDown: Boolean,
        ) : Action

        /**
         * Single combined call key (`KEYCODE_HEADSETHOOK`) whose meaning depends on the
         * current call state — answer when ringing, hang up when connected.
         */
        data class CallHookToggle(
            override val isDown: Boolean,
        ) : Action
    }

    /**
     * Resolve [keyCode] to an [Action], or null when the key is not ours to interpret.
     *
     * @param keyCode one of the `KeyEvent.KEYCODE_*` constants.
     * @param isDown true for `ACTION_DOWN`, false for `ACTION_UP`.
     */
    fun map(
        keyCode: Int,
        isDown: Boolean,
    ): Action? =
        when (keyCode) {
            // KEYCODE_VOICE_ASSIST (231) is the dedicated automotive/steering-wheel voice
            // code; KEYCODE_ASSIST (219) is the generic assistant code some OEMs send
            // instead. Both are mapped because which one a GM wheel emits is not documented
            // and covering both costs nothing.
            KeyEvent.KEYCODE_VOICE_ASSIST,
            KeyEvent.KEYCODE_ASSIST,
            -> Action.VoiceAssist(isDown)

            KeyEvent.KEYCODE_ENDCALL -> Action.CallEnd(isDown)
            KeyEvent.KEYCODE_CALL -> Action.CallAccept(isDown)
            KeyEvent.KEYCODE_HEADSETHOOK -> Action.CallHookToggle(isDown)

            else -> null
        }

    /** True when [keyCode] is one this mapper interprets, regardless of press direction. */
    fun handlesKey(keyCode: Int): Boolean = map(keyCode, isDown = true) != null
}
