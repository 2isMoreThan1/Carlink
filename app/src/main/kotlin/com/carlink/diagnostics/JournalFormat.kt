package com.carlink.diagnostics

/**
 * Text encoding of a diagnostic journal record. Free of Android types so the escaping
 * rules, which stop a hostile or torn value from forging a second record, are unit tested.
 *
 * A record is one line:
 * ```
 * <local time> +<elapsedRealtime ms> <session id> <pid>/<thread> <I|W|E> <CHANNEL> <event> k=v k="v w" …
 * ```
 * Values pass through [Redactor.scrub]; newlines, tabs, quotes and backslashes are escaped;
 * values containing spaces or `=` are quoted.
 */
object JournalFormat {
    private const val MAX_VALUE_CHARS = 512
    private const val MAX_CAUSES = 3

    fun token(raw: String): String =
        buildString(raw.length) {
            for (c in raw) append(if (c.isWhitespace() || c == '=') '_' else c)
        }.ifEmpty { "_" }

    fun fields(fields: Array<out Pair<String, Any?>>): String =
        fields.joinToString(" ") { (k, v) -> "${token(k)}=${value(v)}" }

    fun value(raw: Any?): String {
        val scrubbed = Redactor.scrub(raw?.toString() ?: "null")
        val clipped =
            if (scrubbed.length > MAX_VALUE_CHARS) scrubbed.take(MAX_VALUE_CHARS) + "…" else scrubbed
        var needsQuotes = clipped.isEmpty()
        val escaped =
            buildString(clipped.length + 8) {
                for (c in clipped) {
                    when (c) {
                        '\n' -> append("\\n")
                        '\r' -> append("\\r")
                        '\t' -> append("\\t")
                        '"' -> {
                            append("\\\"")
                            needsQuotes = true
                        }
                        '\\' -> append("\\\\")
                        ' ', '=' -> {
                            append(c)
                            needsQuotes = true
                        }
                        else -> append(c)
                    }
                }
            }
        return if (needsQuotes) "\"$escaped\"" else escaped
    }

    /** `err=<class> msg=<message> at=<Class.method:line> cause=<class>:<message> …` */
    fun throwable(t: Throwable): String =
        buildString {
            append("err=").append(t.javaClass.name)
            t.message?.let { append(" msg=").append(value(it)) }
            t.stackTrace.firstOrNull()?.let { frame ->
                append(" at=").append(frame.className.substringAfterLast('.'))
                append('.').append(frame.methodName).append(':').append(frame.lineNumber)
            }
            var cause = t.cause
            var depth = 0
            while (cause != null && cause !== t && depth < MAX_CAUSES) {
                append(" cause=").append(cause.javaClass.name)
                cause.message?.let { append(':').append(value(it)) }
                cause = cause.cause
                depth++
            }
        }
}
