package com.carlink.navigation.compose

import android.graphics.Bitmap
import android.os.Process
import com.carlink.logging.Logger
import com.carlink.logging.logNavi
import com.carlink.logging.logWarn
import com.carlink.navigation.Iap2ManeuverData
import com.carlink.navigation.Iap2RouteData
import com.carlink.navigation.Iap2RouteParser
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Decodes replacement routes and renders their HUD artwork away from the USB read loop. */
object ComposedIconStore {
    private const val ICON_SIZE_PX = 256

    @Volatile
    private var enabled = false

    @Volatile
    private var bitmapComposeEnabled = true

    @Volatile
    var debugSink: ((Iap2ManeuverData, Bitmap) -> Unit)? = null

    private val lock = Any()

    @Volatile
    private var generation = 0L

    private var routeHex: String? = null

    @Volatile
    private var routeData: Iap2RouteData? = null

    private var icons: Map<Int, Bitmap> = emptyMap()

    // A newer route supersedes the pending job. The running job checks its generation
    // before publishing data or rendering another icon.
    private val worker = ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(1),
        { task -> Thread(task, "IconComposer").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun setBitmapComposeEnabled(value: Boolean) {
        bitmapComposeEnabled = value
    }

    internal fun currentRoute(): Iap2RouteData? = routeData

    fun submitRoute(hex: String): Boolean {
        synchronized(lock) {
            if (hex == routeHex) return false
            routeHex = hex
            routeData = null
            icons = emptyMap()
            val revision = ++generation
            worker.execute { prepareRoute(hex, revision) }
            return true
        }
    }

    private fun prepareRoute(hex: String, revision: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        if (revision != generation) return
        val parsed = Iap2RouteParser.parse(hex) ?: return
        synchronized(lock) {
            if (revision != generation) return
            routeData = parsed
        }
        if (!enabled || !bitmapComposeEnabled) return

        val rendered = HashMap<Int, Bitmap>()
        val sink = debugSink
        for (maneuver in parsed.maneuvers) {
            if (revision != generation) break
            // The vector resources already describe ordinary turns. Only roundabouts
            // with a known exit angle need distinct artwork for a specific junction.
            if (sink == null && (!maneuver.isRoundabout || maneuver.exitAngle == null)) continue
            try {
                val bitmap = IconBitmapRenderer.render(ICON_SIZE_PX, ManeuverComposer.compose(maneuver))
                rendered[maneuver.index] = bitmap
                sink?.invoke(maneuver, bitmap)
            } catch (_: NoSuchElementException) {
                logNavi { "[COMPOSER] No artwork for route index ${maneuver.index}" }
            } catch (e: RuntimeException) {
                logWarn("[COMPOSER] Failed to render item ${maneuver.index}: ${e.message}", tag = Logger.Tags.NAVI)
            }
        }
        synchronized(lock) {
            if (revision == generation) {
                icons = rendered
                return
            }
        }
        // Only recycle unpublished bitmaps. A published bitmap can still be in a
        // Maneuver or being copied by Templates Host when the adapter changes route.
        rendered.values.forEach(Bitmap::recycle)
    }

    internal fun lookup(maneuver: Iap2ManeuverData?): Bitmap? {
        if (!enabled || maneuver == null) return null
        return synchronized(lock) {
            if (routeData?.maneuverAt(maneuver.index) === maneuver) icons[maneuver.index] else null
        }
    }

    fun clear() {
        synchronized(lock) {
            generation++
            routeHex = null
            routeData = null
            icons = emptyMap()
            worker.queue.clear()
        }
    }
}
