package com.carlink.voice

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.service.voice.VoiceInteractionSession
import android.view.View
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.diagnostics.LiveDiagnostics
import com.carlink.input.VoiceAssistBridge
import com.carlink.logging.Logger
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn

/**
 * The assistant session AAOS opens when the steering-wheel voice button is pressed and
 * Carlink is the selected digital assistant.
 *
 * All it does is forward a Siri tap to the live CarPlay session and close again — there is
 * no assistant UI, no speech recognition and no audio capture here. The microphone during a
 * Siri session is already owned by `MicrophoneCaptureManager`, started by the adapter's
 * inbound `AUDIO_SIRI_START`; opening a second capture path would fight it for the device.
 *
 * ## Short press versus long press
 *
 * This session cannot tell them apart, and does not try to. `CarInputService` reaches the
 * assistant through `AssistUtilsHelper.showPushToTalkSessionForActiveService()` on both
 * paths, which always passes [SHOW_SOURCE_PUSH_TO_TALK][VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK],
 * [EXTRA_CAR_PUSH_TO_TALK] = true and the trigger time — nothing about press duration.
 * A long press only reaches this session at all after `CarInputService` has offered it to
 * a projection handler and to Bluetooth voice recognition. Both styles are therefore
 * forwarded as the same Siri tap:
 *
 *  - The protocol models a physical button (`SiriButtonDown` / `SiriButtonUp`), and this
 *    entry point is a one-shot notification — the release edge is never delivered to us, so
 *    a genuine hold cannot be represented without inventing a timeout.
 *  - CarPlay's own tap behaviour already leaves Siri listening until the user finishes
 *    speaking, which is the behaviour a driver expects from either press style.
 *
 * ## Failure is reported, not hidden
 *
 * If no phone is projecting, [VoiceAssistBridge.requestSiri] returns false and the session
 * closes without doing anything. It deliberately does **not** fall back to launching another
 * assistant or show a "listening" affordance: pretending a voice session started when
 * nothing is connected is exactly the "simulate success inside the UI" failure mode.
 */
class CarlinkVoiceInteractionSession(
    context: Context,
) : VoiceInteractionSession(context) {
    /**
     * No assistant UI. Returning null keeps the session window empty so nothing is drawn
     * over the projected CarPlay surface during the hand-off.
     */
    override fun onCreateContentView(): View? = null

    override fun onShow(
        args: Bundle?,
        showFlags: Int,
    ) {
        super.onShow(args, showFlags)

        val source = VoiceShowFlags.source(showFlags)
        val keyLaunched = args?.getBoolean(EXTRA_CAR_PUSH_TO_TALK, false) ?: false
        val triggerMs = args?.getLong(EXTRA_TRIGGER_TIMESTAMP_PUSH_TO_TALK_MS, 0L) ?: 0L
        val latencyMs = if (triggerMs > 0) SystemClock.elapsedRealtime() - triggerMs else null
        val projectionActive = VoiceAssistBridge.isProjectionActive()
        logInfo(
            "[VOICE] Assistant session shown: source=$source flags=${VoiceShowFlags.describe(showFlags)} " +
                "keyLaunched=$keyLaunched latencyMs=$latencyMs projectionActive=$projectionActive",
            tag = Logger.Tags.PHONE,
        )

        val delivered = VoiceAssistBridge.requestSiri("assistant-$source")
        DiagnosticJournal.record(
            Channel.VOICE,
            "assistant_session_shown",
            "source" to source,
            "flags" to VoiceShowFlags.describe(showFlags),
            "keyLaunched" to keyLaunched,
            "latencyMs" to latencyMs,
            "argKeys" to args?.keySet()?.sorted()?.joinToString(","),
            "projectionActive" to projectionActive,
            "siriDelivered" to delivered,
        )
        LiveDiagnostics.lastVoiceSession = "source=$source projection=$projectionActive siriDelivered=$delivered"
        if (!delivered) {
            logWarn(
                "[VOICE] Siri not invoked — no active CarPlay session. The vehicle's voice " +
                    "button reached Carlink, but there was nothing to forward it to.",
                tag = Logger.Tags.PHONE,
            )
        }

        // Close immediately either way. Leaving the session up would keep the assistant
        // window in front of the projection surface with nothing in it.
        hide()
    }

    private companion object {
        /**
         * Show-argument keys set by `android.car.builtin.util.AssistUtilsHelper` (AAOS 13+).
         * They live in a module library this app does not link against, so the literals
         * are used directly.
         */
        const val EXTRA_CAR_PUSH_TO_TALK = "com.android.car.input.EXTRA_CAR_PUSH_TO_TALK"
        const val EXTRA_TRIGGER_TIMESTAMP_PUSH_TO_TALK_MS = "com.android.car.input.EXTRA_TRIGGER_TIMESTAMP_PUSH_TO_TALK_MS"
    }
}
