package com.carlink.voice

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * Factory for [CarlinkVoiceInteractionSession].
 *
 * Required by the framework: `VoiceInteractionServiceInfo` rejects any
 * `VoiceInteractionService` whose `<voice-interaction-service>` XML has no `sessionService`,
 * so this class exists to satisfy that contract and has no behaviour of its own.
 */
class CarlinkVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = CarlinkVoiceInteractionSession(this)
}
