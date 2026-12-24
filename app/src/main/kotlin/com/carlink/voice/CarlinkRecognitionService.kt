package com.carlink.voice

import android.speech.RecognitionService
import com.carlink.logging.Logger
import com.carlink.logging.logWarn

/**
 * Stub speech recogniser.
 *
 * `VoiceInteractionServiceInfo` refuses to parse a `VoiceInteractionService` whose
 * `<voice-interaction-service>` XML omits `recognitionService`, so one must exist for
 * [CarlinkVoiceInteractionService] to be selectable as the assistant at all.
 *
 * Carlink does no recognition of its own — speech goes to the iPhone over the adapter's
 * microphone path and Siri interprets it there. Every callback therefore reports an error
 * rather than silently returning empty results, so a caller that somehow routes a real
 * recognition request here gets a definite failure instead of hanging.
 *
 * Declaring this does **not** make Carlink the system speech recogniser: that is
 * `Settings.Secure.voice_recognition_service`, a separate setting this app never touches.
 */
class CarlinkRecognitionService : RecognitionService() {
    override fun onStartListening(
        recognizerIntent: android.content.Intent?,
        listener: Callback?,
    ) {
        logWarn(
            "[VOICE] Speech recognition requested from Carlink — not supported; " +
                "recognition happens on the phone inside the Siri session.",
            tag = Logger.Tags.PHONE,
        )
        listener?.error(android.speech.SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) = Unit
}
