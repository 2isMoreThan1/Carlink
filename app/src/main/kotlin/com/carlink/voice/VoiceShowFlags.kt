package com.carlink.voice

import android.service.voice.VoiceInteractionSession

/**
 * Decodes the `showFlags` a [VoiceInteractionSession] is opened with.
 *
 * The source bit is the reliable answer to "who opened this session". On AAOS the
 * steering-wheel voice key reaches an assistant through
 * `CarInputService.launchDefaultVoiceAssistantHandler()` →
 * `AssistUtils.showSessionForActiveService(args, SHOW_SOURCE_PUSH_TO_TALK, …)`, so a
 * wheel-originated session carries [VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK]; the
 * system-bar microphone uses [VoiceInteractionSession.SHOW_SOURCE_AUTOMOTIVE_SYSTEM_UI].
 * The flag does not encode press duration: AOSP sets it for short and long presses alike.
 */
object VoiceShowFlags {
    private val NAMES =
        listOf(
            VoiceInteractionSession.SHOW_WITH_ASSIST to "WITH_ASSIST",
            VoiceInteractionSession.SHOW_WITH_SCREENSHOT to "WITH_SCREENSHOT",
            VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE to "SOURCE_ASSIST_GESTURE",
            VoiceInteractionSession.SHOW_SOURCE_APPLICATION to "SOURCE_APPLICATION",
            VoiceInteractionSession.SHOW_SOURCE_ACTIVITY to "SOURCE_ACTIVITY",
            VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK to "SOURCE_PUSH_TO_TALK",
            VoiceInteractionSession.SHOW_SOURCE_NOTIFICATION to "SOURCE_NOTIFICATION",
            VoiceInteractionSession.SHOW_SOURCE_AUTOMOTIVE_SYSTEM_UI to "SOURCE_AUTOMOTIVE_SYSTEM_UI",
        )

    fun isPushToTalk(flags: Int): Boolean = flags and VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK != 0

    fun describe(flags: Int): String {
        val names = NAMES.filter { (bit, _) -> flags and bit != 0 }.map { it.second }
        val known = NAMES.fold(0) { acc, (bit, _) -> acc or bit }
        val unknown = flags and known.inv()
        val parts = if (unknown != 0) names + "0x${unknown.toString(16)}" else names
        return if (parts.isEmpty()) "none" else parts.joinToString("|")
    }

    /** Short label for the entry point, used in journal records and the Siri request source. */
    fun source(flags: Int): String =
        when {
            isPushToTalk(flags) -> "push-to-talk"
            flags and VoiceInteractionSession.SHOW_SOURCE_AUTOMOTIVE_SYSTEM_UI != 0 -> "system-ui"
            flags and VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE != 0 -> "assist-gesture"
            flags and VoiceInteractionSession.SHOW_SOURCE_APPLICATION != 0 -> "application"
            flags and VoiceInteractionSession.SHOW_SOURCE_ACTIVITY != 0 -> "activity"
            flags and VoiceInteractionSession.SHOW_SOURCE_NOTIFICATION != 0 -> "notification"
            else -> "unspecified"
        }
}
