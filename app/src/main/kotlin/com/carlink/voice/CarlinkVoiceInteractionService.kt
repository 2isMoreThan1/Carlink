package com.carlink.voice

import android.service.voice.VoiceInteractionService
import com.carlink.diagnostics.CrashReporter
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.logging.Logger
import com.carlink.logging.logInfo

/**
 * Makes Carlink selectable as the vehicle's digital assistant, so the steering-wheel voice
 * button can reach the active CarPlay session.
 *
 * ## Why this is the route that works on AAOS
 *
 * On Android Automotive the wheel's voice key does not travel the normal key pipeline.
 * `CarInputService` receives it straight from `InputHalService` and handles it itself
 * (AOSP `packages/services/Car/service/.../CarInputService.java`):
 *
 * ```
 * handleVoiceAssistKey(KeyEvent)
 *   ACTION_DOWN → dispatchProjectionKeyEvent(KEY_EVENT_VOICE_SEARCH_KEY_DOWN)
 *   long press  → dispatchProjectionKeyEvent(KEY_EVENT_VOICE_SEARCH_LONG_PRESS_KEY_DOWN)
 *               → launchBluetoothVoiceRecognition()
 *               → launchDefaultVoiceAssistantHandler()
 *   short press → dispatchProjectionKeyEvent(KEY_EVENT_VOICE_SEARCH_SHORT_PRESS_KEY_UP)
 *               → launchDefaultVoiceAssistantHandler()
 * ```
 *
 * The key is **never injected into the input pipeline**, so no amount of `dispatchKeyEvent`
 * handling in an activity can see it. Only two sinks exist:
 *
 *  - `dispatchProjectionKeyEvent(...)` — `CarProjectionManager.addKeyEventHandler`, which
 *    requires `android.car.permission.CAR_PROJECTION` (`signature|privileged`). That is the
 *    "active projection receiver" path, and an ordinary sideloaded APK cannot use it. See
 *    the platform-integration section of the input analysis document.
 *  - `launchDefaultVoiceAssistantHandler()` — which ends at
 *    `AssistUtils.showSessionForActiveService(args, SHOW_SOURCE_PUSH_TO_TALK, …)`, i.e. the
 *    `VoiceInteractionService` the user has selected as their assistant. **That is a
 *    documented, public, non-privileged Android API**, and it is the one this app can use.
 *
 * Note the ordering: projection is offered the event *before* Bluetooth voice recognition
 * and before the local assistant, which is why a privileged projection app (Android Auto)
 * gets push-to-talk and this app does not. AOSP's `launchBluetoothVoiceRecognition()` shows
 * nothing when no Bluetooth phone is connected — it returns false and falls through to the
 * assistant — so the reported "Connect a Phone to Use its Feature" message comes from vendor
 * code outside AOSP. Which component shows it, and on which press style, needs a device log.
 *
 * ## Inert until the user opts in
 *
 * Declaring this service does nothing on its own. It only makes Carlink appear in
 * *Settings → Apps → Default apps → Digital assistant app*. Until the user selects it,
 * `Settings.Secure.assistant` points elsewhere and none of this code runs. Choosing it
 * replaces the vehicle's current assistant for *all* voice-button presses, which is a real
 * trade — documented in the README rather than hidden behind a silent default.
 *
 * ## What it deliberately does not do
 *
 * No speech recognition, no UI, no audio capture of its own. The microphone during a Siri
 * session belongs to `MicrophoneCaptureManager`, driven by the adapter's `AUDIO_SIRI_START`
 * — this service only opens the session on the phone and gets out of the way.
 */
class CarlinkVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        logInfo(
            "[VOICE] VoiceInteractionService ready — Carlink is the selected assistant. " +
                "Steering-wheel voice presses will be offered to the CarPlay session.",
            tag = Logger.Tags.PHONE,
        )
        // The system binds this service only while Carlink is the selected assistant, so a
        // journal with no record of it proves the voice key cannot reach Carlink.
        DiagnosticJournal.record(Channel.VOICE, "assistant_service_ready")
        CrashReporter.setKey("selected_assistant", true)
    }

    override fun onShutdown() {
        logInfo("[VOICE] VoiceInteractionService shutting down", tag = Logger.Tags.PHONE)
        DiagnosticJournal.record(Channel.VOICE, "assistant_service_shutdown")
        CrashReporter.setKey("selected_assistant", false)
        super.onShutdown()
    }
}
