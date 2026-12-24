package com.carlink.diagnostics

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Layer 2 of the diagnostics stack: a persistent, bounded, crash-tolerant event journal.
 *
 * Crashlytics only uploads what is attached to a crash or a recorded non-fatal, and only on
 * a later launch that has network (see [CrashReporter]). The questions this app has to
 * answer — did the attach intent arrive, was permission already held, did the voice session
 * open, which key reached the window — are not exceptions, and the head unit is frequently
 * offline. Every such decision is therefore also written here, in app-private storage, where
 * it survives process death, radio restarts and reboots and can be exported as a bundle.
 *
 *  - **Never blocks the caller.** [record] formats the line, mirrors it to logcat (layer 1),
 *    adds it as a Crashlytics breadcrumb (layer 3 context) and hands it to one writer thread
 *    through a bounded queue. A full queue drops and counts; it never waits.
 *  - **Bounded.** [SEGMENTS] files of at most [SEGMENT_MAX_BYTES]; the oldest is deleted on
 *    rotation.
 *  - **Torn-write tolerant.** Records are single lines. On open, a segment whose last byte is
 *    not a newline (power cut mid-write) gets one appended, so a torn fragment stays one
 *    garbled line instead of merging into the next record.
 *  - **Durable where it matters.** Batches containing WARN/ERROR, lifecycle or diagnostic
 *    records are `fsync`ed; routine batches at most every [SYNC_INTERVAL_MS].
 *  - **Clean vs. unclean shutdown.** [STATE_FILE] holds this session's id and
 *    `RUNNING`/`CLEAN`/`CRASHED`. The previous session's final state is read back before it
 *    is overwritten ([previousSession]), which separates an unexplained death (low-memory
 *    kill, radio power cut) from a normal exit or a crash.
 *  - **Independent of Firebase.** Behaves identically when Firebase is absent or broken.
 */
object DiagnosticJournal {
    enum class Channel(
        val logTag: String,
    ) {
        LIFECYCLE("CL.LIFECYCLE"),
        FIREBASE("CL.FIREBASE"),
        USB("CL.USB"),
        USB_AUTH("CL.USB_AUTH"),
        ADAPTER("CL.ADAPTER"),
        SESSION("CL.SESSION"),
        INPUT("CL.INPUT"),
        VOICE("CL.VOICE"),
        CALL("CL.CALL"),
        AUDIO("CL.AUDIO"),
        THEME("CL.THEME"),
        ERROR("CL.ERROR"),
        DIAG("CL.DIAG"),
    }

    enum class Severity(
        val code: Char,
        val logPriority: Int,
    ) {
        INFO('I', Log.INFO),
        WARN('W', Log.WARN),
        ERROR('E', Log.ERROR),
    }

    /** What the previous process left behind, read before this session overwrote it. */
    data class PreviousSession(
        val sessionId: String?,
        /** `RUNNING` means that process died without recording a clean shutdown or a crash. */
        val finalState: String?,
        val reason: String?,
        val lastRecord: String?,
        val armedTestCrash: String?,
    )

    private const val TAG = "CL.JOURNAL"
    private const val WRITER_THREAD = "carlink-diag-journal"
    private const val DIR_NAME = "diagnostics"
    private const val STATE_FILE = "session.state"
    private const val SEGMENTS = 4
    private const val SEGMENT_MAX_BYTES = 256L * 1024
    private const val QUEUE_CAPACITY = 4096
    private const val MAX_BATCH = 256
    private const val SYNC_INTERVAL_MS = 30_000L
    private const val REOPEN_INTERVAL_MS = 30_000L
    private const val TAIL_READ_BYTES = 4096

    private sealed interface Op

    private class Entry(
        val wallMs: Long,
        val elapsedMs: Long,
        val thread: String,
        val severity: Severity,
        val channel: Channel,
        val text: String,
    ) : Op

    private class StateUpdate(
        val values: Map<String, String?>,
    ) : Op

    private class Barrier(
        val latch: CountDownLatch,
    ) : Op

    private val queue = LinkedBlockingQueue<Op>(QUEUE_CAPACITY)
    private val started = AtomicBoolean(false)
    private val dropped = AtomicInteger(0)
    private val boundaries = AtomicInteger(0)

    @Volatile
    private var directory: File? = null

    @Volatile
    var previousSession: PreviousSession? = null
        private set

    @Volatile
    var launchCount: Int = 0
        private set

    @Volatile
    var bootCount: Int = -1
        private set

    /** Non-null when the journal could not open its files; records then reach logcat only. */
    @Volatile
    var openError: String? = null
        private set

    // Confined to the writer thread.
    private var stream: FileOutputStream? = null
    private var writer: BufferedWriter? = null
    private var segmentBytes = 0L
    private var lastSyncElapsed = 0L
    private var lastReopenElapsed = Long.MIN_VALUE / 2
    private val state = LinkedHashMap<String, String>()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    /**
     * Start the writer thread. [onOpened] runs on that thread once the previous session's
     * state has been read (or reading it failed), before any queued record is written.
     */
    fun initialize(
        context: Context,
        onOpened: (PreviousSession?) -> Unit,
    ) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({ writerLoop(app, onOpened) }, WRITER_THREAD).apply {
            isDaemon = true
            start()
        }
    }

    fun record(
        channel: Channel,
        event: String,
        vararg fields: Pair<String, Any?>,
    ) = emit(Severity.INFO, channel, event, fields, null)

    fun warn(
        channel: Channel,
        event: String,
        vararg fields: Pair<String, Any?>,
    ) = emit(Severity.WARN, channel, event, fields, null)

    fun error(
        channel: Channel,
        event: String,
        throwable: Throwable?,
        vararg fields: Pair<String, Any?>,
    ) = emit(Severity.ERROR, channel, event, fields, throwable)

    /** The process is doing real work again after a clean-shutdown record (activity re-created). */
    fun markActive(reason: String) = offerState(mapOf("state" to "RUNNING", "reason" to reason))

    fun markCleanShutdown(reason: String) {
        record(Channel.LIFECYCLE, "clean_shutdown", "reason" to reason)
        offerState(mapOf("state" to "CLEAN", "reason" to reason))
    }

    fun markCrashed(throwable: Throwable) = offerState(mapOf("state" to "CRASHED", "reason" to throwable.javaClass.name))

    /** Remember a forced test crash so the next launch can confirm it restarted after it. */
    fun armTestCrash(proofId: String) = offerState(mapOf("armedTestCrash" to proofId))

    /** Numbered marker separating one reproduction attempt from the next in an export. */
    fun markBoundary(label: String): Int {
        val n = boundaries.incrementAndGet()
        warn(Channel.DIAG, "repro_boundary", "n" to n, "label" to label)
        return n
    }

    /**
     * Wait until everything queued so far is on disk and synced. Returns false on timeout,
     * before [initialize], or when called from the writer thread itself.
     */
    fun flushBlocking(timeoutMs: Long): Boolean {
        if (!started.get() || Thread.currentThread().name == WRITER_THREAD) return false
        val latch = CountDownLatch(1)
        if (!queue.offer(Barrier(latch))) return false
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** Journal segments, oldest first. */
    fun segmentFiles(): List<File> {
        val dir = directory ?: return emptyList()
        return (SEGMENTS - 1 downTo 0).map { segment(dir, it) }.filter { it.isFile }
    }

    /** Last [maxLines] records across the two newest segments. Does file I/O: call off the main thread. */
    fun tail(maxLines: Int): List<String> {
        flushBlocking(500)
        val lines = ArrayDeque<String>(maxLines)
        for (f in segmentFiles().takeLast(2)) {
            try {
                f.forEachLine(Charsets.UTF_8) { line ->
                    if (lines.size == maxLines) lines.removeFirst()
                    lines.addLast(line)
                }
            } catch (e: IOException) {
                lines.addLast("<unreadable ${f.name}: ${e.message}>")
            }
        }
        return lines.toList()
    }

    private fun emit(
        severity: Severity,
        channel: Channel,
        event: String,
        fields: Array<out Pair<String, Any?>>,
        throwable: Throwable?,
    ) {
        val text =
            buildString {
                append(JournalFormat.token(event))
                if (fields.isNotEmpty()) append(' ').append(JournalFormat.fields(fields))
                if (throwable != null) append(' ').append(JournalFormat.throwable(throwable))
            }
        val thread = Thread.currentThread().name
        Log.println(severity.logPriority, channel.logTag, "$text sid=${DiagnosticSession.id} thr=$thread")
        CrashReporter.breadcrumb("[${channel.name}] $text")
        val entry = Entry(System.currentTimeMillis(), SystemClock.elapsedRealtime(), thread, severity, channel, text)
        if (!queue.offer(entry)) dropped.incrementAndGet()
    }

    private fun offerState(values: Map<String, String?>) {
        if (!queue.offer(StateUpdate(values))) dropped.incrementAndGet()
    }

    // ---- writer thread ---------------------------------------------------------------

    private fun writerLoop(
        app: Context,
        onOpened: (PreviousSession?) -> Unit,
    ) {
        try {
            open(app)
        } catch (e: IOException) {
            openError = "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "Diagnostic journal unavailable; records reach logcat only", e)
        } catch (e: SecurityException) {
            openError = "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "Diagnostic journal unavailable; records reach logcat only", e)
        }
        try {
            onOpened(previousSession)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Journal open callback failed", e)
        }
        val batch = ArrayList<Op>(MAX_BATCH)
        while (true) {
            try {
                batch.add(queue.take())
            } catch (_: InterruptedException) {
                return
            }
            queue.drainTo(batch, MAX_BATCH - 1)
            process(batch)
            batch.clear()
        }
    }

    private fun process(batch: List<Op>) {
        val latches = ArrayList<CountDownLatch>(1)
        try {
            var important = false
            val lost = dropped.getAndSet(0)
            if (lost > 0) {
                writeLine(internalLine("journal_overflow dropped=$lost"))
                important = true
            }
            for (op in batch) {
                when (op) {
                    is Entry -> {
                        writeLine(format(op))
                        if (op.severity != Severity.INFO || op.channel == Channel.LIFECYCLE || op.channel == Channel.DIAG) {
                            important = true
                        }
                    }
                    is StateUpdate -> applyState(op.values)
                    is Barrier -> {
                        latches.add(op.latch)
                        important = true
                    }
                }
            }
            val syncDue = SystemClock.elapsedRealtime() - lastSyncElapsed >= SYNC_INTERVAL_MS
            flush(sync = important || syncDue)
        } catch (e: IOException) {
            Log.e(TAG, "Journal write failed; the file is reopened on a later batch", e)
            closeQuietly()
        } finally {
            latches.forEach { it.countDown() }
        }
    }

    private fun open(app: Context) {
        bootCount =
            try {
                Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
            } catch (_: RuntimeException) {
                -1
            }
        val dir = File(app.filesDir, DIR_NAME)
        directory = dir
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")

        val previous = readState(File(dir, STATE_FILE))
        launchCount = (previous["launches"]?.toIntOrNull() ?: 0) + 1
        previousSession =
            if (previous.isEmpty()) {
                null
            } else {
                PreviousSession(
                    sessionId = previous["session"],
                    finalState = previous["state"],
                    reason = previous["reason"],
                    lastRecord = readLastLine(segment(dir, 0)),
                    armedTestCrash = previous["armedTestCrash"],
                )
            }

        state.clear()
        state["session"] = DiagnosticSession.id
        state["state"] = "RUNNING"
        state["reason"] = "process start"
        state["started"] = timeFormat.format(Date(DiagnosticSession.processStartWallMs))
        state["boot"] = bootCount.toString()
        state["launches"] = launchCount.toString()
        writeState()
        openSegment(dir)
    }

    private fun writeLine(line: String) {
        if (writer != null && segmentBytes >= SEGMENT_MAX_BYTES) rotate()
        val w = writer ?: reopenIfDue() ?: return
        w.write(line)
        segmentBytes += line.length
    }

    private fun flush(sync: Boolean) {
        val w = writer ?: return
        w.flush()
        if (sync) {
            stream?.fd?.sync()
            lastSyncElapsed = SystemClock.elapsedRealtime()
        }
    }

    private fun rotate() {
        val dir = directory ?: return
        flush(sync = true)
        closeQuietly()
        segment(dir, SEGMENTS - 1).delete()
        for (i in SEGMENTS - 2 downTo 0) {
            val src = segment(dir, i)
            if (src.exists() && !src.renameTo(segment(dir, i + 1))) {
                Log.w(TAG, "Journal rotation could not rename ${src.name}")
            }
        }
        openSegment(dir)
    }

    private fun openSegment(dir: File) {
        val f = segment(dir, 0)
        repairTornTail(f)
        val s = FileOutputStream(f, true)
        stream = s
        writer = BufferedWriter(OutputStreamWriter(s, Charsets.UTF_8), 16 * 1024)
        segmentBytes = f.length()
    }

    private fun reopenIfDue(): BufferedWriter? {
        val dir = directory ?: return null
        val now = SystemClock.elapsedRealtime()
        if (now - lastReopenElapsed < REOPEN_INTERVAL_MS) return null
        lastReopenElapsed = now
        return try {
            if (!dir.isDirectory) dir.mkdirs()
            openSegment(dir)
            openError = null
            writer
        } catch (e: IOException) {
            openError = "${e.javaClass.simpleName}: ${e.message}"
            null
        }
    }

    private fun closeQuietly() {
        try {
            writer?.close()
        } catch (_: IOException) {
        }
        writer = null
        stream = null
    }

    private fun applyState(values: Map<String, String?>) {
        for ((k, v) in values) {
            if (v == null) state.remove(k) else state[k] = v.replace('\n', ' ')
        }
        writeState()
    }

    private fun writeState() {
        val dir = directory ?: return
        val tmp = File(dir, "$STATE_FILE.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                val body = state.entries.joinToString("\n", postfix = "\n") { "${it.key}=${it.value}" }
                out.write(body.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(File(dir, STATE_FILE))) Log.w(TAG, "Journal state rename failed")
        } catch (e: IOException) {
            Log.w(TAG, "Journal state write failed: ${e.message}")
        }
    }

    private fun readState(f: File): Map<String, String> {
        if (!f.isFile) return emptyMap()
        return try {
            f
                .readLines(Charsets.UTF_8)
                .mapNotNull { line ->
                    val i = line.indexOf('=')
                    if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
                }.toMap()
        } catch (_: IOException) {
            emptyMap()
        }
    }

    private fun readLastLine(f: File): String? {
        if (!f.isFile || f.length() == 0L) return null
        return try {
            RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                val n = minOf(len, TAIL_READ_BYTES.toLong()).toInt()
                val buf = ByteArray(n)
                raf.seek(len - n)
                raf.readFully(buf)
                String(buf, Charsets.UTF_8).trimEnd('\n').substringAfterLast('\n')
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun repairTornTail(f: File) {
        if (!f.isFile || f.length() == 0L) return
        RandomAccessFile(f, "rw").use { raf ->
            raf.seek(raf.length() - 1)
            if (raf.read() != '\n'.code) {
                raf.seek(raf.length())
                raf.write('\n'.code)
            }
        }
    }

    private fun format(e: Entry): String =
        buildString(e.text.length + 96) {
            append(timeFormat.format(Date(e.wallMs))).append(" +").append(e.elapsedMs).append(' ')
            append(DiagnosticSession.id).append(' ')
            append(DiagnosticSession.pid).append('/').append(JournalFormat.token(e.thread)).append(' ')
            append(e.severity.code).append(' ').append(e.channel.name).append(' ')
            append(e.text).append('\n')
        }

    private fun internalLine(text: String): String =
        format(Entry(System.currentTimeMillis(), SystemClock.elapsedRealtime(), WRITER_THREAD, Severity.WARN, Channel.DIAG, text))

    private fun segment(
        dir: File,
        index: Int,
    ): File = File(dir, "journal.$index.log")
}
