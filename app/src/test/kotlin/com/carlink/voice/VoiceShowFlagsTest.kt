package com.carlink.voice

import android.service.voice.VoiceInteractionSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The show-flags decode is what separates "the steering-wheel key opened this session"
 * from "the system-bar microphone did" in the journal.
 */
class VoiceShowFlagsTest {
    @Test
    fun `a wheel-originated session is push-to-talk`() {
        val flags = VoiceInteractionSession.SHOW_SOURCE_PUSH_TO_TALK
        assertTrue(VoiceShowFlags.isPushToTalk(flags))
        assertEquals("push-to-talk", VoiceShowFlags.source(flags))
        assertEquals("SOURCE_PUSH_TO_TALK", VoiceShowFlags.describe(flags))
    }

    @Test
    fun `the system-bar microphone is not push-to-talk`() {
        val flags = VoiceInteractionSession.SHOW_SOURCE_AUTOMOTIVE_SYSTEM_UI or VoiceInteractionSession.SHOW_WITH_ASSIST
        assertFalse(VoiceShowFlags.isPushToTalk(flags))
        assertEquals("system-ui", VoiceShowFlags.source(flags))
        assertEquals("WITH_ASSIST|SOURCE_AUTOMOTIVE_SYSTEM_UI", VoiceShowFlags.describe(flags))
    }

    @Test
    fun `unknown bits are shown rather than dropped`() {
        assertEquals("0x10000", VoiceShowFlags.describe(0x10000))
        assertEquals("none", VoiceShowFlags.describe(0))
        assertEquals("unspecified", VoiceShowFlags.source(0))
    }
}
