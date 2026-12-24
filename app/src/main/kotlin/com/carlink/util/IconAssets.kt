package com.carlink.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import com.carlink.R
import com.carlink.logging.logWarn
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Utility for loading icon assets for adapter initialization.
 *
 * Icons are uploaded to the adapter's own filesystem at /etc/icon_*.png during FULL
 * init via [FileAddress.ICON_120/180/256] (see MessageSerializer.addFullSettings).
 * The adapter firmware consumes them as OEM/brand-logo assets for its AirPlay
 * configuration (LogoType=1, CustomCarLogo=1 per config_key_analysis.md). They are
 * NOT used by iOS/Android device-picker UIs on the phone side — that is the
 * adapter's own identity it advertises.
 *
 * The tray artwork is rendered into 120, 180 and 256 pixel PNGs with alpha. The
 * original bundled PNGs are fallbacks if a size cannot be rendered or encoded.
 */
object IconAssets {
    private const val ICON_120_ASSET = "ICON_120x120.png"
    private const val ICON_180_ASSET = "ICON_180x180.png"
    private const val ICON_256_ASSET = "ICON_256x256.png"

    /**
     * @return PNG bytes in 120, 180 and 256 pixel order, or null for any unavailable size.
     */
    fun loadIcons(context: Context): Triple<ByteArray?, ByteArray?, ByteArray?> {
        val trayIcon = context.getDrawable(R.drawable.ic_carplay_tray)
        return Triple(
            trayIcon?.toPng(120) ?: loadAsset(context, ICON_120_ASSET),
            trayIcon?.toPng(180) ?: loadAsset(context, ICON_180_ASSET),
            trayIcon?.toPng(256) ?: loadAsset(context, ICON_256_ASSET),
        )
    }

    private fun Drawable.toPng(size: Int): ByteArray? {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        return try {
            setBounds(0, 0, size, size)
            draw(Canvas(bitmap))
            val output = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) output.toByteArray() else null
        } finally {
            bitmap.recycle()
        }
    }

    // Emits logWarn WITHOUT a tag = argument — goes to the default/unfiltered pool
    // rather than a subsystem tag like Logger.Tags.CONFIG. Inconsistent with the
    // project convention of explicit tags; preserved here to avoid changing behavior
    // but worth aligning to `tag = Logger.Tags.CONFIG` next time this file is touched.
    private fun loadAsset(
        context: Context,
        fileName: String,
    ): ByteArray? =
        try {
            context.assets.open(fileName).use { it.readBytes() }
        } catch (e: IOException) {
            logWarn("[IconAssets] Failed to load asset '$fileName': ${e.message}")
            null
        }
}
