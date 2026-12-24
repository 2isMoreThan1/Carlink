package com.carlink.diagnostics

import android.content.Context
import com.carlink.diagnostics.DiagnosticJournal.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Builds the sanitized support bundle: the diagnostics snapshot followed by every journal
 * segment, oldest first, all redacted again on the way out. Written to app cache and handed
 * to the Storage Access Framework by the caller, so nothing leaves the app without an
 * explicit user choice of destination.
 */
object SupportBundle {
    private const val DIR = "support"

    suspend fun build(context: Context): File =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val dir = File(app.cacheDir, DIR)
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, fileName())
            write(app, file)
            file
        }

    /** Called off the main thread for both manual and automatic exports. */
    internal fun write(app: Context, file: File) {
        DiagnosticJournal.flushBlocking(1_000)
        file.bufferedWriter(Charsets.UTF_8).use { out ->
            out.write("Carlink support bundle — session ${DiagnosticSession.id}\n")
            out.write("Identifiers are redacted: MACs masked, names removed, serials fingerprinted.\n\n")
            out.write(DiagnosticsSnapshot.render(DiagnosticsSnapshot.collect(app)))
            for (segment in DiagnosticJournal.segmentFiles()) {
                out.write("== journal ${segment.name} (${segment.length()} bytes) ==\n")
                segment.forEachLine(Charsets.UTF_8) { line ->
                    out.write(Redactor.scrub(line))
                    out.write("\n")
                }
                out.write("\n")
            }
        }
        DiagnosticJournal.record(Channel.DIAG, "support_bundle_built", "bytes" to file.length())
    }

    fun fileName(): String = "carlink-support-${DiagnosticSession.id}.txt"
}
