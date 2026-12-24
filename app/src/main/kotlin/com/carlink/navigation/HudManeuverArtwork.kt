package com.carlink.navigation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.cos
import kotlin.math.sin

/** Centers visible maneuver artwork in the same inset square for GM's turn display. */
internal object HudManeuverArtwork {
    private const val CANVAS_SIZE = 192
    private const val GLYPH_SIZE = 132
    private const val CENTER = CANVAS_SIZE / 2f
    private const val MIN_VISIBLE_ALPHA = 24

    fun normalize(bitmap: Bitmap): Bitmap? {
        val source = visibleBounds(bitmap)
        if (source.isEmpty) return null

        val scale = GLYPH_SIZE.toFloat() / maxOf(source.width(), source.height())
        val width = source.width() * scale
        val height = source.height() * scale
        val left = (CANVAS_SIZE - width) / 2
        val top = (CANVAS_SIZE - height) / 2
        val result = Bitmap.createBitmap(CANVAS_SIZE, CANVAS_SIZE, Bitmap.Config.ARGB_8888)
        Canvas(result).drawBitmap(bitmap, source, RectF(left, top, left + width, top + height), Paint(Paint.FILTER_BITMAP_FLAG))
        return result
    }

    /** Directional CarPlay artwork for the main HUD slot. Other symbols use their existing assets. */
    fun directional(cpType: Int, turnSide: Int, exitAngle: Int?, entryAngles: List<Int>): Bitmap? {
        val side = if (turnSide == 1) -1 else 1
        return when (cpType) {
            3, 5 -> turn(0)
            1, 2, 20, 21 -> turn(if (cpType == 1 || cpType == 20) -90 else 90, endOfRoad = cpType >= 20)
            4, 18, 26 -> turn(-180 * side)
            47 -> turn(-135)
            48 -> turn(135)
            49 -> turn(-35)
            50 -> turn(35)
            6, 7, 19, in 28..46 -> roundabout(exitAngle ?: defaultRoundaboutBearing(cpType), entryAngles)
            8, 22, 23 -> branch(when (cpType) {
                22 -> -1
                23 -> 1
                else -> side
            }, Branch.EXIT)
            9 -> branch(side, Branch.MERGE)
            13, 14, 51, 52, 53 -> branch(if (cpType == 13 || cpType == 52) -1 else 1, Branch.FORK)
            else -> null
        }
    }

    private fun defaultRoundaboutBearing(cpType: Int): Int =
        when (cpType) {
            6, 7 -> 0
            19 -> 180
            else -> ((cpType - 27) % 4) * 90
        }

    /** Roundabout icon with the exit bearing measured clockwise from straight ahead. */
    fun roundabout(exitAngle: Int, entryAngles: List<Int> = emptyList()): Bitmap = render { canvas, paint ->
        val radius = 37f
        val exit = Math.floorMod(exitAngle, 360)
        paint.alpha = 115
        for (entry in entryAngles.map { Math.floorMod(it, 360) }.distinct()) {
            if (entry == exit || entry == 180) continue
            val angle = Math.toRadians(entry.toDouble())
            val x = sin(angle).toFloat()
            val y = -cos(angle).toFloat()
            canvas.drawLine(CENTER + x * radius, CENTER + y * radius, CENTER + x * 57f, CENTER + y * 57f, paint)
        }
        paint.alpha = 255
        canvas.drawCircle(CENTER, CENTER, radius, paint)
        if (exit != 180) canvas.drawLine(CENTER, CENTER + radius, CENTER, CENTER + 65f, paint)

        val bearing = Math.toRadians(exit.toDouble())
        val dx = sin(bearing).toFloat()
        val dy = -cos(bearing).toFloat()
        val stem = Path().apply { moveTo(CENTER + dx * radius, CENTER + dy * radius) }
        drawArrow(canvas, paint, stem, CENTER + dx * 70f, CENTER + dy * 70f, dx, dy)
    }

    private fun turn(angle: Int, endOfRoad: Boolean = false): Bitmap = render { canvas, paint ->
        val scale = 1.65f
        if (endOfRoad) {
            paint.alpha = 115
            canvas.drawLine(CENTER - 43f, CENTER - 5f * scale, CENTER + 43f, CENTER - 5f * scale, paint)
            paint.alpha = 255
        }
        val shape = HudArrowArtwork.turn(paint, CENTER, CENTER, scale, angle)
        paint.style = Paint.Style.FILL
        canvas.drawPath(shape, paint)
    }

    private enum class Branch { EXIT, MERGE, FORK }

    private fun branch(side: Int, kind: Branch): Bitmap = render { canvas, paint ->
        val x = CENTER
        val y = CENTER
        if (kind == Branch.MERGE) {
            paint.alpha = 115
            // Continue the road under the white arrow through the merge point.
            canvas.drawLine(x, y + 48f, x, y - 13f, paint)
            paint.alpha = 255
            val stem = Path().apply {
                moveTo(x - side * 33f, y + 48f)
                cubicTo(x - side * 32f, y + 18f, x, y + 12f, x, y - 13f)
            }
            drawArrow(canvas, paint, stem, x, y - 51f, 0f, -1f)
        } else {
            paint.alpha = 115
            if (kind == Branch.FORK) {
                val otherBranch = Path().apply {
                    moveTo(x, y + 15f)
                    quadTo(x, y - 12f, x - side * 31f, y - 46f)
                }
                canvas.drawPath(otherBranch, paint)
            } else {
                canvas.drawLine(x, y + 15f, x, y - 50f, paint)
            }
            paint.alpha = 255
            val stem = Path().apply {
                moveTo(x, y + 48f)
                lineTo(x, y + 15f)
                quadTo(x, y, x + side * 14f, y - 17f)
            }
            drawArrow(canvas, paint, stem, x + side * 40f, y - 50f, side * 0.619f, -0.785f)
        }
    }

    private fun drawArrow(canvas: Canvas, paint: Paint, stem: Path, tipX: Float, tipY: Float, dx: Float, dy: Float) {
        val length = 23f
        val baseX = tipX - dx * length
        val baseY = tipY - dy * length
        stem.lineTo(baseX + dx * 7f, baseY + dy * 7f)
        val outline = HudArrowArtwork.withHead(stem, paint, baseX, baseY, dx, dy, length, 15f, 2.3f)
        paint.style = Paint.Style.FILL
        canvas.drawPath(outline, paint)
    }

    private inline fun render(draw: (Canvas, Paint) -> Unit): Bitmap {
        val bitmap = Bitmap.createBitmap(CANVAS_SIZE, CANVAS_SIZE, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 11f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
        }
        draw(Canvas(bitmap), paint)
        return bitmap
    }

    private fun visibleBounds(bitmap: Bitmap): Rect {
        val row = IntArray(bitmap.width)
        var left = bitmap.width
        var top = bitmap.height
        var right = 0
        var bottom = 0
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                if (row[x] ushr 24 >= MIN_VISIBLE_ALPHA) {
                    left = minOf(left, x)
                    top = minOf(top, y)
                    right = maxOf(right, x + 1)
                    bottom = y + 1
                }
            }
        }
        return Rect(left, top, right, bottom)
    }
}
