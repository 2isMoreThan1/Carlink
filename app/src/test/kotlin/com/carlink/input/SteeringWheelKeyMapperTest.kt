package com.carlink.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keycode-to-intent mapping.
 *
 * `KeyEvent.KEYCODE_*` are compile-time integer constants, so this needs no Android runtime.
 */
class SteeringWheelKeyMapperTest {
    @Test
    fun `both assistant keycodes map to the voice button`() {
        // Which of the two a GM wheel emits is undocumented; both are covered on purpose.
        assertEquals(
            SteeringWheelKeyMapper.Action.VoiceAssist(isDown = true),
            SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_VOICE_ASSIST, isDown = true),
        )
        assertEquals(
            SteeringWheelKeyMapper.Action.VoiceAssist(isDown = true),
            SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_ASSIST, isDown = true),
        )
    }

    @Test
    fun `press direction is preserved rather than collapsed`() {
        // The voice button is genuinely press-and-hold sensitive; discarding the up edge
        // would leave Siri listening forever.
        val up = SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_VOICE_ASSIST, isDown = false)
        assertEquals(SteeringWheelKeyMapper.Action.VoiceAssist(isDown = false), up)
        assertFalse(up!!.isDown)
    }

    @Test
    fun `call keys map to their distinct intents`() {
        assertEquals(
            SteeringWheelKeyMapper.Action.CallEnd(isDown = true),
            SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_ENDCALL, isDown = true),
        )
        assertEquals(
            SteeringWheelKeyMapper.Action.CallAccept(isDown = true),
            SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_CALL, isDown = true),
        )
        assertEquals(
            SteeringWheelKeyMapper.Action.CallHookToggle(isDown = true),
            SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_HEADSETHOOK, isDown = true),
        )
    }

    @Test
    fun `volume keys are left to the vehicle`() {
        // CarAudioService owns vehicle volume and the adapter protocol has no volume
        // command; claiming these would desynchronise the head unit's volume UI.
        assertNull(SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_VOLUME_UP, isDown = true))
        assertNull(SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_VOLUME_DOWN, isDown = true))
        assertNull(SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_VOLUME_MUTE, isDown = true))
    }

    @Test
    fun `media transport keys are left to the MediaSession route`() {
        // Mapping them here as well would forward every press twice on a head unit that
        // both dispatches the key and routes it to the session — a visible double-skip.
        assertNull(SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_MEDIA_NEXT, isDown = true))
        assertNull(SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_MEDIA_PREVIOUS, isDown = true))
        assertNull(SteeringWheelKeyMapper.map(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, isDown = true))
    }

    @Test
    fun `handlesKey agrees with map for both directions`() {
        assertTrue(SteeringWheelKeyMapper.handlesKey(KeyEvent.KEYCODE_ENDCALL))
        assertFalse(SteeringWheelKeyMapper.handlesKey(KeyEvent.KEYCODE_VOLUME_UP))
    }
}
