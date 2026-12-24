// The transport and size budget follow Enigy Carlink (Unlicense), upstream commit a7139cf.
package com.carlink.ocbm

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.Base64
import com.carlink.logging.Logger
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import java.io.ByteArrayOutputStream

/**
 * PNG artwork for the CarPlay tile that returns to Carlink settings. The OEM icon field
 * accepts a raster set at 120, 180 and 256 pixels. CarPlay supplies the final corner mask.
 */
object OemIcon {
    val SIZES = intArrayOf(120, 180, 256)

    // The icon shares one CT_SUBSCRIBE frame with the rest of the vehicle configuration.
    private const val NON_ICON_RESERVE = 8 * 1024
    const val MAX_TOTAL_BASE64 = Ocbm.MAX_PAYLOAD - NON_ICON_RESERVE

    data class Image(val width: Int, val height: Int, val base64: String)

    private val light by lazy { render(dark = false) }
    private val dark by lazy { render(dark = true) }

    fun forNightMode(night: Boolean): List<Image> = if (night) dark else light

    private fun render(dark: Boolean): List<Image> {
        val images = ArrayList<Image>(SIZES.size)
        var total = 0
        for (size in SIZES) {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            try {
                drawArtwork(Canvas(bitmap), size, dark)
                val png = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) {
                    logWarn("[OEMICON] PNG encode failed at ${size}px", tag = Logger.Tags.ADAPTR)
                    return emptyList()
                }
                val base64 = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
                total += base64.length
                if (total > MAX_TOTAL_BASE64) {
                    logWarn("[OEMICON] Artwork exceeds configuration frame budget ($total B)", tag = Logger.Tags.ADAPTR)
                    return emptyList()
                }
                images += Image(size, size, base64)
            } finally {
                bitmap.recycle()
            }
        }
        logInfo(
            "[OEMICON] Rendered CarPlay artwork in ${images.size} sizes, ${total}B base64, dark=$dark",
            tag = Logger.Tags.ADAPTR,
        )
        return images
    }

    private fun drawArtwork(canvas: Canvas, size: Int, dark: Boolean) {
        val scale = size / 256f
        canvas.scale(scale, scale)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Vertical gradients compress well across scanlines at all three required sizes.
        val backgroundTop = if (dark) 0xff1b4857 else 0xff5ba4b4
        val backgroundBottom = if (dark) 0xff080e20 else 0xff1a3c59
        paint.shader = LinearGradient(
            0f, 0f, 0f, 256f, backgroundTop.toInt(), backgroundBottom.toInt(), Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, 256f, 256f, paint)

        val highlight = if (dark) 0x67d9ffff else 0x9dd9ffff
        paint.shader = LinearGradient(0f, 0f, 0f, 149f, highlight.toInt(), 0x00d9ffff, Shader.TileMode.CLAMP)
        canvas.drawPath(Path().apply {
            moveTo(0f, 0f)
            lineTo(256f, 0f)
            lineTo(256f, 38f)
            cubicTo(179f, 61f, 71f, 156f, 0f, 135f)
            close()
        }, paint)

        // An inner pane gives the mark a visible rim and a softer lower edge.
        paint.shader = LinearGradient(0f, 41f, 0f, 218f, 0x44ceffff, 0x10001529, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(30f, 30f, 226f, 226f, 48f, 48f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f
        paint.shader = LinearGradient(0f, 32f, 0f, 230f, 0xa8f2ffff.toInt(), 0x2981d4ea, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(31f, 31f, 225f, 225f, 47f, 47f, paint)

        // Carlink's phone mark. A darker edge keeps it legible over the highlight.
        paint.shader = null
        paint.color = if (dark) 0x6000192e else 0x40f5ffff
        paint.strokeWidth = 12f
        canvas.drawRoundRect(97f, 76f, 161f, 188f, 15f, 15f, paint)
        paint.alpha = 255
        val markTop = 0xfff5ffff
        val markBottom = if (dark) 0xffa7dae9 else 0xffd0f6ff
        paint.shader = LinearGradient(0f, 71f, 0f, 188f, markTop.toInt(), markBottom.toInt(), Shader.TileMode.CLAMP)
        paint.strokeWidth = 8f
        canvas.drawRoundRect(96f, 72f, 160f, 184f, 15f, 15f, paint)
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 5f
        canvas.drawLine(120f, 170f, 136f, 170f, paint)
    }
}
