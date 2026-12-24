package com.carlink.ocbm

import android.os.Process
import com.carlink.usb.UsbDeviceWrapper
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

/** Uses the app's existing USB permission and claimed bulk endpoints. */
internal class OcbmUsbTransport(private val device: UsbDeviceWrapper) : RawBulkTransport {
    private val running = AtomicBoolean()
    private var readHandler: (ByteArray, Int) -> Unit = { _, _ -> }
    private var deadHandler: () -> Unit = {}
    private var reader: Thread? = null

    override fun setReadHandler(handler: (ByteArray, Int) -> Unit) {
        readHandler = handler
    }

    override fun setDeadHandler(handler: () -> Unit) {
        deadHandler = handler
    }

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        reader = Thread({
            try {
                // This reader feeds audio as well as video. Match the stock USB reader priority.
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY - 2)
                val buffer = ByteArray(USB_CHUNK)
                while (running.get() && device.isOpened) {
                    val count = device.read(buffer, timeout = USB_TIMEOUT_MS)
                    if (count > 0) readHandler(buffer, count)
                    else if (running.get()) Thread.sleep(5)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                if (running.compareAndSet(true, false)) deadHandler()
            }
        }, "ocbm-usb-in").apply { isDaemon = true; start() }
    }

    override fun writeBulk(data: ByteArray): Boolean = runBlocking {
        var offset = 0
        while (offset < data.size && running.get()) {
            val end = minOf(offset + USB_CHUNK, data.size)
            val chunk = if (offset == 0 && end == data.size) data else data.copyOfRange(offset, end)
            val written = device.write(chunk, timeout = USB_TIMEOUT_MS)
            if (written <= 0) return@runBlocking false
            offset += written
        }
        offset == data.size
    }

    override fun stop() {
        running.set(false)
        reader?.let {
            it.interrupt()
            if (it !== Thread.currentThread()) {
                try {
                    it.join(USB_TIMEOUT_MS.toLong() + 50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        reader = null
    }

    private companion object {
        const val USB_CHUNK = 16 * 1024
        const val USB_TIMEOUT_MS = 250
    }
}
