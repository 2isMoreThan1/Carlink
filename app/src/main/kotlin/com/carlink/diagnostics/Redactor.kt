package com.carlink.diagnostics

import java.security.MessageDigest

/**
 * Removes personal identifiers from diagnostic text before it reaches any sink another
 * person could read: logcat, the file logs, the diagnostic journal, the exported support
 * bundle, and Crashlytics.
 *
 * Coverage:
 *  - **Bluetooth MAC addresses** are masked to the platform's own convention,
 *    `XX:XX:XX:XX:ab:cd`. The last two octets survive so two lines about the same phone
 *    still correlate; the part that identifies the handset does not.
 *  - **Name-style values** (`name=`, `btName=`, `devName=`, `phoneName=`, `callName=`,
 *    `callNumber=`). The adapter reports the phone's user-assigned Bluetooth name, which is
 *    very often the owner's own name. The value is replaced up to the next `,` `;` `]` `)`
 *    or line end.
 *  - **Hardware serials** are never rendered raw in the first place: [fingerprint] turns
 *    them into a stable, non-reversible token that still answers "same device as last time?".
 *
 * This is a safety net for identifiers the protocol carries incidentally. It is not
 * permission to log more: call contents, contacts and numbers are never logged at all.
 */
object Redactor {
    const val FINGERPRINT_PREFIX = "sha:"
    private const val MAC_MASK = "XX:XX:XX:XX:"
    private val HEX = "0123456789abcdef".toCharArray()

    // Must start after a non-alphanumeric: in "btMac:AA:BB:…" the "ac" is hex too, and a
    // hex-only boundary would mask the wrong six groups and leave three octets readable.
    // "addr:AA:BB:…" is still caught. Over-matching a longer colon-hex run is harmless.
    private val MAC =
        Regex("(?<![0-9A-Za-z])(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f])")
    private val NAMED_VALUE =
        Regex("(?i)\\b(name|btName|devName|phoneName|callName|callNumber)=([^,;\\])\\n]*)")

    fun scrub(text: String): String {
        var out = text
        if (mayContainMac(out)) {
            out = MAC.replace(out) { m -> MAC_MASK + m.value.takeLast(5).replace('-', ':') }
        }
        if (out.contains("ame=", ignoreCase = true) || out.contains("umber=", ignoreCase = true)) {
            out = NAMED_VALUE.replace(out) { m -> "${m.groupValues[1]}=<redacted>" }
        }
        return out
    }

    /**
     * First 32 bits of SHA-256 over [value], hex encoded with [FINGERPRINT_PREFIX]. Enough to
     * tell two Auto Box units apart in a support bundle; not enough to recover the value.
     */
    fun fingerprint(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(FINGERPRINT_PREFIX.length + 8).append(FINGERPRINT_PREFIX)
        for (i in 0 until 4) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
        }
        return sb.toString()
    }

    // Cheap pre-check so the regex only runs on lines that could hold a MAC at all.
    private fun mayContainMac(s: String): Boolean {
        var separators = 0
        for (c in s) {
            if (c == ':' || c == '-') {
                separators++
                if (separators >= 5) return true
            }
        }
        return false
    }
}
