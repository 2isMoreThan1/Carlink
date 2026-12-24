// Adapted from Enigy Carlink (Unlicense), upstream commit a7139cf.
package com.carlink.ocbm


/**
 * The transport seam — a Kotlin port of the macOS host's `RawBulkTransport` protocol shape.
 *
 * Four methods, no platform types. Everything above this line (framing, the client state machine,
 * the MFi relay) compiles and runs against [FakeTransport] with no adapter and no emulator, and
 * graduating the client into a product app is a file move rather than a rewrite.
 */
interface RawBulkTransport {
    /** Write one buffer to the OUT endpoint. Returns false if the write failed or timed out. */
    fun writeBulk(data: ByteArray): Boolean

    /**
     * Install the handler the read thread calls with each raw chunk. Set before [start].
     *
     * The buffer handed to the handler is REUSED across reads — copy synchronously or lose it.
     * `Reassembler.push` does exactly that, which is why routing at the frame level is safe.
     */
    fun setReadHandler(handler: (ByteArray, Int) -> Unit)

    /**
     * Install the handler invoked ONCE if the read loop dies while the transport was still nominally
     * running. Set before [start].
     *
     * It is invoked on a thread of the transport's choosing, never the read thread — the natural
     * reaction is to tear the session down, and [stop] joins the read thread, so running this inline
     * would make that join wait on itself.
     */
    fun setDeadHandler(handler: () -> Unit)

    /** Begin reading. Idempotent. */
    fun start()

    /** Stop reading and release the device. Idempotent. */
    fun stop()

    /** One line of the transport's own counters for a stall report ([OcbmClient.stallSnapshot]); never blocks. */
    fun diagnostics(): String = ""

    /**
     * Once the link has died by itself (when the dead handler fires): which side ended it and why, for the session's error
     * line ([OcbmClient.onLinkDead]). Null where a transport can't say; the client then says "read loop died", as before.
     */
    val howItEnded: String? get() = null

    /**
     * Called on the read thread, before the bytes that end it are handed on, when the link brings bytes again after holding
     * them back for longer than it ever does in ordinary running (`silenceMs`): what the box queued meanwhile follows in a
     * burst ([OcbmAvLanes.onLinkStall]). Only a transport that can tell a stall keeps one: the Wi-Fi link, whose box sends
     * a record each second at least. USB's transports never call it.
     */
    var stallHandler: ((silenceMs: Long) -> Unit)?
        get() = null
        set(ignored) {
            // Nothing to tell: this transport cannot tell a stall from a quiet box.
        }
}
