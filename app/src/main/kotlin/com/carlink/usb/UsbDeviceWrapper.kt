package com.carlink.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.carlink.diagnostics.CrashReporter
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.diagnostics.DiagnosticSession
import com.carlink.diagnostics.LiveDiagnostics
import com.carlink.logging.Logger
import com.carlink.logging.logDebug
import com.carlink.logging.logWarn
import com.carlink.protocol.KnownDevices
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

private const val ACTION_USB_PERMISSION = "com.carlink.USB_PERMISSION"
// Keep the callback and window-focus guard active while the user reads SystemUI's prompt.
// A USB detach ends the wait immediately, independent of this fallback timeout.
private const val USB_PERMISSION_RESPONSE_TIMEOUT_MS = 120_000L
private const val MAX_PAYLOAD_SIZE = 2 * 1024 * 1024 // 2MB — reject corrupted headers
// 15s chosen with headroom over the adapter's ~10s heartbeat window (see
// documents/reference/heartbeat_analysis.md). If no data arrives at all inside this window
// after loop start, the USB IN endpoint is assumed dead. Live validation 2026-04-20:
// timeout fired correctly at 07:29:26 after ~70s of post-handshake silence
// (logcat_20260420_063729_carlink.txt:15735); zero spurious 15s timeouts across 6 sessions.
private const val INITIAL_RESPONSE_TIMEOUT_MS = 15_000L

// Silence that counts as a dead adapter once data has flowed. Timed on a monotonic clock, not by
// counting failed reads: bulkTransfer returns -1 for transfer failures as well as for timeouts,
// and a failure can come back long before the read timeout.
private const val MID_SESSION_SILENCE_MS = 60_000L

// A -1 back sooner than this is a transfer failure rather than a read timeout.
private const val EARLY_READ_FAILURE_MS = 100L

// Pause after an early failure so a device that keeps failing cannot spin the read thread.
private const val EARLY_READ_FAILURE_BACKOFF_MS = 200L

/**
 * USB Device Wrapper for Carlinkit Adapter Communication.
 *
 * Provides a high-level interface for USB device operations including:
 * - Device discovery and permission handling
 * - Connection lifecycle management
 * - Bulk transfer operations for data exchange
 * - Interface claiming and endpoint configuration
 *
 * Thread model: the reading loop runs on one dedicated "USB-ReadLoop" daemon thread.
 * [write] can be called from several threads (heartbeat timer, mic capture, frame
 * interval, UI); the atomic counters in this file cover statistics only — the
 * underlying UsbDeviceConnection.bulkTransfer is NOT documented thread-safe on a
 * single endpoint. See AdapterDriver's class KDoc for the full threading contract
 * and why the current writer cadences make this safe in practice.
 *
 * Known failure modes worth documenting up-front:
 * - Header desync (on parse error or oversized header) has no scan-for-magic resync;
 *   recovery requires reconnect. See the reading-loop body for details.
 * - Chunk-buffer over-read in the non-video payload path: if a single USB transaction
 *   delivers more than one message's worth of bytes, the tail (containing the next
 *   header) can be lost. Latent — CPC200 bulk transfers align one-msg-per-transaction
 *   in practice.
 * - close() ↔ in-flight bulkTransfer race: close() calls stopReadingLoop().join(1000);
 *   if the read thread is blocked in bulkTransfer, join times out and teardown
 *   proceeds while the call is still mid-flight. Android unsticks pending transfers
 *   by returning -1 on endpoint close, so it survives.
 */
class UsbDeviceWrapper(
    private val context: Context,
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val logCallback: (String) -> Unit,
) {
    enum class OpenResult {
        OPENED,
        DETACHED,
        PERMISSION_REQUIRED,
        PERMISSION_NOT_GRANTED,
        FAILED,
    }

    private enum class PermissionAnswer {
        GRANTED,
        DENIED,
        DETACHED,
    }

    private var connection: UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null
    private var inEndpoint: UsbEndpoint? = null
    private var outEndpoint: UsbEndpoint? = null

    private val _isOpened = AtomicBoolean(false)
    private val _isReadingLoopActive = AtomicBoolean(false)

    // @Volatile guards visibility only. Read/write happens from startReadingLoop
    // (creator) and stopReadingLoop/close (joiner + nulling); mutual exclusion comes
    // from the CAS on _isReadingLoopActive in stopReadingLoop, not from volatility.
    @Volatile private var readLoopThread: Thread? = null

    val isOpened: Boolean get() = _isOpened.get()
    val isReadingLoopActive: Boolean get() = _isReadingLoopActive.get()

    val vendorId: Int get() = device.vendorId
    val productId: Int get() = device.productId
    val deviceName: String get() = device.deviceName

    // Performance tracking — atomic because write() is called from multiple threads
    // (heartbeat timer, mic capture timer, frame interval coroutine, UI thread).
    // NOTE: atomics cover STATS ONLY; the underlying bulkTransfer is not documented
    // thread-safe. See class KDoc and AdapterDriver's threading section for why
    // concurrent write() calls survive today.
    private val bytesSent = AtomicLong(0)
    private val bytesReceived = AtomicLong(0)
    private val sendCount = AtomicInteger(0)
    private val receiveCount = AtomicInteger(0)
    private val sendErrors = AtomicInteger(0)
    private val receiveErrors = AtomicInteger(0)
    private val headerParseErrors = AtomicInteger(0)

    /**
     * Check if we have permission to access the USB device.
     */
    fun hasPermission(): Boolean = usbManager.hasPermission(device)

    /** Descriptor snapshot in the fields Android keys its "always open" association on. */
    fun identity(): UsbDeviceIdentity = UsbDeviceIdentity.snapshot(device)

    /**
     * Request USB permission from the user.
     * This will show a system dialog asking the user to grant permission.
     *
     * ## Idempotency
     *
     * Serialized through [UsbAuthorization.permissionMutex] and re-checked under the lock.
     * Several call sites can race into a connect attempt — the Compose surface callback, a
     * USB attach broadcast, the reconnect backoff and the display-mode rebuild all reach
     * [openWithPermission] independently — and previously each one raised its own dialog.
     *
     * That is not merely untidy. SystemUI's `UsbPermissionActivity` saves the
     * "Always open Carlink when Auto Box is connected" tick only when the driver taps Allow
     * (`onConfirm()` on Android 13+; `onDestroy()` after the Allow tap on Android 12 and
     * earlier). A dialog closed any other way — dismissed, or finished by a
     * close-system-dialogs broadcast (it is `finishOnCloseSystemDialogs`) — saves nothing and
     * reports "denied" to its requester. Stacked dialogs put the prompt straight back up after
     * the driver answers it, and a dismissed duplicate reports "denied" to a caller whose
     * device is in fact permitted. One dialog at a time is therefore a correctness
     * requirement, not an optimisation.
     *
     * ## Prompt immediately
     *
     * The dialog goes up as soon as a connect attempt finds the device without permission.
     * Do not put a wait for a platform grant in front of it: on the vehicle, a build that
     * waited up to 8 s first saw the dialog close by itself and the connection loop.
     *
     * @param origin why the connect attempt started, for the journal.
     * @return the permission result, or null when the dialog timed out.
     */
    private suspend fun requestPermission(origin: String): PermissionAnswer? {
        if (usbManager.hasPermission(device)) {
            log("Permission already granted for ${device.deviceName}")
            return PermissionAnswer.GRANTED
        }

        return UsbAuthorization.permissionMutex.withLock {
            // Re-check under the lock: a concurrent caller may have just completed the
            // grant while this one was queued, in which case prompting again would put the
            // prompt straight back up for a device that is already permitted.
            if (usbManager.hasPermission(device)) {
                log("Permission granted by a concurrent request — not prompting again")
                return@withLock PermissionAnswer.GRANTED
            }

            if (!isStillAttached()) return@withLock PermissionAnswer.DETACHED

            val identity = UsbDeviceIdentity.snapshot(device)
            val handler = UsbPlatformInfo.fixedConnectionHandler(context)?.flattenToShortString() ?: "none"
            val summary =
                "origin=$origin handler=$handler launchedByAttach=${UsbAuthorization.wasLaunchedByAttachIntent} " +
                    "user=${DiagnosticSession.androidUserId}"
            log("Requesting USB permission for ${device.deviceName} (${identity.describe()}) $summary")
            LiveDiagnostics.lastPermissionRequest = "requested: $summary"
            DiagnosticJournal.warn(
                Channel.USB_AUTH,
                "permission_request",
                "origin" to origin,
                "device" to identity.describe(),
                "node" to device.deviceName,
                "handler" to handler,
                "launchedByAttach" to UsbAuthorization.wasLaunchedByAttachIntent,
                "user" to DiagnosticSession.androidUserId,
            )
            UsbAuthorization.onPermissionDialogShown(context, origin)
            var outcome = "cancelled"
            try {
                val reply = requestPermissionLocked()
                val answer = if (isStillAttached()) reply else PermissionAnswer.DETACHED
                outcome = when (answer) {
                    PermissionAnswer.GRANTED -> "granted"
                    PermissionAnswer.DENIED -> "denied"
                    PermissionAnswer.DETACHED -> "detached"
                    null -> "timed_out"
                }
                if (answer == null) log("USB permission request timed out")
                LiveDiagnostics.lastPermissionRequest = "$outcome ($summary)"
                CrashReporter.setKey("usb_permission_denied", answer == PermissionAnswer.DENIED)
                answer
            } finally {
                UsbAuthorization.onPermissionDialogClosed(outcome)
            }
        }
    }

    /** @return the dialog's answer, or null after [USB_PERMISSION_RESPONSE_TIMEOUT_MS]. */
    private suspend fun requestPermissionLocked(): PermissionAnswer? {
        val answer = CompletableDeferred<PermissionAnswer>()
        val requestId = UUID.randomUUID().toString()
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    when (intent.action) {
                        ACTION_USB_PERMISSION -> {
                            // Ignore a reply queued for an earlier request before it was cancelled.
                            if (intent.identifier != requestId) return
                            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                            answer.complete(if (granted) PermissionAnswer.GRANTED else PermissionAnswer.DENIED)
                        }

                        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                            val detached = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                            if (detached?.deviceName == device.deviceName) answer.complete(PermissionAnswer.DETACHED)
                        }
                    }
                }
            }
        // UsbManager fills in the device and grant fields when it sends the result.
        val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName).setIdentifier(requestId),
            mutableFlag or PendingIntent.FLAG_ONE_SHOT,
        )
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(ACTION_USB_PERMISSION).apply { addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            try {
                if (!isStillAttached()) return PermissionAnswer.DETACHED
                usbManager.requestPermission(device, pendingIntent)
                // The default-device handler can grant access after our request is sent
                // without answering the dialog callback. Observe that grant while waiting.
                return withTimeoutOrNull(USB_PERMISSION_RESPONSE_TIMEOUT_MS) {
                    var reply = withTimeoutOrNull(250L) { answer.await() }
                    while (reply == null && !usbManager.hasPermission(device)) {
                        reply = withTimeoutOrNull(250L) { answer.await() }
                    }
                    if (reply != PermissionAnswer.DETACHED && usbManager.hasPermission(device)) {
                        PermissionAnswer.GRANTED
                    } else {
                        reply
                    }
                }
            } finally {
                context.unregisterReceiver(receiver)
            }
        } finally {
            pendingIntent.cancel()
        }
    }

    /**
     * Open the USB device and claim the interface.
     *
     * @return true if device was opened successfully
     */
    fun open(): Boolean {
        if (_isOpened.get()) {
            log("Device already opened")
            return true
        }

        // Check permission
        if (!usbManager.hasPermission(device)) {
            log("No permission for device ${device.deviceName}")
            DiagnosticJournal.warn(Channel.USB, "open_failed", "stage" to "permission", "node" to device.deviceName)
            return false
        }

        // Open connection
        connection = usbManager.openDevice(device)
        if (connection == null) {
            log("Failed to open device connection")
            DiagnosticJournal.warn(Channel.USB, "open_failed", "stage" to "openDevice", "node" to device.deviceName)
            return false
        }

        // Find and claim the bulk transfer interface
        if (!claimBulkInterface()) {
            connection?.close()
            connection = null
            DiagnosticJournal.warn(Channel.USB, "open_failed", "stage" to "claimInterface", "node" to device.deviceName)
            return false
        }

        _isOpened.set(true)
        log("Device opened: VID=0x${vendorId.toString(16)} PID=0x${productId.toString(16)}")
        return true
    }

    /**
     * Request permission if needed and open the USB device.
     * This is a convenience suspend function that combines requestPermission() and open().
     *
     * @param origin why the connect attempt started, for the journal.
     * @return the outcome of the attempt to acquire permission and open the device.
     */
    suspend fun openWithPermission(
        origin: String = "connect",
        allowPrompt: Boolean = true,
    ): OpenResult {
        val alreadyPermitted = hasPermission()
        log(
            "[USB_AUTH] Pre-request permission state for ${device.deviceName}: " +
                "hasPermission=$alreadyPermitted " +
                "launchedByAttachIntent=${UsbAuthorization.wasLaunchedByAttachIntent} origin=$origin",
        )
        DiagnosticJournal.record(
            Channel.USB_AUTH,
            "pre_open_permission",
            "hasPermission" to alreadyPermitted,
            "origin" to origin,
            "launchedByAttach" to UsbAuthorization.wasLaunchedByAttachIntent,
            "node" to device.deviceName,
            "user" to DiagnosticSession.androidUserId,
        )
        if (!isStillAttached()) return OpenResult.DETACHED
        if (!alreadyPermitted) {
            if (!allowPrompt) return OpenResult.PERMISSION_REQUIRED
            when (requestPermission(origin)) {
                PermissionAnswer.GRANTED -> Unit
                PermissionAnswer.DETACHED -> return OpenResult.DETACHED
                PermissionAnswer.DENIED, null -> return OpenResult.PERMISSION_NOT_GRANTED
            }
        }
        return when {
            open() -> OpenResult.OPENED
            !isStillAttached() -> OpenResult.DETACHED
            !hasPermission() -> OpenResult.PERMISSION_NOT_GRANTED
            else -> OpenResult.FAILED
        }
    }

    /**
     * Close the USB device and release resources.
     */
    fun close() {
        stopReadingLoop()

        claimedInterface?.let { iface ->
            try {
                connection?.releaseInterface(iface)
            } catch (e: Exception) {
                log("Error releasing interface: ${e.message}")
            }
        }
        claimedInterface = null
        inEndpoint = null
        outEndpoint = null

        connection?.close()
        connection = null
        _isOpened.set(false)

        log(
            "Device closed (sent: ${sendCount.get()}/${bytesSent.get()} bytes, " +
                "received: ${receiveCount.get()}/${bytesReceived.get()} bytes)",
        )
    }

    private val writeMutex = Mutex()

    /**
     * Write data to the USB device sequentially.
     * Uses a Mutex to ensure thread-safety across concurrent callers.
     *
     * @param data Data to send
     * @param timeout Timeout in milliseconds
     * @return Number of bytes actually sent, or -1 on error
     */
    suspend fun write(
        data: ByteArray,
        timeout: Int = 1000,
    ): Int = writeMutex.withLock {
        val conn = connection
        if (conn == null) {
            log("Cannot write: device not open")
            return@withLock -1
        }

        val endpoint = outEndpoint
        if (endpoint == null) {
            log("Cannot write: no OUT endpoint")
            return@withLock -1
        }

        return@withLock try {
            val result = conn.bulkTransfer(endpoint, data, data.size, timeout)
            if (result >= 0) {
                bytesSent.addAndGet(result.toLong())
                sendCount.incrementAndGet()
            } else {
                sendErrors.incrementAndGet()
            }
            result
        } catch (e: Exception) {
            val n = sendErrors.incrementAndGet()
            log("Write error: ${e.message}")
            if (isJournalWorthy(n)) DiagnosticJournal.error(Channel.USB, "bulk_write_failed", e, "count" to n)
            CrashReporter.recordNonFatal("usb.bulk_write", e)
            -1
        }
    }

    /**
     * Read data from the USB device.
     *
     * @param buffer Buffer to receive data
     * @param timeout Timeout in milliseconds
     * @return Number of bytes read, or -1 on error/timeout
     */
    fun read(
        buffer: ByteArray,
        timeout: Int = 1000,
    ): Int {
        val conn =
            connection ?: run {
                log("Cannot read: device not open")
                return -1
            }

        val endpoint =
            inEndpoint ?: run {
                log("Cannot read: no IN endpoint")
                return -1
            }

        return try {
            val result = conn.bulkTransfer(endpoint, buffer, buffer.size, timeout)
            if (result >= 0) {
                bytesReceived.addAndGet(result.toLong())
                receiveCount.incrementAndGet()
            } else if (result != -1) {
                // -1 (a timeout or a failed transfer) is left to the read loop's silence tracking
                receiveErrors.incrementAndGet()
            }
            result
        } catch (e: Exception) {
            val n = receiveErrors.incrementAndGet()
            log("Read error: ${e.message}")
            if (isJournalWorthy(n)) DiagnosticJournal.error(Channel.USB, "bulk_read_failed", e, "count" to n)
            CrashReporter.recordNonFatal("usb.bulk_read", e)
            -1
        }
    }

    // First few occurrences of a repeating failure, then every hundredth.
    private fun isJournalWorthy(count: Int): Boolean = count <= 5 || count % 100 == 0

    /**
     * Callback interface for direct video data processing.
     * [DIRECT_HANDOFF]: Data is already read into a buffer by the read loop.
     * Processor receives the buffer directly — no callback, no copy.
     */
    interface VideoDataProcessor {
        /**
         * Process video data directly. Data is valid only for duration of this call.
         *
         * @param data Buffer containing video payload (including 20-byte video header)
         * @param dataLength Actual bytes read into data
         * @param sourcePtsMs Source presentation timestamp in milliseconds from video header
         */
        fun processVideoDirect(
            data: ByteArray,
            dataLength: Int,
            sourcePtsMs: Int,
        )
    }

    /**
     * Callback interface for reading loop events.
     */
    interface ReadingLoopCallback {
        fun onMessage(
            type: Int,
            data: ByteArray?,
            dataLength: Int,
        )

        fun onError(error: String)
    }

    /**
     * Start the continuous reading loop.
     *
     * @param callback Callback for received messages
     * @param timeout Read timeout in milliseconds
     * @param videoProcessor Optional processor for direct video data handling (bypasses message parsing)
     */
    fun startReadingLoop(
        callback: ReadingLoopCallback,
        timeout: Int = 30000,
        videoProcessor: VideoDataProcessor? = null,
    ) {
        if (_isReadingLoopActive.getAndSet(true)) {
            log("Reading loop already active")
            return
        }

        Thread {
            // Elevate thread priority: USB read feeds BOTH audio and video pipelines.
            // Must be >= video codec priority to prevent audio underruns from data starvation.
            // Using -10 (between URGENT_DISPLAY=-8 and URGENT_AUDIO=-19) to match
            // MediaCodec_loop priority (see documents/reference/gminfo/projection/cpc200_integration.md:110).
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY - 2)

            log("Reading loop started")
            val headerBuffer = ByteArray(16)

            // Pre-allocate video buffer to avoid per-frame allocation (reduces GC pressure at 60fps)
            // Initial size 256KB covers most frames; grows if needed (rare for 1080p H.264).
            // Growth is MONOTONIC (never shrinks); bounded by MAX_PAYLOAD_SIZE.
            var videoBuffer = ByteArray(256 * 1024)

            // Pre-allocate audio buffer to avoid per-packet allocation (~17 packets/sec).
            // Initial size 16KB covers typical 11532-byte audio payloads; grows if needed
            // (monotonic, bounded by MAX_PAYLOAD_SIZE).
            // REUSE CONTRACT: when AUDIO_DATA is delivered via callback.onMessage, the
            // returned payload is this same audioBuffer. Downstream consumers MUST copy
            // or fully consume bytes before the next AUDIO_DATA arrives on this thread.
            var audioBuffer = ByteArray(16 * 1024)

            // Pre-allocate chunk buffer for non-video message reads (audio, commands, etc.)
            val chunkBuffer = ByteArray(16384)

            // Timeout detection: two separate checks —
            // 1. Initial response: adapter MUST respond to Open within INITIAL_RESPONSE_TIMEOUT_MS.
            //    If no data arrives at all, the USB IN endpoint is dead (adapter can't write).
            // 2. Mid-session silence: if data was flowing and stops for MID_SESSION_SILENCE_MS,
            //    adapter disconnected/stalled.
            var hasReceivedData = false
            var lastDataElapsed = 0L
            val initialResponseDeadline = SystemClock.elapsedRealtime() + INITIAL_RESPONSE_TIMEOUT_MS

            try {
                while (_isReadingLoopActive.get() && _isOpened.get()) {
                    // Read header
                    val readStartElapsed = SystemClock.elapsedRealtime()
                    val headerResult = read(headerBuffer, timeout)
                    if (headerResult != 16) {
                        if (_isReadingLoopActive.get()) {
                            if (headerResult == -1) {
                                val now = SystemClock.elapsedRealtime()
                                if (!hasReceivedData) {
                                    // No data ever received — check initial response deadline
                                    if (now >= initialResponseDeadline) {
                                        log(
                                            "Adapter not responding: no data received within " +
                                                "${INITIAL_RESPONSE_TIMEOUT_MS / 1000}s of connection — " +
                                                "USB IN endpoint may be dead",
                                        )
                                        DiagnosticJournal.warn(Channel.ADAPTER, "no_initial_response", "afterMs" to INITIAL_RESPONSE_TIMEOUT_MS)
                                        callback.onError("USB read timeout — no initial response from adapter")
                                        break
                                    }
                                } else {
                                    // Was receiving data, now silent — adapter disconnected?
                                    val silentMs = now - lastDataElapsed
                                    if (silentMs >= MID_SESSION_SILENCE_MS) {
                                        log("Adapter silent: no data for ${silentMs / 1000}s after data was flowing")
                                        DiagnosticJournal.warn(Channel.ADAPTER, "adapter_silent", "silentMs" to silentMs)
                                        callback.onError("USB read timeout — adapter not responding")
                                        break
                                    }
                                }
                                if (now - readStartElapsed < EARLY_READ_FAILURE_MS) {
                                    if (!isStillAttached()) {
                                        log("Adapter left the USB bus — reads fail immediately")
                                        DiagnosticJournal.warn(Channel.ADAPTER, "read_device_gone", "hadData" to hasReceivedData)
                                        callback.onError("USB device detached")
                                        break
                                    }
                                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(EARLY_READ_FAILURE_BACKOFF_MS))
                                }
                                continue
                            }
                            log("Incomplete header read: $headerResult bytes")
                        }
                        continue
                    }

                    // Successful header read — restart the silence window
                    lastDataElapsed = SystemClock.elapsedRealtime()
                    hasReceivedData = true

                    // Parse header.
                    // DESYNC HAZARD: on failure we `continue`, which reads the next 16 bytes
                    // from wherever the stream currently is — no scan-for-magic resync is
                    // performed. If the stream is misaligned, every subsequent header parse
                    // will fail until the adapter reconnects. Acceptable today because the
                    // CPC200 aligns one-message-per-bulk-transaction in practice; if stream
                    // corruption becomes a real scenario, add PROTOCOL_MAGIC-byte search here.
                    val header =
                        try {
                            com.carlink.protocol.MessageParser
                                .parseHeader(headerBuffer)
                        } catch (e: com.carlink.protocol.HeaderParseException) {
                            val hex = headerBuffer.take(16).joinToString(" ") { "%02X".format(it) }
                            logWarn(
                                "Header parse error: ${e.message} raw=[$hex]",
                                tag = com.carlink.logging.Logger.Tags.PROTO_UNKNOWN,
                            )
                            val n = headerParseErrors.incrementAndGet()
                            if (isJournalWorthy(n)) {
                                DiagnosticJournal.warn(Channel.ADAPTER, "header_parse_error", "count" to n, "msg" to e.message)
                            }
                            if (n == 1) CrashReporter.recordNonFatal("protocol.header_parse", e)
                            continue
                        }

                    // Reject corrupted headers with implausible payload sizes.
                    // Same desync hazard as above — no attempt to drain the phantom payload.
                    if (header.length > MAX_PAYLOAD_SIZE) {
                        val hex = headerBuffer.take(16).joinToString(" ") { "%02X".format(it) }
                        logWarn(
                            "Corrupted header: length=${header.length} exceeds max raw=[$hex]",
                            tag = com.carlink.logging.Logger.Tags.PROTO_UNKNOWN,
                        )
                        continue
                    }

                    // Demux split for 0x06 (VIDEO_DATA) and 0x2C (NAVI_VIDEO_DATA / AltVideo):
                    //   0x06 → main IHU video pipeline (videoProcessor → H264Renderer → Surface).
                    //   0x2C → ClusterHomeDisplay forwarder (com.carlink.ipc.NaviVideoForwarder),
                    //          which strips the 20B video header and broadcasts H.264 Annex-B
                    //          payloads to bound consumer sinks over AIDL.
                    //
                    // Both paths share the chunked USB read into videoBuffer + the source-PTS
                    // extraction below; dispatch happens after totalRead == header.length.
                    //
                    // Previously both types OR'd into the same videoProcessor call — a latent
                    // bug: a 0x2C frame would stomp the main-video MediaCodec with nav-resolution
                    // SPS/PPS and stall the decoder. The split fixes that.
                    //
                    // 0x2C is only accepted when NaviVideoSingleton.enabled is true (debug build
                    // on AAOS emulator); on prod/non-emulator the adapter doesn't emit 0x2C
                    // anyway because MessageSerializer skips naviScreenInfo BoxSettings, and any
                    // unexpected 0x2C is drained via the non-video branch below.
                    //
                    // Gated on header.length > 0: zero-length video headers fall through to
                    // the non-video branch below where payload ends up null and callback.onMessage
                    // fires with dataLength=0 — this is the VideoStreamingSignal sentinel path
                    // consumed by MessageParser.kt (see the VideoStreamingSignal object for
                    // the synthetic-message contract).
                    val isMainVideo =
                        header.type == com.carlink.protocol.MessageType.VIDEO_DATA &&
                            videoProcessor != null
                    val isNaviVideo =
                        header.type == com.carlink.protocol.MessageType.NAVI_VIDEO_DATA &&
                            com.carlink.ipc.NaviVideoSingleton.enabled
                    if ((isMainVideo || isNaviVideo) && header.length > 0) {
                        val conn = connection
                        val endpoint = inEndpoint
                        if (conn != null && endpoint != null) {
                            try {
                                // Reuse pre-allocated buffer; grow only if needed (rare)
                                if (videoBuffer.size < header.length) {
                                    videoBuffer = ByteArray(maxOf(header.length, videoBuffer.size * 2))
                                }
                                var totalRead = 0
                                var readAttempts = 0
                                var lastChunkResult = 0

                                while (totalRead < header.length && _isReadingLoopActive.get()) {
                                    val remaining = header.length - totalRead
                                    val chunkSize = minOf(remaining, 16384)
                                    readAttempts++
                                    val chunkRead =
                                        conn.bulkTransfer(
                                            endpoint,
                                            videoBuffer,
                                            totalRead,
                                            chunkSize,
                                            timeout,
                                        )
                                    lastChunkResult = chunkRead
                                    if (chunkRead > 0) {
                                        totalRead += chunkRead
                                        bytesReceived.addAndGet(chunkRead.toLong())
                                        receiveCount.incrementAndGet()
                                    } else if (chunkRead <= 0) {
                                        logDebug(
                                            "[VIDEO_READ] Read failed: attempts=$readAttempts, " +
                                                "got=$totalRead/${header.length}, lastResult=$chunkRead",
                                            tag = Logger.Tags.VIDEO_USB,
                                        )
                                        break
                                    }
                                }

                                // Extract source PTS from video header (offset 12) if we have enough data
                                val sourcePts =
                                    if (totalRead >= 16) {
                                        extractPtsFromHeader(videoBuffer)
                                    } else {
                                        logDebug(
                                            "[VIDEO_READ] Incomplete read for PTS: got=$totalRead bytes, need>=16",
                                            tag = Logger.Tags.VIDEO_USB,
                                        )
                                        0
                                    }

                                if (totalRead == header.length) {
                                    if (isMainVideo) {
                                        videoProcessor.processVideoDirect(videoBuffer, totalRead, sourcePts)
                                    } else {
                                        // isNaviVideo — gate already enforced upstream.
                                        // Forwarder copies the Annex-B payload out before AIDL
                                        // broadcast, so the shared videoBuffer is safe to reuse
                                        // for the next read immediately.
                                        com.carlink.ipc.NaviVideoSingleton.forwarder
                                            .onUsbFrame(videoBuffer, totalRead)
                                    }
                                } else {
                                    logDebug(
                                        "[VIDEO_READ] Partial frame dropped: got=$totalRead/${header.length} " +
                                            "attempts=$readAttempts, lastResult=$lastChunkResult",
                                        tag = Logger.Tags.VIDEO_USB,
                                    )
                                }

                                // Notify callback that video data was received
                                callback.onMessage(header.type.id, null, 0)
                            } catch (e: Exception) {
                                log("Video processing error (non-fatal): ${e.message}")
                                val n = receiveErrors.incrementAndGet()
                                if (isJournalWorthy(n)) DiagnosticJournal.error(Channel.USB, "video_processing_failed", e, "count" to n)
                                CrashReporter.recordNonFatal("usb.video_processing", e)
                            }
                        }
                        continue
                    }

                    // Read payload for non-video messages (audio, commands, media metadata, etc.)
                    // For AUDIO_DATA: reuse pre-allocated audioBuffer to avoid per-packet allocation.
                    // CHUNK OVER-READ HAZARD: read(chunkBuffer, timeout) may deliver more bytes
                    // than (header.length - totalRead). The minOf() below clamps the COPY to
                    // exactly header.length, but the untranscribed tail of chunkBuffer is
                    // overwritten on the next iteration. If a single USB transaction ever
                    // delivers more than one message's worth (rare but possible), the next
                    // header is lost and the loop desyncs. Latent today.
                    val isAudio = header.type == com.carlink.protocol.MessageType.AUDIO_DATA
                    var dataLength = 0
                    val payload: ByteArray? =
                        if (header.length > 0) {
                            val payloadBuffer =
                                if (isAudio) {
                                    // Grow audioBuffer if needed (doubling strategy)
                                    if (header.length > audioBuffer.size) {
                                        audioBuffer = ByteArray(maxOf(header.length, audioBuffer.size * 2))
                                    }
                                    audioBuffer
                                } else {
                                    ByteArray(header.length)
                                }
                            var totalRead = 0
                            while (totalRead < header.length && _isReadingLoopActive.get()) {
                                val chunkRead = read(chunkBuffer, timeout)
                                if (chunkRead > 0) {
                                    val bytesToCopy = minOf(chunkRead, header.length - totalRead)
                                    System.arraycopy(chunkBuffer, 0, payloadBuffer, totalRead, bytesToCopy)
                                    totalRead += bytesToCopy
                                } else if (chunkRead == -1) {
                                    // Timeout
                                    break
                                }
                            }
                            if (totalRead == header.length) {
                                dataLength = totalRead
                                payloadBuffer
                            } else {
                                logWarn(
                                    "[USB_PARTIAL] Incomplete payload for type=0x${header.type.id.toString(16)}: " +
                                        "got=$totalRead/${header.length}B — dropped",
                                    tag = com.carlink.logging.Logger.Tags.PROTO_UNKNOWN,
                                )
                                null
                            }
                        } else {
                            null
                        }

                    // Deliver message to callback
                    try {
                        callback.onMessage(header.type.id, payload, dataLength)
                    } catch (e: Exception) {
                        log("Message callback error: ${e.message}")
                        DiagnosticJournal.error(Channel.ADAPTER, "message_callback_failed", e, "type" to "0x${header.type.id.toString(16)}")
                        CrashReporter.recordNonFatal("protocol.message_callback", e)
                    }
                }
            } catch (e: Exception) {
                if (_isReadingLoopActive.get()) {
                    log("Reading loop error: ${e.message}")
                    DiagnosticJournal.error(Channel.USB, "read_loop_failed", e, "node" to device.deviceName)
                    CrashReporter.recordNonFatal("usb.read_loop", e)
                    callback.onError(e.message ?: "Unknown error")
                }
            } finally {
                _isReadingLoopActive.set(false)
                log("Reading loop stopped")
            }
        }.apply {
            name = "USB-ReadLoop"
            isDaemon = true
            start()
        }.also { readLoopThread = it }
    }

    /**
     * Stop the reading loop.
     *
     * Best-effort: if the read thread is blocked inside UsbDeviceConnection.bulkTransfer
     * at the moment this is called, the join(1000) will time out silently and
     * readLoopThread is nulled anyway. Subsequent close() then releases the interface
     * and closes the connection, which Android uses as the signal to unstick the
     * pending transfer (returns -1). The read-loop try/catch absorbs the fallout and
     * flips _isReadingLoopActive=false in its finally block. Net: the loop exits
     * cleanly, but there is a brief window where a closing connection is still in
     * use by the reader thread.
     */
    fun stopReadingLoop() {
        if (!_isReadingLoopActive.getAndSet(false)) return
        try {
            readLoopThread?.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        readLoopThread = null
    }

    // ==================== Private Methods ====================

    /**
     * False once this device node has left the bus: unplugged, or the adapter reset and came
     * back as a new node. Errs towards true, so a lookup failure never ends a live session.
     */
    private fun isStillAttached(): Boolean =
        try {
            usbManager.deviceList.containsKey(device.deviceName)
        } catch (e: Exception) {
            log("USB device list unavailable: ${e.message}")
            true
        }

    // First-match semantics: claims the first interface that exposes BOTH a bulk-IN
    // and bulk-OUT endpoint. If the adapter ever exposes multiple such interfaces,
    // the code claims the lowest-index one and ignores the rest. Known devices (per
    // KnownDevices in MessageTypes.kt) present exactly one matching interface, so
    // this is safe today.
    private fun claimBulkInterface(): Boolean {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)

            // Look for bulk endpoints
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null

            for (j in 0 until iface.endpointCount) {
                val endpoint = iface.getEndpoint(j)
                if (endpoint.type == android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (endpoint.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) {
                        inEp = endpoint
                    } else {
                        outEp = endpoint
                    }
                }
            }

            // If we found both endpoints, claim this interface
            if (inEp != null && outEp != null) {
                val claimed = connection?.claimInterface(iface, true) ?: false
                if (claimed) {
                    claimedInterface = iface
                    inEndpoint = inEp
                    outEndpoint = outEp
                    log("Claimed interface $i: IN=${inEp.address.toString(16)} OUT=${outEp.address.toString(16)}")
                    return true
                }
            }
        }

        log("No suitable bulk interface found")
        return false
    }

    private fun log(message: String) {
        logCallback("[USB] $message")
    }

    companion object {
        /**
         * Find all connected Carlinkit devices.
         */
        fun findDevices(usbManager: UsbManager): List<UsbDevice> =
            usbManager.deviceList.values.filter { device ->
                KnownDevices.isKnownDevice(device.vendorId, device.productId)
            }

        /**
         * Create a wrapper for the first available Carlinkit device.
         */
        fun findFirst(
            context: Context,
            usbManager: UsbManager,
            logCallback: (String) -> Unit,
        ): UsbDeviceWrapper? {
            val device = findDevices(usbManager).firstOrNull() ?: return null
            return UsbDeviceWrapper(context, usbManager, device, logCallback)
        }

        /**
         * Extract source PTS from video header buffer.
         *
         * PTS sits at absolute byte 0x1C (=28) in the full USB frame per
         * documents/reference/.../video_protocol.md. Because [buffer] in the
         * reading-loop call site holds PAYLOAD ONLY (the 16-byte USB header
         * already consumed), the effective offset is 28 - 16 = 12, little-endian Int.
         *
         * The [offset] parameter supports reading the PTS from elsewhere in a larger
         * buffer (not used today; kept for future reuse with buffers that include
         * the 16-byte header).
         */
        fun extractPtsFromHeader(
            buffer: ByteArray,
            offset: Int = 0,
        ): Int {
            if (buffer.size < offset + 16) return 0
            return (buffer[offset + 12].toInt() and 0xFF) or
                ((buffer[offset + 13].toInt() and 0xFF) shl 8) or
                ((buffer[offset + 14].toInt() and 0xFF) shl 16) or
                ((buffer[offset + 15].toInt() and 0xFF) shl 24)
        }
    }
}
