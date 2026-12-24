package com.carlink.diagnostics

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant

/** Copies redacted support snapshots to the directory explicitly granted by the user. */
internal object UsbLogExport {
    data class State(val enabled: Boolean = false, val hasFolder: Boolean = false, val status: String = "")

    private const val PREFS = "usb_log_export"
    private const val FOLDER = "folder"
    private const val ENABLED = "enabled"
    private const val FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val state = MutableStateFlow(State())
    val settings = state.asStateFlow()

    fun initialize(context: Context) {
        val app = context.applicationContext
        val filter = IntentFilter(Intent.ACTION_MEDIA_MOUNTED).apply { addDataScheme("file") }
        try {
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = request(context)
            }, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: RuntimeException) {
            android.util.Log.w("CARLINK", "USB log mount notifications unavailable: ${e.javaClass.simpleName}")
        }
        request(app)
    }

    suspend fun selectFolder(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val selected = lock.withLock {
            try {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                context.contentResolver.takePersistableUriPermission(uri, FLAGS)
                prefs.edit().putString(FOLDER, uri.toString()).apply()
                state.value = State(prefs.getBoolean(ENABLED, false), true, "Folder saved")
                true
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                state.value = state.value.copy(status = "Android could not save access. Select a writable folder.")
                false
            }
        }
        if (selected && state.value.enabled) request(context)
    }

    suspend fun setEnabled(context: Context, enabled: Boolean) = withContext(Dispatchers.IO) {
        val saved = lock.withLock {
            try {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
                state.value = state.value.copy(enabled = enabled, status = "")
                true
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                state.value = state.value.copy(status = "Could not save the USB export setting.")
                false
            }
        }
        if (saved && enabled) request(context, capture = true)
    }

    fun request(context: Context, capture: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            lock.withLock {
                try {
                    export(app, capture)
                } catch (e: RuntimeException) {
                    // A vendor document provider can fail outside the documented SAF exceptions.
                    if (e is CancellationException) throw e
                    state.value = state.value.copy(status = "USB export unavailable. Logs are kept locally.")
                    android.util.Log.w("CARLINK", "USB log export unavailable: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun export(app: Context, capture: Boolean) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(ENABLED, false)
        val uri = prefs.getString(FOLDER, null)?.let(Uri::parse)
        if (!enabled || uri == null) {
            state.value = State(enabled, uri != null)
            return
        }
        val current = State(true, true)
        val pending = File(app.filesDir, "usb-log-pending.txt")
        val staging = File(app.filesDir, "usb-log-staging.txt")
        try {
            // Keep the last complete snapshot if making its replacement fails.
            if (capture) {
                SupportBundle.write(app, staging)
                Files.move(staging.toPath(), pending.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            if (!app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }) {
                state.value = current.copy(status = "Folder access has expired. Choose the folder again.")
                return
            }
            val folder = DocumentFile.fromTreeUri(app, uri)
            if (folder?.isDirectory != true || !folder.canWrite()) {
                state.value = current.copy(status = "Waiting for the selected folder. Logs are kept locally.")
                return
            }
            if (!pending.isFile) {
                state.value = current.copy(status = "Ready to copy logs")
                return
            }
            val stamp = Instant.ofEpochMilli(pending.lastModified()).toString().replace(':', '-')
            val name = "carlink-logs-$stamp.txt"
            copyPendingLog(app, folder, pending, name)
            pending.delete()
            state.value = current.copy(status = "Logs copied to the selected folder")
        } catch (e: IOException) {
            DiagnosticJournal.record(
                DiagnosticJournal.Channel.DIAG, "usb_log_copy_pending", "reason" to e.javaClass.simpleName,
            )
            state.value = current.copy(status = "Copy pending. Logs are kept locally.")
        } catch (_: SecurityException) {
            state.value = current.copy(status = "Folder unavailable. Logs are kept locally.")
        } catch (_: IllegalArgumentException) {
            state.value = current.copy(status = "Folder unavailable. Choose the folder again.")
        } finally {
            staging.delete()
        }
    }

    internal fun copyPendingLog(app: Context, folder: DocumentFile, pending: File, name: String) {
        val expected = pending.length()
        if (expected <= 0L) throw IOException("No snapshot to copy")
        // Retry the same staged document if the drive disappeared before the rename.
        val partialName = "$name.partial"
        val document = folder.findFile(partialName)?.takeIf { it.isFile }
            ?: folder.createFile("application/octet-stream", partialName)
            ?: throw IOException("Cannot create temporary USB log")
        var published = false
        try {
            val descriptor = app.contentResolver.openFileDescriptor(document.uri, "wt")
                ?: throw IOException("Cannot open temporary USB log")
            val copied = ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                val count = pending.inputStream().use { it.copyTo(output) }
                // Removable storage uses a regular file. Some providers return a pipe.
                if (OsConstants.S_ISREG(Os.fstat(output.fd).st_mode)) output.fd.sync()
                count
            }
            if (copied != expected || document.length() != expected) throw IOException("Incomplete USB log")
            if (!document.renameTo(name)) throw IOException("Cannot finalize USB log")
            published = true
        } catch (e: ErrnoException) {
            throw IOException("Cannot verify USB log destination", e)
        } finally {
            if (!published) runCatching { document.delete() }
        }
    }
}
