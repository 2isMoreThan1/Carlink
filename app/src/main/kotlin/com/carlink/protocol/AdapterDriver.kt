package com.carlink.protocol

import com.carlink.diagnostics.CrashReporter
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticJournal.Channel
import com.carlink.protocol.MultiTouchAction
import com.carlink.usb.UsbDeviceWrapper
import java.util.Locale
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * CPC200-CCPA Adapter Protocol Driver.
 *
 * Manages the protocol-level communication with the Carlinkit adapter:
 *  - Initialization sequence (three modes; see [start]).
 *  - Heartbeat keepalive — 2 Hz, started BEFORE init because the firmware watchdog
 *    expects heartbeats within ~10 s of USB open or it resets the endpoint (see
 *    documents/reference/heartbeat_analysis.md).
 *  - Message sending (fan-out through a single [send] gate) and receiving (USB read
 *    thread → [messageHandler]).
 *  - Performance counters for diagnostic [logPerformanceStats] dumps on stop.
 *
 * Threading:
 *  - [send] is called from the heartbeat timer, mic capture timer, main thread, and
 *    anywhere an IPC needs to go out. It never blocks the caller: each message is queued
 *    on [writeLane], which performs the bulkTransfers one at a time (bulkTransfer is not
 *    documented as thread-safe on a single endpoint) and in the order [send] was called.
 *    Messages sent from one thread therefore reach the adapter in program order, which
 *    [sendGracefulTeardown] relies on. A stalled transfer holds back everything queued
 *    behind it; each transfer times out after [writeTimeout].
 *  - [messageHandler] runs on the USB read thread. Handlers MUST return quickly —
 *    blocking the read thread stalls all inbound messages AND (indirectly) heartbeats
 *    that contend for the same USB endpoint.
 *  - [isRunning] is the single gate: after [stop], every [send] silently returns
 *    false. Callers that need to distinguish "not running" from "send failed" must
 *    track state externally.
 */
internal class AdapterDriver(
    private val usbDevice: UsbDeviceWrapper,
    private val messageHandler: (Message) -> Unit,
    private val errorHandler: (String) -> Unit,
    private val logCallback: (String) -> Unit,
    private val readTimeout: Int = 30000,
    private val writeTimeout: Int = 1000,
    private val videoProcessor: UsbDeviceWrapper.VideoDataProcessor? = null,
) : ProjectionDriver {
    private var heartbeatTimer: Timer? = null
    private var wifiConnectTimer: Timer? = null
    // 2s gives ~5 heartbeats inside the firmware's ~10s watchdog window; the first
    // heartbeat must arrive within ~10s of USB open, which is why startHeartbeat()
    // runs BEFORE the init loop. Verified on live CarPlay sessions: the measured
    // mean interval on the wire stays within 2.00-2.20 s across the full session,
    // consistent with Timer.scheduleAtFixedRate jitter. See in-tree heartbeat
    // analysis notes under documents/reference/ for the watchdog derivation.
    private val heartbeatInterval = 2000L // 2 seconds

    private val isRunning = AtomicBoolean(false)

    // Performance tracking — atomic because send() is called from multiple threads
    // (heartbeat timer, mic capture timer, main thread) and the reading loop callback
    // runs on the USB read thread. The USB writes themselves are serialized by
    // [writeLane] — see class KDoc threading section.
    private val messagesSent = AtomicInteger(0)
    private val messagesReceived = AtomicInteger(0)
    private val bytesSent = AtomicLong(0)
    private val bytesReceived = AtomicLong(0)
    private val sendErrors = AtomicInteger(0)
    private val receiveErrors = AtomicInteger(0)
    private val heartbeatsSent = AtomicInteger(0)
    private val sessionStart = AtomicLong(0)
    private var initMessagesCount = 0

    // Diagnostic: per-type message arrival counter. Emits a [TYPE_COUNTS_5s] summary
    // every 5s on the USB read thread. Designed to prove which raw message types are
    // flowing on USB without polluting logs with per-message [RECV] floods.
    private val typeCounts = mutableMapOf<Int, Int>()
    private var lastTypeDumpMs = 0L

    // Coroutine scope for async USB writes
    private val scope = CoroutineScope(Dispatchers.IO)

    // One transfer at a time, in submission order. A view of Dispatchers.IO with no thread of
    // its own and nothing to shut down: writes already queued when stop() runs are still
    // attempted, which the graceful teardown depends on.
    private val writeLane = Dispatchers.IO.limitedParallelism(1)

    /**
     * Start the adapter communication with smart initialization.
     *
     * @param config Adapter configuration
     * @param initMode Initialization mode: "FULL", "MINIMAL_PLUS_CHANGES", or "MINIMAL_ONLY"
     * @param pendingChanges Set of config keys that have changed since last init
     */
    override suspend fun start(
        config: AdapterConfig,
        initMode: String,
        pendingChanges: Set<String>,
        surfaceWidth: Int,
        surfaceHeight: Int,
    ): Boolean {
        if (isRunning.getAndSet(true)) {
            log("Adapter already running")
            return true
        }

        sessionStart.set(System.currentTimeMillis())
        log("Starting adapter connection sequence")

        if (!usbDevice.isOpened) {
            log("USB device not opened")
            errorHandler("USB device not opened")
            isRunning.set(false)
            return false
        }

        // Start heartbeat FIRST for firmware stabilization
        startHeartbeat()
        log("Heartbeat started before initialization (firmware stabilization)")

        // Send initialization sequence based on mode
        val initMessages = MessageSerializer.generateInitSequence(config, initMode, pendingChanges, surfaceWidth, surfaceHeight)
        initMessagesCount = initMessages.size
        var initFailures = 0
        log("Sending $initMessagesCount initialization messages (mode=$initMode, changes=$pendingChanges)")

        for ((index, message) in initMessages.withIndex()) {
            log("Init message ${index + 1}/$initMessagesCount")
            if (!send(message)) {
                initFailures++
                log("Failed to send init message ${index + 1}")
            }
            // Delay between messages to allow adapter firmware to process each one
            delay(120)
            if (!isRunning.get()) return false
        }

        val allSent = initFailures == 0
        log("Initialization sequence completed (${initMessagesCount - initFailures}/$initMessagesCount sent)")

        // Schedule wifiConnect with timeout (600 ms delay derived from capture traces
        // under documents/reference/).
        wifiConnectTimer =
            Timer().apply {
                schedule(
                    object : TimerTask() {
                        override fun run() {
                            if (isRunning.get()) {
                                log("Sending wifiConnect command (timeout-based)")
                                send(MessageSerializer.serializeCommand(CommandMapping.WIFI_CONNECT))
                            }
                        }
                    },
                    600,
                )
            }

        // Start reading loop
        log("Starting message reading loop")
        startReadingLoop()

        return allSent
    }

    /**
     * Stop the adapter communication.
     */
    override fun stop() {
        if (!isRunning.getAndSet(false)) {
            return
        }

        log("Stopping adapter connection")

        wifiConnectTimer?.cancel()
        wifiConnectTimer = null
        stopHeartbeat()
        usbDevice.stopReadingLoop()

        logPerformanceStats()
        resetStats()

        log("Adapter stopped")
    }

    /**
     * Send raw data to the adapter.
     *
     * Silently returns false when [isRunning] is false (post-[stop]). Callers that
     * must distinguish "adapter not running" from "USB write failed" need to check
     * state separately. Never blocks: the transfer is queued on [writeLane] and runs in
     * call order — see class KDoc.
     *
     * @param data Serialized message data
     * @return true if send was successful
     */
    override fun send(data: ByteArray): Boolean {
        if (!isRunning.get()) {
            return false
        }

        scope.launch(writeLane) {
            try {
                val result = usbDevice.write(data, writeTimeout)
                if (result == data.size) {
                    messagesSent.incrementAndGet()
                    bytesSent.addAndGet(data.size.toLong())
                } else {
                    sendErrors.incrementAndGet()
                    log("Send incomplete: $result/${data.size} bytes")
                }
            } catch (e: Exception) {
                sendErrors.incrementAndGet()
                log("Send error: ${e.message}")
                DiagnosticJournal.error(Channel.ADAPTER, "send_failed", e, "bytes" to data.size)
                CrashReporter.recordNonFatal("adapter.send", e)
                errorHandler(e.message ?: "Send error")
            }
        }
        return true // The actual write is now async
    }

    /**
     * Send a command to the adapter.
     */
    override fun sendCommand(command: CommandMapping): Boolean {
        log("[SEND] Command ${command.name}")
        return send(MessageSerializer.serializeCommand(command))
    }

    /**
     * Send a multi-touch event (CarPlay — type 0x17, 0..1 floats).
     */
    override fun sendMultiTouch(touches: List<MessageSerializer.TouchPoint>): Boolean = send(MessageSerializer.serializeMultiTouch(touches))

    /**
     * Send a single-touch event (Android Auto — type 0x05, 0..10000 ints).
     * @param encoderType Current video encoder type from video header flags
     * @param offScreen Current off-screen state from video header flags
     */
    override fun sendSingleTouch(
        x: Int,
        y: Int,
        action: MultiTouchAction,
        encoderType: Int,
        offScreen: Int,
    ): Boolean = send(MessageSerializer.serializeSingleTouch(x, y, action, encoderType, offScreen))

    /**
     * Send microphone audio data.
     */
    override fun sendAudio(
        data: ByteArray,
        decodeType: Int,
        audioType: Int,
    ): Boolean = send(MessageSerializer.serializeAudio(data, decodeType, audioType))

    /**
     * Send GNSS/NMEA data to the adapter for forwarding to the phone.
     */
    override fun sendGnssData(nmeaSentences: String): Boolean = send(MessageSerializer.serializeGnssData(nmeaSentences))

    override fun rebootAdapter(): Boolean {
        log("[SEND] Reboot adapter (0xCD)")
        return send(MessageSerializer.serializeRebootAdapter())
    }

    override fun disconnectPhone(): Boolean {
        log("[SEND] Disconnect phone (0x0F)")
        return send(MessageSerializer.serializeDisconnectPhone())
    }

    fun closeDongle(): Boolean {
        log("[SEND] Close dongle (0x15)")
        return send(MessageSerializer.serializeCloseDongle())
    }

    /**
     * Request the adapter to connect to a specific paired device by BT MAC address.
     * Uses type 0x11 (AutoConnect_By_BluetoothAddress) H→A direction.
     */
    override fun sendAutoConnectByBtAddress(btMac: String): Boolean {
        log("[SEND] AutoConnect_By_BluetoothAddress: $btMac")
        return send(MessageSerializer.serializeAutoConnectByBtAddress(btMac))
    }

    /**
     * Request the adapter to forget/remove a device from its paired list.
     * Moves the device from DevList to DeletedDevList, preventing auto-reconnect.
     */
    override fun sendForgetBluetoothAddr(btMac: String): Boolean {
        log("[SEND] ForgetBluetoothAddr: $btMac")
        return send(MessageSerializer.serializeForgetBluetoothAddr(btMac))
    }

    /**
     * Write an arbitrary file to the connected adapter via USB SendFile (0x99).
     *
     * The adapter's ARMadb-driver handler stages the upload through
     * /tmp/uploadFileTmp before atomically moving it to [adapterPath]. Path is
     * not validated server-side — any absolute path the adapter root can write
     * is reachable (see adapter RE_Documention §3 vulnerabilities.md). Used here
     * only for /tmp/ paths (e.g. /tmp/aa_gps_fix.sh) for in-session host-pushed
     * helpers. Naming a file `*Update.img` auto-triggers OTA on the adapter side
     * — caller must avoid that suffix unless OTA is intended.
     *
     * @param adapterPath Absolute destination path on the adapter (e.g. "/tmp/aa_gps_fix.sh")
     * @param content     Raw file bytes to write
     */
    fun sendFile(
        adapterPath: String,
        content: ByteArray,
    ): Boolean {
        log("[SEND] SendFile: $adapterPath (${content.size} bytes)")
        return send(MessageSerializer.serializeFile(adapterPath, content))
    }

    /**
     * Cancel the pending wifiConnect auto-connect timer and send a targeted
     * AutoConnect_By_BluetoothAddress instead. Called when the user explicitly
     * selects a device to connect to during a restart cycle.
     */
    override fun overrideAutoConnectWithTarget(btMac: String): Boolean {
        wifiConnectTimer?.cancel()
        wifiConnectTimer = null
        log("[SEND] Overriding auto-connect with targeted connect: $btMac")
        return sendAutoConnectByBtAddress(btMac)
    }

    /**
     * Request the adapter to send its current list of paired BT devices.
     * Adapter responds with updated BoxSettings (0x19) containing DevList.
     */
    override fun sendGetBtOnlineList(): Boolean {
        log("[SEND] GetBluetoothOnlineList")
        return sendCommand(CommandMapping.GET_BT_ONLINE_LIST)
    }

    /**
     * Send graceful teardown sequence. Must be called BEFORE stop()
     * since send() requires isRunning==true.
     *
     * Sequence (from USB captures — see documents/reference/):
     * 1. DisconnectPhone (0x0F) — end phone's CarPlay/AA session
     * 2. CloseDongle (0x15) — stop adapter internal processes
     * 3. RebootAdapter (0xCD) — optional full adapter reboot
     */
    override fun sendGracefulTeardown(reboot: Boolean) {
        disconnectPhone()
        closeDongle()
        if (reboot) {
            rebootAdapter()
        }
    }

    // ==================== Private Methods ====================

    private fun startHeartbeat() {
        stopHeartbeat()

        heartbeatTimer =
            Timer("HeartbeatTimer", true).apply {
                scheduleAtFixedRate(
                    object : TimerTask() {
                        override fun run() {
                            // Guard against unchecked exceptions killing the Timer thread.
                            // java.util.Timer silently terminates on any exception from run(),
                            // which would stop all heartbeats and cause adapter disconnect.
                            try {
                                if (isRunning.get()) {
                                    heartbeatsSent.incrementAndGet()
                                    if (!send(MessageSerializer.serializeHeartbeat())) {
                                        log("Heartbeat send failed (count: $heartbeatsSent)")
                                    }
                                }
                            } catch (e: Exception) {
                                android.util.Log.e("HeartbeatTimer", "Heartbeat exception: ${e.message}", e)
                                DiagnosticJournal.error(Channel.ADAPTER, "heartbeat_failed", e)
                                CrashReporter.recordNonFatal("adapter.heartbeat", e)
                            }
                        }
                    },
                    heartbeatInterval,
                    heartbeatInterval,
                )
            }

        log("Heartbeat started (every ${heartbeatInterval}ms)")
    }

    private fun stopHeartbeat() {
        heartbeatTimer?.cancel()
        heartbeatTimer = null
    }

    private fun startReadingLoop() {
        usbDevice.startReadingLoop(
            object : UsbDeviceWrapper.ReadingLoopCallback {
                override fun onMessage(
                    type: Int,
                    data: ByteArray?,
                    dataLength: Int,
                ) {
                    messagesReceived.incrementAndGet()
                    bytesReceived.addAndGet((dataLength + HEADER_SIZE).toLong())

                    // Diagnostic per-type tally — proves which raw message types are
                    // arriving on USB without per-message log noise. Single-threaded
                    // (USB read thread) so plain map mutation is safe.
                    typeCounts[type] = (typeCounts[type] ?: 0) + 1
                    val now = System.currentTimeMillis()
                    if (now - lastTypeDumpMs > 5000L) {
                        val summary = typeCounts.entries
                            .sortedByDescending { it.value }
                            .joinToString(", ") { "0x${it.key.toString(16).padStart(2, '0')}=${it.value}" }
                        log("[TYPE_COUNTS_5s] $summary")
                        typeCounts.clear()
                        lastTypeDumpMs = now
                    }

                    // For VIDEO_DATA with direct processing, data is null (processed directly by videoProcessor)
                    // Just signal the message handler that video is streaming
                    if (type == MessageType.VIDEO_DATA.id &&
                        videoProcessor != null && (data == null || dataLength == 0)
                    ) {
                        // Video data was processed directly by videoProcessor - just signal streaming
                        try {
                            messageHandler(VideoStreamingSignal)
                        } catch (e: Exception) {
                            receiveErrors.incrementAndGet()
                            val trace = e.stackTraceToString().take(500)
                            log("VideoStreamingSignal handler error: ${e.message}\n$trace")
                            DiagnosticJournal.error(Channel.ADAPTER, "message_handler_failed", e, "message" to "VideoStreamingSignal")
                            CrashReporter.recordNonFatal("protocol.message_handler", e, "protocol.message_handler|video|${e.javaClass.name}")
                        }
                        return
                    }

                    val header = MessageHeader(dataLength, MessageType.fromId(type))
                    val message = MessageParser.parseMessage(header, data)

                    // Log received message (except high-frequency types). Suppression
                    // list is conservative — extend it if a new echo path becomes noisy
                    // (e.g., adapter starts mirroring GNSS_DATA or position updates).
                    if (type != MessageType.VIDEO_DATA.id && type != MessageType.AUDIO_DATA.id &&
                        type != MessageType.NAVI_VIDEO_DATA.id && type != MessageType.HEARTBEAT_ECHO.id
                    ) {
                        log("[RECV] $message")
                    }

                    try {
                        messageHandler(message)
                    } catch (e: Exception) {
                        receiveErrors.incrementAndGet()
                        val trace = e.stackTraceToString().take(500)
                        log("Message handler error for $message: ${e.message}\n$trace")
                        // Everything the phone tells the app (call state, Siri, audio routing,
                        // session state) passes this boundary; a failure here used to be a
                        // debug-level line that release builds drop.
                        DiagnosticJournal.error(Channel.ADAPTER, "message_handler_failed", e, "type" to "0x${type.toString(16)}")
                        CrashReporter.recordNonFatal("protocol.message_handler", e, "protocol.message_handler|$type|${e.javaClass.name}")
                    }
                }

                override fun onError(error: String) {
                    receiveErrors.incrementAndGet()
                    log("Reading loop error: $error")
                    DiagnosticJournal.warn(Channel.ADAPTER, "transport_error", "error" to error)
                    errorHandler(error)
                }
            },
            readTimeout,
            videoProcessor,
        )
    }

    private fun logPerformanceStats() {
        val sessionDuration =
            if (sessionStart.get() > 0) {
                (System.currentTimeMillis() - sessionStart.get()) / 1000
            } else {
                0L
            }
        val sent = bytesSent.get()
        val received = bytesReceived.get()
        val sendThroughput =
            if (sessionDuration > 0) {
                String.format(Locale.US, "%.1f", sent / sessionDuration / 1024.0)
            } else {
                "0.0"
            }
        val receiveThroughput =
            if (sessionDuration > 0) {
                String.format(Locale.US, "%.1f", received / sessionDuration / 1024.0)
            } else {
                "0.0"
            }

        log("Adapter Performance Summary:")
        log("  Session: ${sessionDuration}s | Init: $initMessagesCount msgs | Heartbeats: ${heartbeatsSent.get()}")
        log("  TX: ${messagesSent.get()} msgs / ${sent / 1024}KB / ${sendThroughput}KB/s")
        log("  RX: ${messagesReceived.get()} msgs / ${received / 1024}KB / ${receiveThroughput}KB/s")
        log("  Errors: TX=${sendErrors.get()} RX=${receiveErrors.get()}")
    }

    private fun resetStats() {
        messagesSent.set(0)
        messagesReceived.set(0)
        bytesSent.set(0)
        bytesReceived.set(0)
        sendErrors.set(0)
        receiveErrors.set(0)
        heartbeatsSent.set(0)
        sessionStart.set(0)
        initMessagesCount = 0
    }

    private fun log(message: String) {
        logCallback("[ADAPTR] $message")
    }
}
