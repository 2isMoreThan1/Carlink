package com.carlink.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The journal is one record per line and is parsed by eye and by grep. These tests pin the
 * escaping that keeps a value from breaking a record in two or forging a second one.
 */
class JournalFormatTest {
    @Test
    fun `plain values are written bare`() {
        assertEquals("STREAMING", JournalFormat.value("STREAMING"))
        assertEquals("42", JournalFormat.value(42))
        assertEquals("null", JournalFormat.value(null))
    }

    @Test
    fun `values with spaces or equals signs are quoted`() {
        assertEquals("\"no active session\"", JournalFormat.value("no active session"))
        assertEquals("\"a=b\"", JournalFormat.value("a=b"))
        assertEquals("\"\"", JournalFormat.value(""))
    }

    @Test
    fun `a newline cannot start a forged record`() {
        val out = JournalFormat.value("ok\nE ERROR forged_event")
        assertFalse(out.contains('\n'))
        assertTrue(out, out.contains("\\n"))
    }

    @Test
    fun `quotes, backslashes and tabs are escaped`() {
        assertEquals("\"say \\\"hi\\\"\"", JournalFormat.value("say \"hi\""))
        assertEquals("a\\\\b\\tc", JournalFormat.value("a\\b\tc"))
    }

    @Test
    fun `long values are clipped`() {
        val out = JournalFormat.value("x".repeat(2_000))
        assertTrue(out.length < 600)
        assertTrue(out.endsWith("…"))
    }

    @Test
    fun `values are redacted on the way in`() {
        assertEquals("XX:XX:XX:XX:EE:FF", JournalFormat.value("AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun `keys cannot contain separators`() {
        assertEquals("a_b_c", JournalFormat.token("a b=c"))
        assertEquals("_", JournalFormat.token(""))
        assertEquals("k=v n=\"two words\"", JournalFormat.fields(arrayOf("k" to "v", "n" to "two words")))
    }

    @Test
    fun `a throwable renders its class, message, top frame and causes`() {
        val t = IllegalStateException("outer", java.io.IOException("inner"))
        val out = JournalFormat.throwable(t)
        assertTrue(out, out.startsWith("err=java.lang.IllegalStateException msg=outer at="))
        assertTrue(out, out.contains(" cause=java.io.IOException:inner"))
    }

    @Test
    fun `a self-referencing cause chain terminates`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        val out = JournalFormat.throwable(a)
        assertTrue(out, out.split(" cause=").size <= 4)
    }
}
