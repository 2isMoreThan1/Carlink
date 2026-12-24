package com.carlink.ocbm

import android.os.Process
import android.content.SharedPreferences
import com.carlink.audio.AudioStreamType
import com.carlink.av.AudioDecoder
import com.carlink.av.AudioDecoders
import com.carlink.av.StreamIo
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.logging.ProbeLog
import com.carlink.navigation.OcbmRouteFeed
import com.carlink.ocbm.seam.SeamCrypto
import com.carlink.ocbm.seam.SeamPipe
import com.carlink.ocbm.seam.VideoSeam
import com.carlink.ocbm.seam.VoiceTag
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.AudioDataMessage
import com.carlink.protocol.CommandMapping
import com.carlink.protocol.MediaDataMessage
import com.carlink.protocol.MediaType
import com.carlink.protocol.Message
import com.carlink.protocol.MessageHeader
import com.carlink.protocol.MessageSerializer
import com.carlink.protocol.MessageType
import com.carlink.protocol.MultiTouchAction
import com.carlink.protocol.PhoneType
import com.carlink.protocol.StreamPurpose
import com.carlink.protocol.PluggedMessage
import com.carlink.protocol.ProjectionDriver
import com.carlink.protocol.VideoStreamingSignal
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun ocbmAudioPurpose(atype: Int, rate: Int, channels: Int): StreamPurpose = when (atype) {
    SeamCrypto.ATYPE_MEDIA, SeamCrypto.ATYPE_COMPATIBILITY -> StreamPurpose.MEDIA
    SeamCrypto.ATYPE_TELEPHONY -> StreamPurpose.PHONE_CALL
    SeamCrypto.ATYPE_SPEECH_RECOGNITION -> StreamPurpose.SIRI
    SeamCrypto.ATYPE_ALERT -> StreamPurpose.ALERT
    else -> if (rate >= 44_100 && channels >= 2) StreamPurpose.NAVIGATION else StreamPurpose.SIRI
}

/** A dedicated OCBM USB session for a converted CPC200-CCPA. */
internal class OcbmProjectionDriver(
    transport: RawBulkTransport,
    instanceNonce: Int,
    private val askForLanes: Boolean,
    private val clusterEnabled: () -> Boolean,
    private val message: (Message) -> Unit,
    private val video: (ByteArray, Int) -> Boolean,
    private val videoReady: () -> Boolean = { true },
    private val phoneLeft: () -> Unit,
    private val micGate: (Int?) -> Unit,
    private val status: (String) -> Unit,
    private val pairingState: (String?) -> Unit,
    private val error: (String) -> Unit,
    private val laneRefused: () -> Unit,
    private val wiredOnly: Boolean = false,
    private val limitedUi: () -> Boolean = { true },
    private val oemIconImages: List<OemIcon.Image> = emptyList(),
    private val oemIconLabel: String = "",
    private val hostUiRequested: () -> Unit = {},
    phoneNameCache: SharedPreferences? = null,
    private val phonesChanged: (OcbmPhones?) -> Unit = {},
    private val panelConfigured: (width: Int, height: Int) -> Unit = { _, _ -> },
) : ProjectionDriver {
    private val log = ProbeLog.sub("ocbm")
    private val client = OcbmClient(transport, log).apply { this.instanceNonce = instanceNonce }
    private val tasks = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val route = OcbmRouteFeed()
    private val live = AtomicBoolean()
    private val phoneDirectory = OcbmPhoneDirectory(phoneNameCache) { if (live.get()) phonesChanged(it) }
    private val phoneRefresh = Channel<Unit>(Channel.CONFLATED)
    private val phoneConnected = AtomicBoolean()
    private val laneRequest = AtomicBoolean(askForLanes)
    val waitingForPhoneText = if (wiredOnly) "Connect iPhone by USB" else "Waiting for phone..."
    @Volatile private var pairingCode: String? = null
    private var pairingHintExpiry: Job? = null
    @Volatile private var rebootOnStop = false
    @Volatile private var micFormat: Int? = null
    @Volatile private var mediaGeneration: OcbmAvLanes? = null
    @Volatile private var phoneHasLeft = false
    @Volatile private var audioPriorityEnabled = false

    fun setAudioPriorityEnabled(enabled: Boolean) {
        audioPriorityEnabled = enabled
    }

    override suspend fun start(
        config: AdapterConfig,
        initMode: String,
        pendingChanges: Set<String>,
        surfaceWidth: Int,
        surfaceHeight: Int,
    ): Boolean {
        live.set(true)
        phonesChanged(phoneDirectory.snapshot)
        client.onPhoneIdentity = { json, _ ->
            if (live.get() && phoneDirectory.updateIdentity(json)) sendGetBtOnlineList()
        }
        client.onLinkDead = { reason -> if (live.get()) error("OCBM USB: $reason") }
        client.onLanesArmed = ::startMedia
        client.onLanesRetired = {
            mediaGeneration = null
            if (live.get()) endPhone()
        }
        client.onPhonePresence = { present ->
            phoneHasLeft = !present
            if (live.get() && !present) endPhone()
        }
        client.onProjMode = { mode, replay ->
            if (live.get()) {
                DiagnosticJournal.record(
                    DiagnosticJournal.Channel.SESSION,
                    "ocbm_projection_mode",
                    "mode" to Ocbm.pmName(mode),
                    "replay" to replay,
                )
            }
        }
        client.onPairingCode = { code ->
            if (live.get() && !wiredOnly) {
                pairingCode = code.takeIf { it.length == 6 && it.all { digit -> digit in '0'..'9' } }
                pairingState(pairingCode ?: "")
                if (pairingCode == null) status(waitingForPhoneText)
            }
        }
        client.onUplinkGate = { on, rate, channels, codec ->
            if (live.get()) {
                val format = if (on && codec == SeamCrypto.CODEC_PCM && channels == 1) pcmFormat(rate, channels) else null
                micFormat = format
                micGate(format)
            }
        }
        client.onMetadata = ::onMetadata
        client.onBoxLog = { records ->
            if (live.get() && records.any { it.flags and Ocbm.LOG_F_BACKFILL == 0 && "IdentificationRejected" in it.text } &&
                laneRequest.compareAndSet(true, false)
            ) laneRefused()
        }
        client.start()
        if (!client.hello(untilLinkDead = true) || !live.get()) return false
        client.setTime()
        val requestedWidth = if (config.userSelectedResolution) config.width else surfaceWidth.takeIf { it > 0 } ?: config.width
        val requestedHeight = if (config.userSelectedResolution) config.height else surfaceHeight.takeIf { it > 0 } ?: config.height
        val (width, height) = PanelRule.clamped(requestedWidth, requestedHeight)
        val profile = VehicleConfigSpec(
            width = width,
            height = height,
            maxFps = if (config.fps == 60) 60 else 30,
            rightHandDrive = config.handDriveMode == 1,
            enablesHevc = false,
            wireless = !wiredOnly,
            oemIconImages = oemIconImages,
            oemIconLabel = oemIconLabel,
            metadataTier = if (askForLanes) "extended" else "proven",
            metadataSkip = if (askForLanes) VehicleConfigSpec.LANES_ONLY_SKIP else emptyList(),
            location = if (config.gpsForwarding) listOf("GPGGA", "GPRMC") else emptyList(),
        )
        if (!client.subscribe(VehicleConfigYaml.renderBytes(profile))) return false
        panelConfigured(width, height)
        DiagnosticJournal.record(
            DiagnosticJournal.Channel.SESSION, "ocbm_subscribed",
            "lanes" to askForLanes, "wiredOnly" to wiredOnly, "panel" to "${width}x$height",
        )
        client.startHeartbeat()
        tasks.launch {
            for (request in phoneRefresh) {
                if (!live.get()) break
                phoneDirectory.setRefreshing()
                val info = client.mgmtGetInfo()
                if (!live.get()) break
                val known = phoneDirectory.applyAdapterInfo(info)
                DiagnosticJournal.record(
                    DiagnosticJournal.Channel.SESSION, "ocbm_phone_list",
                    "received" to known, "count" to phoneDirectory.snapshot.bonded.size,
                )
            }
        }
        sendGetBtOnlineList()
        if (askForLanes) client.setBoxLogStream(true)
        if (!wiredOnly) pairingState(pairingCode ?: "")
        return true
    }

    @Synchronized
    fun syncLimitedUi() {
        if (!live.get() || mediaGeneration == null) return
        val restricted = limitedUi()
        val sent = client.sendCommand(if (restricted) Ocbm.CMD_LIMITED_UI_ON else Ocbm.CMD_LIMITED_UI_OFF)
        DiagnosticJournal.record(
            DiagnosticJournal.Channel.SESSION, "ocbm_limited_ui", "restricted" to restricted, "queued" to sent,
        )
    }

    private fun startMedia(av: OcbmAvLanes) {
        phoneHasLeft = false
        mediaGeneration = av
        syncLimitedUi()
        val picture = SeamPipe(2 * 1024 * 1024, queueDepth = 8, name = "ocbm-video", log = log, stallLimitMs = 0)
        av.videoSeam.attach(picture)
        av.runConsumer("ocbm-video", picture) { consumeVideo(av, picture) }
        av.runConsumer("ocbm-music", av.mediaPipe) { consumeAudio(av, it, "music") }
        av.runConsumer("ocbm-voice", av.voicePipe) { consumeAudio(av, it, "voice") }
    }

    private fun isCurrent(av: OcbmAvLanes): Boolean = live.get() && mediaGeneration === av

    private fun consumeVideo(av: OcbmAvLanes, input: SeamPipe) {
        val header = ByteArray(4)
        var frame = ByteArray(128 * 1024)
        var waitingForKeyframe = false
        var videoSuspended = false
        var suspendedStreamingSignaled = false
        var rendererDrops = 0
        var lastReportedRendererDrops = 0
        var lastReportedNs: Long? = null
        var lastPipeDrops = 0L
        var lastWireLoss = 0L
        while (isCurrent(av) && StreamIo.readFully(input, header, header.size)) {
            val size = header.fold(0) { value, byte -> (value shl 8) or (byte.toInt() and 0xff) }
            if (size !in 1..(16 * 1024 * 1024)) break
            if (frame.size < size) frame = ByteArray(size)
            if (!StreamIo.readFully(input, frame, size) || !isCurrent(av)) break
            if (phoneHasLeft) continue
            if (phoneConnected.compareAndSet(false, true)) {
                syncLimitedUi()
                message(PluggedMessage(MessageHeader(0, MessageType.PLUGGED), PhoneType.CARPLAY, if (client.lastProjMode == Ocbm.PM_WIRED_CP) 0 else 1))
            }
            // Keep the phone session alive while the Activity's decoder is stopped.
            // Discarding background video is intentional; it must not count as a renderer
            // failure or trigger repeated IDR requests over the shared USB connection.
            if (!videoReady()) {
                videoSuspended = true
                waitingForKeyframe = true
                if (!suspendedStreamingSignaled) {
                    message(VideoStreamingSignal)
                    suspendedStreamingSignaled = true
                }
                continue
            }
            if (videoSuspended) {
                videoSuspended = false
                client.requestKeyframe()
            }
            val pipeDrops = input.shed.get()
            val wireLoss = av.videoSeam.gaps.get() + av.videoSeam.decryptFail.get()
            val now = System.nanoTime()
            if ((rendererDrops != lastReportedRendererDrops || pipeDrops != lastPipeDrops || wireLoss != lastWireLoss) &&
                lastReportedNs?.let { now - it >= 10_000_000_000L } != false
            ) {
                lastReportedNs = now
                lastReportedRendererDrops = rendererDrops
                lastPipeDrops = pipeDrops
                lastWireLoss = wireLoss
                DiagnosticJournal.warn(
                    DiagnosticJournal.Channel.SESSION,
                    "ocbm_video_recovery",
                    "rendererDrops" to rendererDrops,
                    "pipeDrops" to pipeDrops,
                    "wireLoss" to wireLoss,
                )
            }
            if (!waitingForKeyframe || VideoSeam.isRandomAccess(frame, size)) {
                if (video(frame, size)) {
                    waitingForKeyframe = false
                    message(VideoStreamingSignal)
                    continue
                }
                rendererDrops++
                waitingForKeyframe = true
            }
            client.requestKeyframe()
        }
    }

    private fun consumeAudio(av: OcbmAvLanes, input: InputStream, lane: String) {
        var appliedPriority = if (audioPriorityEnabled) Process.THREAD_PRIORITY_URGENT_AUDIO else Process.THREAD_PRIORITY_AUDIO
        Process.setThreadPriority(appliedPriority)
        DiagnosticJournal.record(
            DiagnosticJournal.Channel.AUDIO,
            "ocbm_audio_priority_applied",
            "lane" to lane,
            "enabled" to audioPriorityEnabled,
        )
        val bytes = ByteArray(VoiceTag.LEN)
        val data = ByteArray(64 * 1024)
        val decoders = mutableMapOf<Pair<StreamPurpose, Triple<Int, Int, Int>>, AudioDecoder?>()
        try {
            while (isCurrent(av) && StreamIo.readFully(input, bytes, bytes.size)) {
                val desiredPriority = if (audioPriorityEnabled) Process.THREAD_PRIORITY_URGENT_AUDIO else Process.THREAD_PRIORITY_AUDIO
                if (desiredPriority != appliedPriority) {
                    Process.setThreadPriority(desiredPriority)
                    appliedPriority = desiredPriority
                    DiagnosticJournal.record(
                        DiagnosticJournal.Channel.AUDIO,
                        "ocbm_audio_priority_applied",
                        "lane" to lane,
                        "enabled" to audioPriorityEnabled,
                    )
                }
                val header = VoiceTag.parse(bytes)
                if (header.len !in 1..data.size || !StreamIo.readFully(input, data, header.len)) break
                val format = pcmFormat(header.rate, header.channels) ?: continue
                if (!AudioDecoders.canDecode(header.codec)) continue
                val purpose = ocbmAudioPurpose(header.atype, header.rate, header.channels)
                val key = purpose to Triple(header.codec, header.rate, header.channels)
                if (!decoders.containsKey(key)) {
                    decoders[key] = runCatching { AudioDecoders.open(header.codec, header.rate, header.channels) }
                        .onFailure { log.w("Could not open ${AudioDecoders.codecName(header.codec)} decoder: ${it.javaClass.simpleName}") }
                        .getOrNull()
                }
                val decoder = decoders[key] ?: continue
                try {
                    decoder.decode(data, 0, header.len) { pcm, offset, length ->
                        if (isCurrent(av) && !phoneHasLeft) {
                            val type = if (purpose == StreamPurpose.NAVIGATION) AudioStreamType.NAVIGATION else AudioStreamType.MEDIA
                            message(
                                AudioDataMessage(
                                    MessageHeader(length, MessageType.AUDIO_DATA), format, 1f, type,
                                    null, pcm, null, offset, length, ocbmPurpose = purpose,
                                ),
                            )
                        }
                    }
                } catch (e: RuntimeException) {
                    decoder.close()
                    decoders[key] = null
                    log.w("OCBM audio decoder stopped: ${e.javaClass.simpleName}")
                }
            }
        } finally {
            decoders.values.filterNotNull().forEach(AudioDecoder::close)
        }
    }

    private fun onMetadata(marker: Int, payload: ByteArray) {
        if (!live.get()) return
        if (marker == Ocbm.META_CMD) {
            if (phoneConnected.get() && !phoneHasLeft && OcbmHostUiRequest.matches(payload)) hostUiRequested()
            return
        }
        if (marker == Ocbm.META_ARTWORK && payload.size > 2) {
            message(MediaDataMessage(MessageHeader(payload.size, MessageType.MEDIA_DATA), MediaType.ALBUM_COVER_AA, mapOf("AlbumCover" to payload.copyOfRange(1, payload.size))))
            return
        }
        if (marker != Ocbm.META_JSON) return
        val record = runCatching { JSONObject(payload.toString(Charsets.UTF_8)) }.getOrNull() ?: return
        when (record.optString("kind")) {
            "routeGuidance", "maneuver", "laneGuidance" -> if (clusterEnabled()) route.accept(record)
            "nowPlaying" -> {
                val values = buildMap<String, Any> {
                    for ((from, to) in MEDIA_FIELDS) record.opt(from)?.takeUnless { it == JSONObject.NULL }?.let { put(to, it) }
                }
                if (values.isNotEmpty()) {
                    message(MediaDataMessage(MessageHeader(payload.size, MessageType.MEDIA_DATA), MediaType.DATA, values))
                }
            }
        }
    }

    private fun endPhone() {
        phoneDirectory.clearIdentity()
        route.clearPhone()
        if (micFormat != null) {
            micFormat = null
            micGate(null)
        }
        if (phoneConnected.compareAndSet(true, false)) phoneLeft()
    }

    override fun stop() {
        if (!live.compareAndSet(true, false)) return
        route.close()
        phoneRefresh.close()
        phonesChanged(null)
        pairingState(null)
        if (rebootOnStop) client.mgmtAction(Ocbm.MGMT_REBOOT, timeoutMs = 1000)
        client.stop()
        tasks.cancel()
    }

    override fun sendGracefulTeardown(reboot: Boolean) {
        rebootOnStop = reboot
    }

    override fun send(data: ByteArray): Boolean = false

    private fun sendAppearance(night: Boolean): Boolean {
        val global = client.sendNightMode(night)
        val mainUi = client.sendAppearance(dark = night, isMap = false)
        return global && mainUi
    }

    override fun sendCommand(command: CommandMapping): Boolean = when (command) {
        CommandMapping.FRAME, CommandMapping.REFRESH_FRAME -> client.requestKeyframe()
        CommandMapping.ENABLE_NIGHT_MODE -> sendAppearance(night = true)
        CommandMapping.DISABLE_NIGHT_MODE -> sendAppearance(night = false)
        CommandMapping.SIRI -> client.sendSiriDown()
        CommandMapping.SIRI_BUTTON_UP -> client.sendSiriUp()
        CommandMapping.PLAY -> client.sendMediaButton(Ocbm.MEDIA_BTN_PLAY)
        CommandMapping.PAUSE -> client.sendMediaButton(Ocbm.MEDIA_BTN_PAUSE)
        CommandMapping.PLAY_PAUSE -> client.sendMediaButton(Ocbm.MEDIA_BTN_PLAY_PAUSE)
        CommandMapping.NEXT -> client.sendMediaButton(Ocbm.MEDIA_BTN_NEXT)
        CommandMapping.PREV -> client.sendMediaButton(Ocbm.MEDIA_BTN_PREV)
        CommandMapping.HOME -> client.sendNav(Ocbm.NAV_HOME)
        CommandMapping.BACK -> client.sendNav(Ocbm.NAV_BACK)
        CommandMapping.PHONE_ANSWER -> client.sendTelephony(Ocbm.TEL_ANSWER)
        CommandMapping.PHONE_HANG_UP -> client.sendTelephony(Ocbm.TEL_END)
        CommandMapping.START_GNSS_REPORT, CommandMapping.STOP_GNSS_REPORT -> true
        else -> false
    }

    fun pair(expected: String): Boolean = !wiredOnly && runPhoneAction {
        val code = pairingCode
        if (code != null) {
            if (code != expected) return@runPhoneAction "The pairing code changed. Check the code and try again."
            val sent = client.sendPairConfirm(true)
            DiagnosticJournal.record(DiagnosticJournal.Channel.SESSION, "ocbm_pair_confirm", "sent" to sent)
            return@runPhoneAction if (sent) "Confirmation sent. Finish pairing on your iPhone." else "Could not confirm pairing. Try again."
        }
        if (expected.isNotEmpty()) return@runPhoneAction "The pairing code expired. Start pairing again."

        pairingHintExpiry?.cancel()
        val opened = if (client.supportsPairWindow) {
            client.mgmtAction(Ocbm.MGMT_PAIR_WINDOW, byteArrayOf(120, 0)) == 0
        } else {
            client.setRadios(true)
        }
        DiagnosticJournal.record(DiagnosticJournal.Channel.SESSION, "ocbm_pair_window", "opened" to opened)
        if (!opened) return@runPhoneAction "The adapter did not confirm pairing. Tap Pair new iPhone to retry."
        val hint = "On the new iPhone, open Settings → Bluetooth and select the Carlink adapter. Pairing is open for 2 minutes."
        status("Select the adapter in your new iPhone’s Bluetooth settings")
        pairingHintExpiry = tasks.launch {
            delay(120_000)
            phoneDirectory.expireFeedback(hint)
        }
        hint
    }

    override fun sendMultiTouch(touches: List<MessageSerializer.TouchPoint>): Boolean {
        var sent = true
        for (touch in touches) {
            val phase = when (touch.action) {
                MultiTouchAction.DOWN -> Ocbm.TOUCH_DOWN
                MultiTouchAction.MOVE -> Ocbm.TOUCH_MOVE
                MultiTouchAction.UP -> Ocbm.TOUCH_UP
                MultiTouchAction.UNKNOWN -> continue
            }
            sent = client.sendTouch(phase, touch.x, touch.y, touch.id) && sent
        }
        return sent
    }

    override fun sendSingleTouch(x: Int, y: Int, action: MultiTouchAction, encoderType: Int, offScreen: Int): Boolean =
        sendMultiTouch(listOf(MessageSerializer.TouchPoint(x / 10000f, y / 10000f, action, 0)))

    override fun sendAudio(data: ByteArray, decodeType: Int, audioType: Int): Boolean =
        micFormat == decodeType && client.sendMicPcm(data)

    override fun sendGnssData(nmeaSentences: String): Boolean {
        var sent = false
        for (line in nmeaSentences.lineSequence()) {
            if (line.isNotBlank()) sent = client.sendLocation(line) || sent
        }
        return sent
    }

    override fun rebootAdapter(): Boolean {
        rebootOnStop = true
        return live.get()
    }

    override fun disconnectPhone(): Boolean = runPhoneAction {
        if (client.setRadios(false)) null else "The adapter could not disconnect the iPhone."
    }

    override fun sendAutoConnectByBtAddress(btMac: String): Boolean {
        val address = ocbmBluetoothAddress(btMac) ?: return false
        if (wiredOnly) return false
        return runPhoneAction {
            when {
                client.lastProjMode == Ocbm.PM_WIRED_CP -> "Unplug the iPhone cable to switch phones."
                client.supportsPhoneSwitch -> requestPhoneConnection(Ocbm.MGMT_SWITCH_DEVICE, address)
                !client.supportsPhonePolicy -> "This adapter firmware cannot select a phone."
                phoneConnected.get() -> "Disconnect the current phone before selecting another."
                else -> requestPhoneConnection(Ocbm.MGMT_CONNECT_DEVICE, address)
            }
        }
    }

    private fun requestPhoneConnection(command: Byte, address: String): String? {
        val result = client.mgmtAction(command, address.toByteArray(Charsets.US_ASCII))
        DiagnosticJournal.record(DiagnosticJournal.Channel.SESSION, "ocbm_phone_connect", "accepted" to (result == 0))
        return if (result == 0) {
            if (phoneDirectory.snapshot.activeAddress == address) null else "Connection requested. Keep the iPhone nearby."
        } else {
            sendGetBtOnlineList()
            "The adapter could not connect to that iPhone."
        }
    }

    override fun sendForgetBluetoothAddr(btMac: String): Boolean {
        val address = ocbmBluetoothAddress(btMac) ?: return false
        return runPhoneAction {
            val removed = client.mgmtAction(Ocbm.MGMT_FORGET_DEVICE, address.toByteArray(Charsets.US_ASCII)) == 0
            if (removed && live.get()) phoneDirectory.forget(address)
            sendGetBtOnlineList()
            if (removed) null else "The adapter could not remove that iPhone."
        }
    }

    private fun runPhoneAction(action: () -> String?): Boolean {
        if (!live.get() || !client.subscribed || !phoneDirectory.beginAction()) return false
        return queue {
            var feedback: String? = null
            try {
                feedback = action()
            } finally {
                phoneDirectory.finishAction(feedback)
            }
        }
    }

    override fun overrideAutoConnectWithTarget(btMac: String) = sendAutoConnectByBtAddress(btMac)

    override fun sendGetBtOnlineList(): Boolean = live.get() && phoneRefresh.trySend(Unit).isSuccess

    private fun queue(action: () -> Unit): Boolean {
        if (!live.get()) return false
        tasks.launch { if (live.get()) action() }
        return true
    }

    private companion object {
        val MEDIA_FIELDS = mapOf(
            "title" to "MediaSongName", "artist" to "MediaArtistName", "album" to "MediaAlbumName",
            "appName" to "MediaAPPName", "durationMs" to "MediaSongDuration", "elapsedMs" to "MediaSongPlayTime",
            "playbackStatus" to "MediaPlayStatus",
        )

        fun pcmFormat(rate: Int, channels: Int): Int? = when (rate to channels) {
            48_000 to 2 -> 4
            16_000 to 1 -> 5
            8_000 to 1 -> 3
            24_000 to 1 -> 6
            16_000 to 2 -> 7
            else -> null
        }
    }
}
