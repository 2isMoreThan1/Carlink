// Adapted from Enigy Carlink (Unlicense), upstream commit a7139cf.
package com.carlink.ocbm

import com.carlink.ocbm.seam.MetadataSeam
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * The OCBM host client — the Kotlin equivalent of `ocbm-host`'s `Link` and the macOS
 * `OCBMClient.swift`, driving any [RawBulkTransport].
 *
 * Bring-up order, which is load-bearing:
 *
 *   1. CT_HELLO, retransmitted until CT_HELLO_ACK arrives. Every other frame is DISCARDED while
 *      waiting — a prior session can leave kernel-buffered A/V frames queued ahead of the ACK.
 *   2. CT_SETTIME immediately. The box has no RTC battery, so its clock is bogus at every boot and
 *      CarPlay's TLS pairing needs a real one.
 *   3. CT_SUBSCRIBE with the config blob. This is the presence latch: `/tmp/host_present` goes to 1
 *      and the box supervisor brings the radios up from that edge. THE APP IS THE IGNITION.
 *   4. CT_HEARTBEAT at 1 Hz. Miss the box's 10 s watchdog and it emits SEV_HOST_GONE, clears its
 *      own `subscribed` flag, and IGNORES further heartbeats until a fresh SUBSCRIBE.
 */
class OcbmClient(
    private val transport: RawBulkTransport,
    private val log: com.carlink.logging.ProbeLog.Logger,
) {
    private val reasm = Reassembler()
    private val seq = AtomicInteger(0)
    private val running = AtomicBoolean(false)

    private val ctrlQ = LinkedBlockingQueue<ByteArray>()
    private val mgmtQ = LinkedBlockingQueue<ByteArray>()

    // One MGMT request at a time: each drains [mgmtQ] and waits for its own answer, so two at once (the
    // session start's MGMT_INFO reads and SET_POLICY) could take or drop each other's. A lock with a bounded
    // wait rather than a monitor, so a request behind a stuck one gives up and says so ([mgmtExchange]).
    private val mgmtLock = ReentrantLock()

    // One CH_FILE transfer at a time: a pull and a push share [fileQ] and each takes the next FILE_ACK as its own.

    @Volatile var helloAcked = false
        private set

    @Volatile var caps = 0
        private set

    @Volatile var activeMode: Byte = Ocbm.MODE_PROJECTION
        private set

    @Volatile var subscribed = false
        private set

    @Volatile var lastSessionEvent: Byte = 0
        private set

    @Volatile var framesIn = 0L
        private set

    @Volatile var bytesIn = 0L
        private set

    /** Receives the box's live log records on the transport read thread. */
    @Volatile var onBoxLog: ((List<BoxLogEntry>) -> Unit)? = null

    /**
     * Arm or disarm the box's live log stream (CT_LOG_CTL). Enabling replays `/tmp/box.log` from the
     * start (everything since boot), then follows it, plus the per-daemon logs. The box resets it to
     * off at CT_STOP / host loss, so a session re-arms after SUBSCRIBE. No reply is sent.
     */
    fun setBoxLogStream(enabled: Boolean): Boolean {
        val pl = byteArrayOf(Ocbm.CT_LOG_CTL, (if (enabled) 1 else 0).toByte(), 0, 0) // cap_kb 0 = box default
        log.i(">> CT_LOG_CTL enabled=$enabled")
        return send(Ocbm.CH_CTRL, pl)
    }

    /** The box relays phone priority to its Bluetooth daemon (MGMT_SET_POLICY / MGMT_CONNECT_DEVICE). */
    val supportsPhonePolicy: Boolean get() = (caps and Ocbm.CAP_PHONE_POLICY) != 0

    /** The box switches phones (MGMT_SWITCH_DEVICE): Connect may end another phone's wireless session. */
    val supportsPhoneSwitch: Boolean get() = (caps and Ocbm.CAP_PHONE_SWITCH) != 0

    /** The box gates new Bluetooth pairing behind MGMT_PAIR_WINDOW (security plan 2026-10-21 §3). */
    val supportsPairWindow: Boolean get() = (caps and Ocbm.CAP_PAIR_WINDOW) != 0

    /** The box is a one-file install that takes MGMT_INSTALL_CONFIRM / MGMT_GO_STOCK (enigy/ocbm 153df7f). */
    val supportsInstall: Boolean get() = (caps and Ocbm.CAP_INSTALL) != 0

    /** The box takes an update package over CH_FILE and MGMT_UPDATE (enigy/ocbm f8f18c8). */
    val supportsUpdate: Boolean get() = (caps and Ocbm.CAP_UPDATE) != 0

    /** The box takes MGMT_WIFI_LINK and reports `"wifi_link"` in MGMT_INFO: Carlink can reach it over Wi-Fi. */
    val supportsWifiLink: Boolean get() = (caps and Ocbm.CAP_WIFI_LINK) != 0

    /** The box takes MGMT_WIFI_SCAN: it lists the networks its station hears (the hotspot picker). */
    val supportsWifiScan: Boolean get() = (caps and Ocbm.CAP_WIFI_SCAN) != 0

    /** Config blob last sent with CT_SUBSCRIBE; re-sent verbatim if the box drops us. */
    @Volatile private var configBlob: ByteArray = ByteArray(0)

    private var heartbeatThread: Thread? = null

    /** Optional observer for session events, so the UI can react to HOST_GONE / PHONE_* live. */
    var onSessionEvent: ((Byte) -> Unit)? = null

    /**
     * Optional observer for the box's pairing code. Empty string means "cleared". This is the one
     * value that MUST reach a human — it is matched against a prompt on the iPhone, and until it is
     * on screen the only place it exists is a logcat line nobody is watching from the driver's seat.
     */
    var onPairingCode: ((String) -> Unit)? = null

    /**
     * Host presence as the BOX sees it: true on SEV_HOST_PRESENT, false on SEV_HOST_GONE.
     *
     * A `false` here is recoverable — the heartbeat's backoff re-subscribes. Do NOT tear a session down
     * on it; that is [onLinkDead]'s job.
     */
    var onHostPresence: ((Boolean) -> Unit)? = null

    /**
     * iPhone presence on the BOX's own USB bus (SEV_PHONE_*), not Bluetooth. Lets the UI say "waiting
     * for phone" truthfully within a second or two instead of inferring it from an A/V timeout.
     */
    var onPhonePresence: ((Boolean) -> Unit)? = null

    /**
     * Mic-uplink gate (CT_UPLINK): the box raises this when the iPhone opens an input SETUP and lowers
     * it on teardown, carrying the negotiated `(rate, channels)`. Capture ONLY while on, at exactly
     * that format — guessing is how an uplink ends up pitch-shifted.
     */
    var onUplinkGate: ((on: Boolean, rate: Int, channels: Int, codec: Int) -> Unit)? = null

    /**
     * Bluetooth/iAP2 handshake progress (CT_BT_PHASE). The only signal the host has for the whole BT
     * phase. Advisory: treat an unknown value as progress and never gate on ordering.
     */
    var onBtPhase: ((Byte) -> Unit)? = null

    /**
     * The connected phone's identity as a raw JSON string, or "" when cleared (CT_PHONE_IDENT).
     *
     * Fires on the read thread — hand off, do not block. Raw rather than parsed because this layer
     * carries no JSON dependency by design; the session layer already parses META_JSON and owns the
     * decision about what an unexpected shape means.
     */
    var onPhoneIdentity: ((json: String, replay: Boolean) -> Unit)? = null

    /**
     * Which projection transport OWNS the box right now (CT_PROJ_MODE, one of `PM_*`). Mirrors the
     * box's single-owner arbitration flag; emitted on change and re-emitted to every fresh SUBSCRIBE,
     * so nothing needs caching across a reconnect. `replay` is F_REPLAY: the box re-sent its state to this fresh
     * SUBSCRIBE, which may still be the last host's session ([com.carlink.ocbm.HelloReplay]). Fires on the read
     * thread — hand off.
     */
    var onProjMode: ((mode: Byte, replay: Boolean) -> Unit)? = null

    /**
     * The box's own subsystem liveness as a `BH_*` bitmask (CT_BOX_HEALTH). Same emit discipline as
     * CT_PROJ_MODE. Which bits a deployment REQUIRES is app policy, not protocol — read bit 0
     * (`BH_HCI_PRESENT`) first when Bluetooth looks dead. Fires on the read thread — hand off.
     */
    var onBoxHealth: ((Int) -> Unit)? = null

    /** Last identity seen this session, so a late attacher is not blind until the next change. */
    @Volatile
    var lastPhoneIdentity: String = ""
        private set

    /**
     * The link is FATALLY dead — the read loop died, or writes failed persistently. Fired at most once, with the reason:
     * the transport's own ([RawBulkTransport.howItEnded]: who ended the link and why) when it has one.
     *
     * Distinct from SEV_HOST_GONE on purpose: that one is a box-side drop the client recovers from
     * itself, while this one means the transport is gone and the session must be rebuilt from a fresh
     * transport + client pair.
     */
    var onLinkDead: ((String) -> Unit)? = null

    @Volatile var uplinkOn = false
        private set

    @Volatile var uplinkRate = 0
        private set

    @Volatile var uplinkChannels = 0
        private set

    /** Negotiated uplink codec (`MicProfile.CODEC_PCM` 0, the only one an adapter sends); 0 while the gate is down or on a 7-byte gate. */
    @Volatile var uplinkCodec = 0
        private set

    @Volatile var lastBtPhase: Byte = Ocbm.BTP_IDLE
        private set

    @Volatile var phonePresent = false
        private set

    /** Last CT_PROJ_MODE this session; `PM_NONE` until the box has said otherwise. */
    @Volatile var lastProjMode: Byte = Ocbm.PM_NONE
        private set

    /** Last CT_BOX_HEALTH bitmask; meaningful only once [boxHealthKnown]. */
    @Volatile var lastBoxHealth: Int = 0
        private set

    /** False until the first CT_BOX_HEALTH arrives — an all-zero mask before then is "unknown", not "dead". */
    @Volatile var boxHealthKnown = false
        private set

    /**
     * True once [stop] has run. The instance is single-use BY CONTRACT: stopping the transport ends its
     * bridge session (the socket closes) and there is no reopen — so a "restartable" client would be a
     * lie that fails at the first write. Reconnecting means a fresh transport and a
     * fresh client, which is cheap: this object holds no Context and no native resources.
     */
    @Volatile var stopped = false
        private set

    val isRunning: Boolean get() = running.get()

    private val linkDeadAnnounced = AtomicBoolean(false)

    /** Fire [onLinkDead] at most once, whichever detector gets there first. */
    private fun announceLinkDead(reason: String) {
        if (!linkDeadAnnounced.compareAndSet(false, true)) return
        log.e("!! LINK DEAD: $reason")
        // NOT on the caller's thread. The natural reaction is stop(), which joins the heartbeat and tx
        // threads — and one of those is often the very thread detecting the death, so an inline call
        // would join itself and burn the full timeout. The transport's dead handler avoids this the
        // same way.
        val cb = onLinkDead ?: return
        Thread({ runCatching { cb(reason) } }, "ocbm-linkdead").apply { isDaemon = true }.start()
    }

    // ---- A/V lanes ------------------------------------------------------------------------------

    /**
     * The live A/V generation, and the **arming guard** for every A/V channel.
     *
     * Non-null only between a successful CT_SUBSCRIBE and the next STOP or SEV_HOST_GONE. Because
     * [dispatch] routes A/V only while this is non-null, a frame arriving before HELLO_ACK or before
     * SUBSCRIBE is counted and dropped instead of reaching a decoder with a stale or absent key. That
     * used to be true only by accident — [dispatch] discarded A/V unconditionally — and would have
     * become a silent bug the moment the channels were wired.
     */
    @Volatile
    var lanes: OcbmAvLanes? = null
        private set

    /** Per-channel counts of A/V frames dropped because no generation was armed. */
    private val avDropped = HashMap<Int, Long>()
    private var lastAvDropLogNs = 0L

    /**
     * A fresh A/V generation is live. The session layer attaches a video pipe and starts its audio
     * consumers here. Invoked on whichever thread called [subscribe] — i.e. the bring-up thread, or the
     * heartbeat thread on a re-subscribe after SEV_HOST_GONE.
     */
    var onLanesArmed: ((OcbmAvLanes) -> Unit)? = null

    /** The previous generation is being torn down; release anything attached to it. */
    var onLanesRetired: (() -> Unit)? = null

    /** CH_METADATA messages: `(marker, payload)`. Fires on the read thread — hand off, do not block. */
    var onMetadata: ((marker: Int, payload: ByteArray) -> Unit)? = null

    /** CH_TUNNEL messages: `(op, [id][data])`, route A's tunnels to the phone's proxy. Read thread — hand off only. */
    @Volatile var onTunnel: ((op: Int, payload: ByteArray) -> Unit)? = null

    /** CH_TUNNEL's framing, the metadata seam's shape with its own magic; lives as long as this client. */
    private val tunnelSeam = MetadataSeam(log, { op, payload -> onTunnel?.invoke(op, payload) }, Ocbm.TUNNEL_SEAM_MAGIC)

    /**
     * The first video key of a generation arrived: a paired, keyed session now exists.
     *
     * This is the earliest truthful "device connected" edge available — earlier than the first decoded
     * frame, and unlike a phone-presence event it proves the crypto handshake completed. Fires on the
     * read thread, once per generation, and once more after each [reannounceKeyed].
     */
    var onSessionKeyed: (() -> Unit)? = null

    private val lanesLock = Any()

    /** Reset per generation, so a re-subscribe re-announces the keyed edge for the new session. */
    private val videoKeyedThisGeneration = AtomicBoolean(false)

    /**
     * Let the next video key raise [onSessionKeyed] again in this generation: the session whose key raised it ended. That
     * is the last host's session, replayed at SUBSCRIBE and then ended ([com.carlink.ocbm.HelloReplay]), or a phone's
     * session within the generation, so the next phone's first key is its own "device connected" edge.
     */
    fun reannounceKeyed() {
        videoKeyedThisGeneration.set(false)
    }

    private fun armLanes() {
        synchronized(lanesLock) {
            if (lanes != null) return
            videoKeyedThisGeneration.set(false)
            // Re-check under the lock. `subscribe()` tested `running` on entry, but it can block for
            // seconds on txLock behind a slow write — long enough for stop() to time out its heartbeat
            // join and complete teardown. Without this, a late re-subscribe arms a generation AFTER the
            // client is stopped: the session layer gets told to attach renderers to a dead client, and
            // nothing will ever retire them because stop() has already run.
            if (!running.get()) {
                log.w("armLanes after stop — refusing (late re-subscribe raced teardown)")
                return
            }
            val l =
                OcbmAvLanes(
                    log = log,
                    onKeyframeNeeded = { requestKeyframe() },
                    onMetadata = { m, p -> onMetadata?.invoke(m, p) },
                    onVideoKeyed = { if (videoKeyedThisGeneration.compareAndSet(false, true)) onSessionKeyed?.invoke() },
                )
            lanes = l
            log.i("A/V lanes armed")
            val armed = runCatching { onLanesArmed?.invoke(l) }
            if (armed.isFailure) {
                // The session layer failed to attach consumers. Leaving the generation armed would let
                // dispatch fill pipes nobody drains, and SeamPipe.write would then park the USB read
                // thread forever — taking every channel down. Retire it and treat the link as dead:
                // a session that cannot render is not recoverable by retrying frames at it.
                log.e("onLanesArmed threw (${armed.exceptionOrNull()?.javaClass?.simpleName}) — retiring")
                lanes = null
                Thread({ runCatching { l.close() } }, "ocbm-lanes-close").apply { isDaemon = true }.start()
                announceLinkDead("A/V consumers failed to start")
            }
        }
    }

    private fun retireLanes(why: String) {
        val l = synchronized(lanesLock) { lanes.also { lanes = null } } ?: return
        log.i("retiring A/V lanes — $why")
        runCatching { onLanesRetired?.invoke() }
        // close() joins consumer threads, so never call it from a consumer or the read thread would be
        // waiting on work it is itself blocking. Retirement is driven from the CTRL path, which is the
        // read thread — so hand the close off rather than joining inline.
        Thread({ runCatching { l.close() } }, "ocbm-lanes-close").apply { isDaemon = true }.start()
    }

    // ---- wire helpers ---------------------------------------------------------------------------

    /**
     * Frame and write, with sequence assignment INSIDE the lock.
     *
     * `seq` being atomic is not enough on its own: two threads could each take a number and then race
     * into `writeBulk`, putting frame N on the wire after N+1. Nothing validates `seq` today (it is
     * debug-only and outside the header checksum), but a monotonic wire order costs one lock on a path
     * that is already doing a USB transfer, and it makes a capture readable.
     */
    private fun sendSync(
        channel: Int,
        payload: ByteArray,
    ): Boolean =
        synchronized(txLock) {
            transport.writeBulk(Framing.frame(channel, Ocbm.F_BOTH, seq.getAndIncrement(), payload))
        }

    private fun send(
        channel: Int,
        payload: ByteArray,
    ): Boolean = sendSync(channel, payload)

    private val txLock = Any()

    /**
     * Identity of the host SESSION this client belongs to, sent in [Ocbm.CT_HELLO].
     *
     * Deliberately settable rather than per-client: the contract is one client per USB session, so a
     * client-scoped value would change on every reattach and the box would re-arm projection for a
     * mere USB blip — a ~45 s rebuild instead of a warm reuse. The owner (one `CarlinkManager`) holds
     * it stable across the clients it builds, so "same nonce" means "same host, reattaching" and
     * "different nonce" means "the previous host is gone".
     *
     * 0 = not supplied; the box then behaves exactly as it did before this existed.
     */
    @Volatile var instanceNonce: Int = 0

    fun start() {
        if (stopped) {
            log.e("start() on a stopped client — construct a fresh transport + client")
            return
        }
        if (!running.compareAndSet(false, true)) return
        transport.setReadHandler { data, len ->
            readThread = Thread.currentThread()
            lastInNs = System.nanoTime()
            bytesIn += len
            reasm.push(data, len)
            while (true) {
                val f = reasm.next() ?: break
                framesIn++
                dispatchChannel = f.channel
                dispatchSinceNs = System.nanoTime()
                dispatch(f)
                dispatchSinceNs = 0L
            }
        }
        // The transport's own word for how the link ended, where it has one (the Wi-Fi link's: who ended it and why).
        transport.setDeadHandler { announceLinkDead(transport.howItEnded ?: "read loop died") }
        // A stall the Wi-Fi link survived: on the read thread, before the burst of what the box queued meanwhile, so the
        // audio's catch-up judges that burst (OcbmAvLanes.onLinkStall). USB's transports never call it.
        transport.stallHandler = { silenceMs -> lanes?.onLinkStall(silenceMs) }
        startTx()
        transport.start()
    }

    /**
     * Route one frame on the transport thread. A/V seams reassemble here and hand complete units to
     * their bounded playback pipes. The app's video pipe sheds under load so audio can keep moving.
     *
     * Safe because `Reassembler.next()` hands out an owned copy — only the transport's own read buffer
     * is reused, and `push` copies it synchronously.
     */
    private fun dispatch(f: OcbmFrame) {
        when (f.channel) {
            Ocbm.CH_CTRL -> handleCtrl(f.payload, replay = f.flags.toInt() and Ocbm.F_REPLAY.toInt() != 0)
            Ocbm.CH_MGMT -> mgmtQ.offer(f.payload)
            Ocbm.CH_VIDEO -> lanes?.feedVideo(f.payload) ?: dropAv(f)
            Ocbm.CH_MEDIA_AUDIO -> lanes?.feedMedia(f.payload) ?: dropAv(f)
            Ocbm.CH_ALT_AUDIO -> lanes?.feedVoice(f.payload) ?: dropAv(f)
            Ocbm.CH_METADATA, Ocbm.CH_TUNNEL -> feedSeam(f)
            // No cluster display is advertised (altVideoStreams: []), so the box never encodes this.
            // Counted rather than decoded, so a surprise stream is visible instead of a log flood.
            Ocbm.CH_ALT_VIDEO -> altVideoFrames++
            Ocbm.CH_LOG -> onBoxLog?.invoke(BoxLogEntries.parse(f.payload))
            else -> dropAv(f)
        }
    }

    /** The two plaintext seams: the metadata one (per A/V generation) and route A's tunnel (as long as this client). */
    private fun feedSeam(f: OcbmFrame) {
        if (f.channel == Ocbm.CH_TUNNEL) tunnelSeam.feed(f.payload) else lanes?.feedMetadata(f.payload) ?: dropAv(f)
    }

    // ---- stall diagnosis ------------------------------------------------------------------------

    @Volatile private var readThread: Thread? = null

    @Volatile private var lastInNs = 0L

    /** When the frame being dispatched now started, or 0 between frames. */
    @Volatile private var dispatchSinceNs = 0L

    @Volatile private var dispatchChannel = -1

    /**
     * Where the read side is, for the log when the heartbeat stops getting through. On the 2026-11-02 bench
     * the link stalled three times and nothing said which side stopped first: the adapter blocks in its
     * USB write when nobody reads, and then it reads nothing either. This line says whether Carlink's read
     * thread was parked in a frame's dispatch (and where), or waiting for bytes that never came.
     */
    fun stallSnapshot(nowNs: Long = System.nanoTime()): String {
        val since = dispatchSinceNs
        val reader =
            if (since != 0L) "in ${Ocbm.channelName(dispatchChannel)} dispatch for ${(nowNs - since) / NANOS_PER_MS} ms" else "waiting for bytes"
        val lastIn = lastInNs.takeIf { it != 0L }?.let { "${(nowNs - it) / NANOS_PER_MS} ms ago" } ?: "never"
        val at =
            readThread
                ?.stackTrace
                ?.take(STALL_STACK_FRAMES)
                ?.joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        val transportState = transport.diagnostics().ifEmpty { null }?.let { "; $it" } ?: ""
        return "last bytes from the adapter $lastIn; read thread $reader; tx queue ${txQ.size}$transportState" +
            (at?.let { "; read thread at $it" } ?: "")
    }

    @Volatile var altVideoFrames = 0L
        private set

    /** Count an unroutable frame and say so at most once a second — 60 fps of video is a log flood. */
    private fun dropAv(f: OcbmFrame) {
        avDropped[f.channel] = (avDropped[f.channel] ?: 0L) + 1
        val now = System.nanoTime()
        if (now - lastAvDropLogNs < 1_000_000_000L) return
        lastAvDropLogNs = now
        val why = if (lanes == null) "no session armed" else "unhandled channel"
        log.w(
            "<< dropped ${Ocbm.channelName(f.channel)} (${f.payload.size}B) — $why " +
                "(total on this channel=${avDropped[f.channel]})",
        )
    }

    private fun handleCtrl(
        pl: ByteArray,
        replay: Boolean = false,
    ) {
        if (pl.isEmpty()) return
        when (pl[0]) {
            Ocbm.CT_HELLO_ACK -> {
                if (pl.size >= 6) {
                    caps = (pl[2].toInt() and 0xFF) or ((pl[3].toInt() and 0xFF) shl 8) or
                        ((pl[4].toInt() and 0xFF) shl 16) or ((pl[5].toInt() and 0xFF) shl 24)
                    if (pl.size >= 7) activeMode = pl[6]
                    helloAcked = true
                    ctrlQ.offer(pl)
                }
            }
            Ocbm.CT_SETTIME -> ctrlQ.offer(pl)
            Ocbm.CT_SESSION_EVENT -> {
                if (pl.size >= 2) {
                    val sev = pl[1]
                    lastSessionEvent = sev
                    log.i("<< SESSION_EVENT ${Ocbm.sevName(sev)}")
                    when (sev) {
                        Ocbm.SEV_HOST_GONE -> {
                            // The box has cleared its own subscribed flag and will ignore our
                            // heartbeats until a fresh SUBSCRIBE. Retire this A/V generation FIRST:
                            // a partial seam message left across the boundary would otherwise be
                            // interpreted against the next session's key, and a fresh generation also
                            // gives the renderer a fresh consume() that re-arms its keyframe gate.
                            retireLanes("box declared us gone")
                            subscribed = false
                            log.w("!! box dropped us — re-subscribing on the next heartbeat tick")
                            onHostPresence?.invoke(false)
                        }
                        Ocbm.SEV_HOST_PRESENT -> onHostPresence?.invoke(true)
                        Ocbm.SEV_PHONE_PRESENT -> {
                            phonePresent = true
                            onPhonePresence?.invoke(true)
                        }
                        Ocbm.SEV_PHONE_ABSENT -> {
                            phonePresent = false
                            onPhonePresence?.invoke(false)
                        }
                        else -> Unit
                    }
                    onSessionEvent?.invoke(sev)
                }
            }
            Ocbm.CT_UPLINK -> {
                if (pl.size >= 7) {
                    val on = (pl[1].toInt() and 0xFF) != 0
                    val rate =
                        (pl[2].toInt() and 0xFF) or ((pl[3].toInt() and 0xFF) shl 8) or
                            ((pl[4].toInt() and 0xFF) shl 16) or ((pl[5].toInt() and 0xFF) shl 24)
                    val ch = pl[6].toInt() and 0xFF
                    // Byte 7 (additive, lib.rs CT_UPLINK): the uplink codec — 0 PCM (4, mSBC, is retired). A 7-byte
                    // gate from an older box is PCM; OFF carries no format at all.
                    val codec = if (pl.size >= 8) pl[7].toInt() and 0xFF else 0
                    log.i("<< UPLINK ${if (on) "ON" else "OFF"} ${rate}Hz ${ch}ch codec=$codec (mic gate)")
                    uplinkOn = on
                    uplinkRate = if (on) rate else 0
                    uplinkChannels = if (on) ch else 0
                    uplinkCodec = if (on) codec else 0
                    onUplinkGate?.invoke(on, uplinkRate, uplinkChannels, uplinkCodec)
                }
            }
            Ocbm.CT_PHONE_IDENT -> {
                val json = if (pl.size > 1) String(pl, 1, pl.size - 1, Charsets.UTF_8).trim() else ""
                lastPhoneIdentity = json
                log.i(if (json.isEmpty()) "<< PHONE_IDENT cleared" else "<< PHONE_IDENT updated")
                onPhoneIdentity?.invoke(json, replay)
            }
            Ocbm.CT_BT_PHASE -> {
                if (pl.size >= 2) {
                    val p = pl[1]
                    lastBtPhase = p
                    log.i("<< BT_PHASE ${Ocbm.btpName(p)}")
                    onBtPhase?.invoke(p)
                }
            }
            Ocbm.CT_PAIRING_CODE -> {
                val code = if (pl.size > 1) String(pl, 1, pl.size - 1, Charsets.US_ASCII).trim() else ""
                log.i(if (code.isEmpty()) "<< PAIRING_CODE cleared" else "<< PAIRING_CODE received")
                onPairingCode?.invoke(code)
            }
            Ocbm.CT_PROJ_MODE -> {
                if (pl.size >= 2) {
                    val m = pl[1]
                    lastProjMode = m
                    log.i("<< PROJ_MODE ${Ocbm.pmName(m)}" + if (replay) " (replay)" else "")
                    onProjMode?.invoke(m, replay)
                }
            }
            Ocbm.CT_BOX_HEALTH -> {
                if (pl.size >= 2) {
                    val f = pl[1].toInt() and 0xFF
                    lastBoxHealth = f
                    boxHealthKnown = true
                    log.i("<< BOX_HEALTH ${Ocbm.bhString(f)}")
                    onBoxHealth?.invoke(f)
                }
            }
            else -> log.i("<< CTRL unknown type 0x%02x (${pl.size}B)".format(pl[0]))
        }
    }

    // ---- uplink (CH_INPUT / CH_MIC) --------------------------------------------------------------

    private class Tx(
        val channel: Int,
        val payload: ByteArray,
    )

    /**
     * Bounded hand-off for the high-rate and UI-thread senders.
     *
     * `writeBulk` can park for its full 2 s timeout, so a touch dispatched straight from the UI thread
     * is an ANR waiting to happen. Everything here is drained by one `ocbm-tx` thread that calls the
     * same [sendSync] — so there is still exactly one lock and one wire order, and a caller never
     * blocks. A full queue drops and counts; dropping a touch beats freezing the UI.
     */
    private val txQ = java.util.concurrent.ArrayBlockingQueue<Tx>(256)
    private var txThread: Thread? = null

    @Volatile var txDropped = 0L
        private set

    private var lastInputDropLogNs = 0L
    private var inputDropCount = 0L

    /**
     * Write one logical payload, splitting it into `MIC_CHUNK` frames if needed — **holding [txLock]
     * across the whole split** so no other sender can interleave a frame into the middle of it.
     *
     * This is what makes a mic buffer atomic on the wire. Chunking at the *enqueue* side could not:
     * a check-then-act against the queue's remaining capacity races any other producer (a UI touch is
     * enough), so the tail chunks could be dropped after the head was already committed — a torn PCM
     * buffer, which is precisely what the all-or-nothing wording promised to prevent.
     */
    private fun sendOversize(
        channel: Int,
        payload: ByteArray,
    ): Boolean {
        if (payload.size <= Ocbm.MIC_CHUNK) return sendSync(channel, payload)
        synchronized(txLock) {
            var i = 0
            while (i < payload.size) {
                val end = minOf(i + Ocbm.MIC_CHUNK, payload.size)
                // sendSync re-enters the same reentrant monitor; the point is that no OTHER thread can
                // take it between chunks.
                if (!sendSync(channel, payload.copyOfRange(i, end))) return false
                i = end
            }
        }
        return true
    }

    private fun startTx() {
        if (txThread?.isAlive == true) return
        val t =
            Thread({
                while (running.get()) {
                    val item =
                        try {
                            txQ.poll(100, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            null
                        }
                    if (item != null) sendOversize(item.channel, item.payload)
                }
            }, "ocbm-tx")
        t.isDaemon = true
        txThread = t
        t.start()
    }

    /** Queue one frame. Returns false if it was dropped (not subscribed, or the queue is full). */
    private fun enqueue(
        channel: Int,
        payload: ByteArray,
        what: String,
    ): Boolean {
        if (!subscribed) {
            noteInputDrop(what)
            return false
        }
        if (!txQ.offer(Tx(channel, payload))) {
            txDropped++
            noteInputDrop("$what (tx queue full)")
            return false
        }
        return true
    }

    /** An input the client swallowed used to vanish silently. Count every one, log at most 1/s. */
    private fun noteInputDrop(what: String) {
        inputDropCount++
        val now = System.nanoTime()
        if (now - lastInputDropLogNs < 1_000_000_000L) return
        lastInputDropLogNs = now
        log.w("input dropped — no session: $what (total=$inputDropCount)")
    }

    /**
     * One touch point. `nx`/`ny` are normalized 0..1; the box scales them to the resolution it
     * advertised, so the host never needs to know the panel size.
     */
    fun sendTouch(
        phase: Byte,
        nx: Float,
        ny: Float,
        finger: Int = 0,
    ): Boolean {
        val xi = (nx.coerceIn(0f, 1f) * 65535f).toInt().coerceIn(0, 65535)
        val yi = (ny.coerceIn(0f, 1f) * 65535f).toInt().coerceIn(0, 65535)
        val p =
            byteArrayOf(
                Ocbm.INPUT_TOUCH,
                phase,
                (xi and 0xFF).toByte(),
                ((xi ushr 8) and 0xFF).toByte(),
                (yi and 0xFF).toByte(),
                ((yi ushr 8) and 0xFF).toByte(),
                (finger and 0xFF).toByte(),
            )
        return enqueue(Ocbm.CH_INPUT, p, "touch")
    }

    /** Tap a media-transport button on the advertised uid-2 HID; the box completes press+release. */
    fun sendMediaButton(index: Byte): Boolean = enqueue(Ocbm.CH_INPUT, byteArrayOf(Ocbm.INPUT_MEDIA_BTN, index), "media button $index")

    /** Send a mapped `/command`; the box owns the encrypted event channel and does the dispatch. */
    fun sendCommand(
        cmd: Byte,
        vararg args: Byte,
    ): Boolean = enqueue(Ocbm.CH_INPUT, byteArrayOf(Ocbm.INPUT_COMMAND, cmd) + args, "command 0x%02x".format(cmd))

    /**
     * Siri is a HOLD over `/command requestSiri` — `CMD_SIRI_DOWN` on press, `CMD_SIRI_UP` on release
     * (`siriAction` 2/3, integer enum). The bare `CMD_REQUEST_SIRI` is deprecated and iOS ignores it.
     * Both go through the one tx queue, so a DOWN/UP pair enqueued back-to-back keeps wire order.
     */
    fun sendSiriDown(): Boolean = sendCommand(Ocbm.CMD_SIRI_DOWN)

    fun sendSiriUp(): Boolean = sendCommand(Ocbm.CMD_SIRI_UP)

    /** A plain Siri tap — the pair with no gap, exactly what the macOS host's `siriPress()` sends. */
    fun sendSiriPress(): Boolean = sendSiriDown() and sendSiriUp()

    /** Global night mode — one input alongside iOS's own logic, not a per-display override. */
    fun sendNightMode(on: Boolean): Boolean = sendCommand(Ocbm.CMD_NIGHT_MODE, if (on) 1 else 0)

    /**
     * `requestUI` with a URL: bring that CarPlay app forward on the main screen (`CMD_REQUEST_UI_URL`).
     * False, with nothing sent, for an empty URL or one over [Ocbm.REQUEST_UI_URL_MAX] bytes — the
     * box would refuse it anyway.
     */
    fun sendRequestUiUrl(url: String): Boolean {
        val bytes = url.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > Ocbm.REQUEST_UI_URL_MAX) {
            log.w("requestUI url refused: ${bytes.size} B (1..${Ocbm.REQUEST_UI_URL_MAX})")
            return false
        }
        return enqueue(Ocbm.CH_INPUT, byteArrayOf(Ocbm.INPUT_COMMAND, Ocbm.CMD_REQUEST_UI_URL) + bytes, "command 0x12 requestUI $url")
    }

    /** Explicit per-display appearance. Silently ignored unless the pushed config advertised it. */
    fun sendAppearance(
        dark: Boolean,
        isMap: Boolean,
        stream: Byte = Ocbm.APPEARANCE_STREAM_MAIN,
    ): Boolean =
        sendCommand(
            if (isMap) Ocbm.CMD_MAP_APPEARANCE else Ocbm.CMD_UI_APPEARANCE,
            stream,
            if (dark) Ocbm.APPEARANCE_MODE_DARK else Ocbm.APPEARANCE_MODE_LIGHT,
        )

    fun sendNav(nav: Byte): Boolean = enqueue(Ocbm.CH_INPUT, byteArrayOf(Ocbm.INPUT_NAV, nav), "nav $nav")

    /**
     * `[INPUT_TELEPHONY][buttonIndex u8]` on CH_INPUT -> the box taps the uid-5 telephony HID (report then
     * release). Indices are `Ocbm.TEL_*`; DTMF digit d is `TEL_DIGIT0 + d`. Non-blocking (tx queue);
     * false = dropped (not subscribed or queue full).
     */
    fun sendTelephony(index: Byte): Boolean = enqueue(Ocbm.CH_INPUT, byteArrayOf(Ocbm.INPUT_TELEPHONY, index), "telephony $index")

    /** One NMEA sentence of the head unit's GPS (`INPUT_LOCATION`, [com.carlink.car.CarGpsFeed]). Non-blocking, any thread. */
    fun sendLocation(sentence: String): Boolean = enqueue(Ocbm.CH_INPUT, byteArrayOf(Ocbm.INPUT_LOCATION) + sentence.toByteArray(Charsets.US_ASCII), "location")

    /** The car's status values, `[id][value]…` (`INPUT_VEHICLE_STATUS`, [com.carlink.car.VehicleStatusFeed]). Non-blocking, any thread. */
    fun sendVehicleStatus(values: ByteArray): Boolean = enqueue(Ocbm.CH_INPUT, byteArrayOf(Ocbm.INPUT_VEHICLE_STATUS) + values, "vehicle status")

    /**
     * `[INPUT_DATASTREAM][stream u32 LE][JSON]` on CH_INPUT -> the box sends the message to the phone on that shared
     * DataStream (route A's answers, [com.carlink.video.VideoPlayback]). False = dropped: not subscribed, the queue
     * full, or the JSON over [Ocbm.MAX_INPUT_DATASTREAM].
     */
    fun sendDataStream(
        stream: Int,
        json: String,
    ): Boolean {
        val body = json.toByteArray(Charsets.UTF_8)
        if (body.size > Ocbm.MAX_INPUT_DATASTREAM) {
            noteInputDrop("data stream $stream (${body.size} B, over ${Ocbm.MAX_INPUT_DATASTREAM})")
            return false
        }
        val p =
            ByteBuffer
                .allocate(1 + 4 + body.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put(Ocbm.INPUT_DATASTREAM)
                .putInt(stream)
                .put(body)
                .array()
        return enqueue(Ocbm.CH_INPUT, p, "data stream $stream")
    }

    /**
     * `[INPUT_TUNNEL][op][id][data]` on CH_INPUT: open, write to or close route A's tunnel [id] to the phone's proxy
     * ([com.carlink.video.proxy.Tunnels]). False = dropped: not subscribed, the queue full, or the data over
     * [Ocbm.MAX_INPUT_TUNNEL].
     */
    fun sendTunnel(
        op: Byte,
        id: Int,
        data: ByteArray,
    ): Boolean {
        if (data.size > Ocbm.MAX_INPUT_TUNNEL) {
            noteInputDrop("tunnel $id (${data.size} B, over ${Ocbm.MAX_INPUT_TUNNEL})")
            return false
        }
        val p = ByteArray(3 + data.size)
        p[0] = Ocbm.INPUT_TUNNEL
        p[1] = op
        p[2] = id.toByte()
        data.copyInto(p, 3)
        return enqueue(Ocbm.CH_INPUT, p, "tunnel $id")
    }

    private val lastKeyframeReqNs =
        java.util.concurrent.atomic
            .AtomicLong(0)
    private val lastAltKeyframeReqNs =
        java.util.concurrent.atomic
            .AtomicLong(0)

    /**
     * Ask the box to pull an IDR from iOS.
     *
     * Throttled, and that is load-bearing: `VideoSeam.onGap` fires per sequence gap AND per decrypt
     * failure, so a wrong key produces one call per frame — 60/s — while a single IDR repaints the
     * whole screen anyway.
     */
    fun requestKeyframe(): Boolean = throttledKeyframe(lastKeyframeReqNs, Ocbm.INPUT_KEYFRAME, "keyframe")

    /** The cluster lane has its own counter so a main gap and an alt gap can't suppress each other. */
    fun requestAltKeyframe(): Boolean = throttledKeyframe(lastAltKeyframeReqNs, Ocbm.INPUT_KEYFRAME_ALT, "keyframe-alt")

    private fun throttledKeyframe(
        stamp: java.util.concurrent.atomic.AtomicLong,
        op: Byte,
        what: String,
    ): Boolean {
        val now = System.nanoTime()
        val prev = stamp.get()
        if (now - prev < Ocbm.KEYFRAME_MIN_INTERVAL_MS * 1_000_000L) return false
        if (!stamp.compareAndSet(prev, now)) return false
        return enqueue(Ocbm.CH_INPUT, byteArrayOf(op), what)
    }

    /**
     * Ship captured mic PCM (S16LE at the gate's negotiated rate/channels).
     *
     * CH_MIC is a boundary-less byte stream, so an oversize buffer is split into `MIC_CHUNK` frames —
     * but the split happens on the **tx thread** ([sendOversize]), not here. One buffer therefore
     * occupies exactly ONE queue slot and is written under a single [txLock] hold, so it is atomic in
     * both senses: it cannot be partly-enqueued-then-dropped, and no other sender's frame can land in
     * the middle of it.
     *
     * Chunking at the enqueue side could not give either guarantee — a capacity check followed by a
     * loop of offers races any other producer (one UI touch is enough), which would commit the head of
     * a buffer and drop its tail.
     */
    fun sendMicPcm(
        pcm: ByteArray,
        off: Int = 0,
        len: Int = pcm.size,
    ): Boolean {
        if (len <= 0) return true
        return enqueue(Ocbm.CH_MIC, pcm.copyOfRange(off, off + len), "mic pcm")
    }

    /** Mid-session radio kill switch (docs/carplay/04_CAPABILITIES_AND_CONFIG.md radio gating). Blocking; call off the main thread. */
    fun setRadios(on: Boolean): Boolean = send(Ocbm.CH_CTRL, byteArrayOf(Ocbm.CT_RADIO, if (on) 1 else 0))

    /**
     * `[CT_PAIR_CONFIRM][accept]` — the user's answer to a `CT_PAIRING_CODE` prompt (1 = the codes
     * match, pair; 0 = cancel). ocbmd relays it to btd's control port as `pair_answer`. Blocking;
     * call off the main thread. Deliberately NOT gated on `subscribed`: the box only publishes a
     * code to a subscribed host, so the guard could only refuse an answer the user really gave.
     */
    fun sendPairConfirm(accept: Boolean): Boolean {
        val ok = send(Ocbm.CH_CTRL, byteArrayOf(Ocbm.CT_PAIR_CONFIRM, if (accept) 1 else 0))
        log.i(">> CT_PAIR_CONFIRM ${if (accept) "PAIR" else "CANCEL"}${if (ok) "" else " (write FAILED)"}")
        return ok
    }

    // ---- bring-up -------------------------------------------------------------------------------

    /**
     * Send CT_HELLO and wait for CT_HELLO_ACK, retransmitting on the reference cadence (500 ms for
     * the first 15 s, then 2 s). Every non-ACK frame arriving meanwhile is discarded by [dispatch].
     *
     * [untilLinkDead]: give up as soon as the transport has died. The Wi-Fi link's box refuses a host it won't take by
     * closing the connection, so there is nothing to wait out; the USB path keeps its full wait (false).
     */
    fun hello(
        timeoutMs: Long = HELLO_TIMEOUT_MS,
        untilLinkDead: Boolean = false,
    ): Boolean {
        ctrlQ.clear()
        // The trailing 4 bytes are the HOST INSTANCE NONCE (u32 LE). See Ocbm.CT_HELLO: it is how the
        // box tells one host PROCESS from another. Without it, a host killed without CT_STOP leaves the
        // box `present`, and a relaunch inside the heartbeat grace keeps the box's liveness stamp fresh
        // from the NEW process — so the box never re-arms projection and the session comes up with no
        // A/V. 0 means "not supplied", which the box treats as its old behaviour.
        val inst = instanceNonce
        val hi =
            byteArrayOf(
                Ocbm.CT_HELLO,
                Ocbm.VERSION,
                (inst and 0xFF).toByte(),
                ((inst ushr 8) and 0xFF).toByte(),
                ((inst ushr 16) and 0xFF).toByte(),
                ((inst ushr 24) and 0xFF).toByte(),
            )
        val deadline = System.currentTimeMillis() + timeoutMs
        val fastUntil = System.currentTimeMillis() + 15_000
        var attempt = 0
        while (running.get() && System.currentTimeMillis() < deadline) {
            attempt++
            // A single failed write must NOT abort bring-up: right after a box reboot the gadget is
            // re-enumerating and the first write(s) can fail while a retry 500 ms later succeeds.
            if (!send(Ocbm.CH_CTRL, hi)) {
                log.w(">> CT_HELLO write failed (attempt $attempt) — retrying")
            } else if (attempt == 1) {
                log.i(">> CT_HELLO (v${Ocbm.VERSION})")
            }
            val waitMs = if (System.currentTimeMillis() < fastUntil) 500L else 2000L
            val end = System.currentTimeMillis() + waitMs
            while (System.currentTimeMillis() < end) {
                if (untilLinkDead && linkDeadAnnounced.get()) {
                    log.w("!! the link ended before CT_HELLO_ACK (attempt $attempt)")
                    return false
                }
                val pl = ctrlQ.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (pl.isNotEmpty() && pl[0] == Ocbm.CT_HELLO_ACK) {
                    log.i(
                        "<< CT_HELLO_ACK v${pl[1]} caps=0x%08x [%s] mode=%s"
                            .format(
                                caps,
                                Ocbm.capsString(caps),
                                if (activeMode == Ocbm.MODE_CONSOLE) "CONSOLE" else "PROJECTION",
                            ),
                    )
                    return true
                }
            }
        }
        log.e("!! no CT_HELLO_ACK within ${timeoutMs}ms after $attempt attempts")
        return false
    }

    /** Push the wall clock. The box has no RTC battery; do this on every connect. */
    fun setTime(timeoutMs: Long = 2000): Boolean {
        val secs = System.currentTimeMillis() / 1000
        val pl = ByteArray(9)
        pl[0] = Ocbm.CT_SETTIME
        for (i in 0 until 8) pl[1 + i] = ((secs shr (8 * i)) and 0xFF).toByte()
        ctrlQ.clear()
        if (!send(Ocbm.CH_CTRL, pl)) return false
        log.i(">> CT_SETTIME $secs (${java.util.Date(secs * 1000)})")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val r = ctrlQ.poll(100, TimeUnit.MILLISECONDS) ?: continue
            if (r.isNotEmpty() && r[0] == Ocbm.CT_SETTIME && r.size >= 10) {
                val ok = r[9] == 0.toByte()
                log.i("<< CT_SETTIME ack status=${r[9]} (${if (ok) "applied" else "settimeofday FAILED"})")
                return ok
            }
        }
        log.w("!! no CT_SETTIME ack — continuing anyway")
        return false
    }

    /**
     * The presence latch. The payload is `[0x10]` followed by the config blob VERBATIM — no length
     * prefix, no terminator; the frame length is the only delimiter. An empty blob is legal and
     * means "subscribe, box defaults".
     */
    fun subscribe(config: ByteArray): Boolean {
        // Record the blob BEFORE the gates. If this lands after them, a subscribe refused pre-ACK
        // leaves configBlob empty, and a later heartbeat-driven re-subscribe then pushes an EMPTY
        // config — a live session on box defaults (1920x720, no HEVC) with no error anywhere.
        configBlob = config
        if (!running.get()) {
            log.w("subscribe after stop — refusing (would re-latch the box)")
            return false
        }
        // Gate on the handshake. Subscribing before the box has ACKed leaves it uncommanded while we
        // believe otherwise, and — now that A/V is routed — would arm the lanes for a session whose
        // key exchange has not happened.
        if (!helloAcked) {
            log.w("subscribe before CT_HELLO_ACK — refusing")
            return false
        }
        val pl = ByteArray(1 + config.size)
        pl[0] = Ocbm.CT_SUBSCRIBE
        System.arraycopy(config, 0, pl, 1, config.size)
        if (!send(Ocbm.CH_CTRL, pl)) {
            log.e(">> CT_SUBSCRIBE write FAILED")
            return false
        }
        subscribed = true
        armLanes()
        // What the box makes of it depends on its state, which this side can't see: a fresh attach raises presence and
        // wakes the radios, while a re-attach inside its heartbeat grace keeps the live session (and re-keys its A/V).
        log.i(">> CT_SUBSCRIBE (${config.size}B config) — wakes the radios on a fresh attach; a re-attach keeps the live session")
        if (config.isNotEmpty()) {
            config
                .toString(Charsets.UTF_8)
                .trim()
                .lines()
                .filterNot { it.trimStart().startsWith("imageBase64:") }
                .forEach { log.i("     | $it") }
        }
        return true
    }

    /** Start the 1 Hz beat. If we are un-subscribed, the tick re-SUBSCRIBEs instead (it also stamps liveness). */
    fun startHeartbeat() {
        // isAlive, not != null: the loop nulls the field on exit (below), so a heartbeat that ended on
        // a spurious interrupt can be restarted instead of refusing forever.
        if (heartbeatThread?.isAlive == true) return
        val t =
            Thread({
                var writeFailures = 0
                var resubBackoff = 0L
                var nextResubAt = 0L
                // Consecutive healthy ticks while subscribed. The backoff clears only after the link
                // has held for this long — see the comment at the reset site.
                var stableTicks = 0
                val stableTicksToClear = 30
                try {
                    while (running.get()) {
                        try {
                            Thread.sleep(Ocbm.HEARTBEAT_MS)
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (!running.get()) break
                        if (subscribed) {
                            // Check the write result — it is the liveness signal. On a box reboot / gadget
                            // stall every write fails; declare the link dead rather than looking healthy
                            // forever with a hung session.
                            if (send(Ocbm.CH_CTRL, byteArrayOf(Ocbm.CT_HEARTBEAT))) {
                                writeFailures = 0
                                // Do NOT clear the backoff just because a write succeeded. A successful
                                // USB write says nothing about whether the box ACCEPTED the subscription,
                                // and clearing it here made the escalation unreachable: re-subscribe ->
                                // one good heartbeat -> backoff reset -> HOST_GONE -> immediate re-latch,
                                // steady state ~2 s forever. That is precisely the rapid down/up edge
                                // pattern that trips the supervisor's flap detector and escalates to an
                                // ocbmd restart and then a full box reboot. Only a SUSTAINED subscription
                                // is evidence the link is healthy.
                                if (resubBackoff != 0L && ++stableTicks >= stableTicksToClear) {
                                    log.i("link stable for ${stableTicksToClear}s — clearing re-subscribe backoff")
                                    resubBackoff = 0L
                                    nextResubAt = 0L
                                    stableTicks = 0
                                }
                            } else if (run {
                                    stableTicks = 0
                                    // The first failure says where the read side is; by the fifth the
                                    // picture may have moved (bench 2026-11-02).
                                    if (++writeFailures == 1) log.w("!! heartbeat write failed — ${stallSnapshot()}")
                                    writeFailures
                                } >= 5
                            ) {
                                // stableTicks resets here so "consecutive healthy ticks" is actually
                                // consecutive. Without it, 29 good ticks then a burst of failures then
                                // one good tick still reaches 30 and clears the backoff, on a link that
                                // demonstrably glitched seconds earlier.
                                log.e("!! heartbeat write failed ${writeFailures}x — link presumed dead; ${stallSnapshot()}")
                                // FATAL, and deliberately NOT signalled as SEV_HOST_GONE: that event means
                                // a recoverable box-side drop the backoff above handles by itself, and a
                                // session layer that cannot tell the two apart either tears down on a
                                // recoverable blip or waits forever on a dead pipe. Retire the lanes first
                                // so the renderers release their codecs, then say so exactly once.
                                retireLanes("heartbeat writes failing")
                                subscribed = false
                                announceLinkDead("heartbeat write failed ${writeFailures}x")
                                break
                            }
                        } else {
                            // HOST_GONE recovery WITH backoff: re-latching at 1 Hz produces rapid down/up
                            // edges that trip the box supervisor's flap detector (-> ocbmd restart -> full
                            // box reboot). Space attempts out: 2s, 4s, 8s, capped at 15s.
                            stableTicks = 0
                            val now = System.currentTimeMillis()
                            if (now >= nextResubAt) {
                                log.i(">> re-CT_SUBSCRIBE (recovering from HOST_GONE, backoff=${resubBackoff}ms)")
                                // Count re-subscribe write failures too. Without this the link-dead
                                // detector has a hole: a dead or halted OUT endpoint while IN merely
                                // idles produces no writeFailures (they are only counted in the
                                // subscribed branch) and no read-loop death (an idle IN returns -1 only
                                // after its full timeout, which is classified as idle, not gone) — so
                                // the session spins in silent re-SUBSCRIBE retries forever and
                                // onLinkDead never fires.
                                if (subscribe(configBlob)) {
                                    writeFailures = 0
                                } else if (++writeFailures >= 5) {
                                    log.e("!! re-SUBSCRIBE write failed ${writeFailures}x — link presumed dead")
                                    retireLanes("re-subscribe writes failing")
                                    announceLinkDead("re-SUBSCRIBE write failed ${writeFailures}x")
                                    break
                                }
                                resubBackoff = if (resubBackoff == 0L) 2000L else (resubBackoff * 2).coerceAtMost(15_000L)
                                nextResubAt = now + resubBackoff
                            }
                        }
                    }
                } finally {
                    heartbeatThread = null
                }
            }, "ocbm-heartbeat")
        t.isDaemon = true
        heartbeatThread = t
        t.start()
        log.i(">> heartbeat started at ${Ocbm.HEARTBEAT_MS}ms (box watchdog is ${Ocbm.HEARTBEAT_GRACE_MS}ms)")
    }

    // ---- CH_MGMT --------------------------------------------------------------------------------

    /** Hears every MGMT_INFO, whoever asked for it, so the adapter's name follows its latest answer (31 Oct). */
    @Volatile var onInfo: ((json: String) -> Unit)? = null

    /** MGMT_GET_INFO → MGMT_INFO, whose payload is UTF-8 JSON running to the end of the frame; [onInfo] hears it too. */
    fun mgmtGetInfo(timeoutMs: Long = MGMT_ANSWER_MS): String? {
        val pl = mgmtExchange(byteArrayOf(Ocbm.MGMT_GET_INFO), timeoutMs) { it.isNotEmpty() && it[0] == Ocbm.MGMT_INFO } ?: return null
        val json = String(pl, 1, pl.size - 1, Charsets.UTF_8)
        onInfo?.invoke(json)
        return json
    }

    /** Any of the action verbs; returns the status byte from MGMT_ACK (0 ok, 1 error), null with no answer. */
    fun mgmtAction(
        verb: Byte,
        arg: ByteArray = ByteArray(0),
        timeoutMs: Long = MGMT_ANSWER_MS,
    ): Int? = mgmtAnswer(verb, arg, timeoutMs)?.let { it[2].toInt() }

    /**
     * An action verb's whole MGMT_ACK payload, `[MGMT_ACK][verb][status]` and whatever follows (MGMT_WIFI_LINK v2's
     * answer carries the adapter's own Wi-Fi network: [WifiLinkProvisioning.answer]); null with no answer. The log names
     * the verb and the status only, never what follows.
     */
    fun mgmtAnswer(
        verb: Byte,
        arg: ByteArray = ByteArray(0),
        timeoutMs: Long = MGMT_ANSWER_MS,
    ): ByteArray? {
        val pl = ByteArray(1 + arg.size)
        pl[0] = verb
        System.arraycopy(arg, 0, pl, 1, arg.size)
        return mgmtExchange(pl, timeoutMs) { it.size >= MGMT_ACK_LEN && it[0] == Ocbm.MGMT_ACK && it[1] == verb }
    }

    /**
     * One MGMT request and its answer (the first reply [isAnswer] takes), or null. Bounded throughout, on the monotonic
     * clock: the line waits up to [MGMT_LINE_WAIT_MS] for an earlier request, and the answer [timeoutMs]. Each request
     * logs what it sent and how it ended, and a reply that isn't its answer (a late one, to a request that gave up) is
     * logged and dropped, not taken: on the 9 Nov bench two pairing-window opens that btd applied never logged a status.
     */
    private fun mgmtExchange(
        request: ByteArray,
        timeoutMs: Long,
        isAnswer: (ByteArray) -> Boolean,
    ): ByteArray? {
        val what = mgmtRequestName(request)
        if (!mgmtLock.tryLock(MGMT_LINE_WAIT_MS, TimeUnit.MILLISECONDS)) {
            log.w("!! MGMT $what not sent: an earlier request has held the line for $MGMT_LINE_WAIT_MS ms")
            return null
        }
        try {
            while (true) {
                val stale = mgmtQ.poll() ?: break
                log.w("<< MGMT ${mgmtReplyName(stale)} came after its request gave up: dropped")
            }
            if (!send(Ocbm.CH_MGMT, request)) {
                log.w("!! MGMT $what: write failed")
                return null
            }
            log.i(">> MGMT $what")
            val start = System.nanoTime()
            val deadline = start + timeoutMs * NANOS_PER_MS
            var left = timeoutMs * NANOS_PER_MS
            while (left > 0) {
                val r = mgmtQ.poll(left, TimeUnit.NANOSECONDS)
                if (r != null && isAnswer(r)) {
                    log.i("<< MGMT ${mgmtReplyName(r)} for $what in ${(System.nanoTime() - start) / NANOS_PER_MS} ms")
                    return r
                }
                if (r != null) log.w("<< MGMT ${mgmtReplyName(r)} while $what waited: not its answer, dropped")
                left = deadline - System.nanoTime()
            }
            log.w("!! MGMT $what: no answer in $timeoutMs ms")
            return null
        } finally {
            mgmtLock.unlock()
        }
    }

    fun stop(sendStop: Boolean = true): Boolean {
        if (!running.compareAndSet(true, false)) return false
        var sentStop = false
        // Latch the single-use flag HERE, not at the end of teardown. Set late, a start() racing
        // an in-progress stop() passes its `stopped` check and re-CASes running false->true
        // mid-teardown, yielding a "running" client whose transport is then closed underneath it.
        // CarlinkManager serialises lifecycle today so this is unreachable from the app, but the
        // single-use contract should hold on its own terms.
        stopped = true
        // JOIN, do not just interrupt: bulkTransfer is not interruptible, so a tick already inside
        // send() keeps writing for up to the write timeout. Closing the transport under it is the
        // gadget-stall case.
        heartbeatThread?.let {
            it.interrupt()
            try {
                it.join(3000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        heartbeatThread = null
        txThread?.let {
            it.interrupt()
            try {
                it.join(1000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        txThread = null
        // Close inline here (unlike the SEV_HOST_GONE path): stop() is called from the session layer,
        // never from the read thread, so joining the consumers is safe and we want them actually gone
        // before the transport disappears under their codecs.
        synchronized(lanesLock) { lanes.also { lanes = null } }?.let {
            runCatching { onLanesRetired?.invoke() }
            runCatching { it.close() }
        }
        if (subscribed) {
            if (sendStop) {
                log.i(">> CT_STOP")
                sentStop = send(Ocbm.CH_CTRL, byteArrayOf(Ocbm.CT_STOP))
                if (!sentStop) log.w("-- CT_STOP write failed")
            } else {
                log.i("-- CT_STOP skipped (dead pipe)")
            }
            subscribed = false
        }
        transport.stop()
        stopped = true
        return sentStop
    }

    fun statsLine(): String =
        "frames=$framesIn bytes=$bytesIn resyncBytes=${reasm.resyncBytes} helloAck=$helloAcked " +
            "subscribed=$subscribed caps=[${Ocbm.capsString(caps)}] " +
            "btPhase=${Ocbm.btpName(lastBtPhase)} phone=$phonePresent txDrop=$txDropped " +
            "altVid=$altVideoFrames" +
            (lanes?.let { " ${it.statsLine()}" } ?: "")

    companion object {
        /** How long [hello] resends CT_HELLO for the adapter's first reply. */
        const val HELLO_TIMEOUT_MS = 20_000L
    }
}

/** `[FILE_ACK][status u8][crc32 u32 LE][size u32 LE]` — the terminal sub-frame of a pull, and the box's answer to a push's OPEN and CLOSE. */
private const val FILE_ACK_LEN = 10

/** Bytes per FILE_DATA sub-frame of a push: well under MAX_PAYLOAD, so touch and heartbeats interleave. */
private const val FILE_CHUNK = 16 * 1024

/** 0644: the box masks a pushed file's mode to its rwx bits and chmods the file to it. */
private const val FILE_MODE_READABLE = 0x1A4

private const val NANOS_PER_MS = 1_000_000L

/** How long a MGMT request waits for its answer, unless it says otherwise. */
private const val MGMT_ANSWER_MS = 5_000L

/** How long a MGMT request waits for the line while an earlier one holds it: two answers' worth. */
private const val MGMT_LINE_WAIT_MS = 2 * MGMT_ANSWER_MS

/** `[MGMT_ACK][verb][status]`. */
private const val MGMT_ACK_LEN = 3

private val MGMT_VERB_NAMES =
    mapOf(
        Ocbm.MGMT_GET_INFO to "GET_INFO",
        Ocbm.MGMT_REBOOT to "REBOOT",
        Ocbm.MGMT_FORGET_ALL to "FORGET_ALL",
        Ocbm.MGMT_FORGET_DEVICE to "FORGET_DEVICE",
        Ocbm.MGMT_RESTART_WIRELESS to "RESTART_WIRELESS",
        Ocbm.MGMT_ENTER_NCM to "ENTER_NCM",
        Ocbm.MGMT_SET_POLICY to "SET_POLICY",
        Ocbm.MGMT_CONNECT_DEVICE to "CONNECT_DEVICE",
        Ocbm.MGMT_PAIR_WINDOW to "PAIR_WINDOW",
        Ocbm.MGMT_INSTALL_CONFIRM to "INSTALL_CONFIRM",
        Ocbm.MGMT_GO_STOCK to "GO_STOCK",
        Ocbm.MGMT_UPDATE to "UPDATE",
        Ocbm.MGMT_SWITCH_DEVICE to "SWITCH_DEVICE",
        Ocbm.MGMT_WIFI_LINK to "WIFI_LINK",
        Ocbm.MGMT_WIFI_SCAN to "WIFI_SCAN",
    )

private fun mgmtVerbName(v: Byte): String = MGMT_VERB_NAMES[v] ?: "0x%02x".format(v.toInt() and 0xFF)

/** A request for the log: its verb, a scan's kind, and a pairing window's seconds (no MACs or other arguments). */
private fun mgmtRequestName(request: ByteArray): String {
    val verb = mgmtVerbName(request[0])
    if (request[0] != Ocbm.MGMT_PAIR_WINDOW || request.size < MGMT_ACK_LEN) return verb
    val seconds = (request[1].toInt() and 0xFF) or ((request[2].toInt() and 0xFF) shl Byte.SIZE_BITS)
    return "$verb ${seconds}s"
}

/** A reply for the log: MGMT_ACK with its verb and status, MGMT_INFO with its size. */
private fun mgmtReplyName(r: ByteArray): String =
    when {
        r.size >= MGMT_ACK_LEN && r[0] == Ocbm.MGMT_ACK -> "MGMT_ACK ${mgmtVerbName(r[1])} status=${r[2]}"
        r.isNotEmpty() && r[0] == Ocbm.MGMT_INFO -> "MGMT_INFO (${r.size - 1} B)"
        r.isEmpty() -> "an empty reply"
        else -> "reply 0x%02x".format(r[0].toInt() and 0xFF)
    }

/** Enough of the read thread's stack to show what it is parked in, short enough for one log line. */
private const val STALL_STACK_FRAMES = 8
