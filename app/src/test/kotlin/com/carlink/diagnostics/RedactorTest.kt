package com.carlink.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Everything written to logcat, the journal, the support bundle and Crashlytics passes
 * through [Redactor.scrub]. A miss here leaks a phone's identity into a report someone
 * else reads, so each identifier shape the protocol carries is pinned.
 */
class RedactorTest {
    @Test
    fun `a Bluetooth MAC keeps only its last two octets`() {
        assertEquals("addr=XX:XX:XX:XX:EE:FF", Redactor.scrub("addr=AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun `a MAC directly after a colon is still masked`() {
        val out = Redactor.scrub("btMac:AA:BB:CC:DD:EE:FF connected")
        assertTrue(out, out.contains("XX:XX:XX:XX:EE:FF"))
        assertFalse(out, out.contains("AA:BB"))
    }

    @Test
    fun `a dash separated MAC is masked in colon form`() {
        assertEquals("XX:XX:XX:XX:EE:FF", Redactor.scrub("AA-BB-CC-DD-EE-FF"))
    }

    @Test
    fun `phone and caller names are removed up to the next delimiter`() {
        assertEquals("btName=<redacted>, type=3", Redactor.scrub("btName=Test User's iPhone, type=3"))
        assertEquals("[callName=<redacted>]", Redactor.scrub("[callName=Example Caller]"))
        assertEquals("callNumber=<redacted>; dir=1", Redactor.scrub("callNumber=+12025550142; dir=1"))
    }

    @Test
    fun `ordinary diagnostic text is untouched`() {
        val text = "VID=0x1314 PID=0x1520 at 12:34:56.789 state=STREAMING"
        assertEquals(text, Redactor.scrub(text))
    }

    @Test
    fun `a fingerprint is stable, short, prefixed and does not contain the value`() {
        val a = Redactor.fingerprint("CPC200-0001")
        assertEquals(a, Redactor.fingerprint("CPC200-0001"))
        assertTrue(a.startsWith(Redactor.FINGERPRINT_PREFIX))
        assertEquals(Redactor.FINGERPRINT_PREFIX.length + 8, a.length)
        assertFalse(a.contains("CPC200"))
        assertNotEquals(a, Redactor.fingerprint("CPC200-0002"))
    }
}
