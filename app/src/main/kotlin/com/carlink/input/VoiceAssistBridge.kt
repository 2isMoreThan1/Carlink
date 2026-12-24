package com.carlink.input

import com.carlink.logging.Logger
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn

/**
 * Process-wide hand-off point between "something asked for the voice assistant" and "the
 * live CarPlay session forwards Siri to the phone".
 *
 * ## Why a bridge rather than a direct call
 *
 * Two unrelated entry points can ask for Siri, and neither can reach `CarlinkManager`
 * directly:
 *
 *  - [com.carlink.MainActivity.dispatchKeyEvent] — works only on head units that dispatch
 *    `KEYCODE_VOICE_ASSIST` to the foreground window. Stock AAOS does not. (That path does
 *    not go through here; it has real down/up edges and forwards them individually. It is
 *    listed because it is the other half of the same feature.)
 *  - [com.carlink.voice.CarlinkVoiceInteractionSession] — a system-bound service in no
 *    activity's scope. This is the path that actually fires on AAOS, because
 *    `CarInputService.launchDefaultVoiceAssistantHandler()` ends at `AssistUtils
 *    .showSessionForActiveService()`, i.e. the selected `VoiceInteractionService`.
 *
 * `CarlinkManager` is rebuilt on every display-mode change and released on activity
 * teardown, so the entry points cannot hold a reference to it. Registration is by identity
 * and [unregister] is a no-op when a newer manager has already taken over, which makes the
 * rebuild order (new manager registers, old manager releases) safe in either sequence.
 *
 * Mirrors the existing `NaviVideoSingleton` / `MediaSessionManager.instance()` convention in
 * this codebase rather than introducing a new one.
 */
object VoiceAssistBridge {
    /**
     * Implemented by the live session owner.
     *
     * @return true if the command actually reached the adapter. A false return is the
     *   honest answer "there is no session to talk to" and callers must surface it rather
     *   than reporting success.
     */
    interface SiriTrigger {
        /**
         * Fire a Siri button *tap* on the phone (press immediately followed by release).
         *
         * @param source short identifier of the entry point, for log triage only.
         */
        fun invokeSiriTap(source: String): Boolean

        /** True when a phone is projecting and commands will actually be delivered. */
        fun isProjectionActive(): Boolean
    }

    @Volatile
    private var trigger: SiriTrigger? = null

    fun register(newTrigger: SiriTrigger) {
        trigger = newTrigger
        logInfo("[VOICE] Siri trigger registered", tag = Logger.Tags.PHONE)
    }

    /** Clears [trigger] only if [oldTrigger] is still the registered one. */
    fun unregister(oldTrigger: SiriTrigger) {
        if (trigger === oldTrigger) {
            trigger = null
            logInfo("[VOICE] Siri trigger unregistered", tag = Logger.Tags.PHONE)
        }
    }

    /** True when a projection session is live and able to accept a Siri command. */
    fun isProjectionActive(): Boolean = trigger?.isProjectionActive() == true

    /**
     * Request Siri from [source].
     *
     * @return true only when the command was handed to the adapter. Returning false is
     *   meaningful: it means no CarPlay session exists, and the caller must not pretend the
     *   request succeeded.
     */
    fun requestSiri(source: String): Boolean {
        val t = trigger
        if (t == null) {
            logWarn("[VOICE] Siri requested by $source but no session owner is registered", tag = Logger.Tags.PHONE)
            return false
        }
        if (!t.isProjectionActive()) {
            logWarn("[VOICE] Siri requested by $source but no phone is projecting", tag = Logger.Tags.PHONE)
            return false
        }
        return t.invokeSiriTap(source)
    }
}
