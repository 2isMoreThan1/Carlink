package com.carlink.navigation

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Shared arrow geometry for the main HUD maneuver and the lane strip. */
internal object HudArrowArtwork {
    fun turn(paint: Paint, center: Float, centerY: Float, scale: Float, angle: Int): Path {
        val bottom = centerY + 27f * scale
        val shoulder = centerY - 5f * scale
        val uTurn = abs(angle) == 180
        val slightTurn = abs(angle) == 35
        val sharpTurn = abs(angle) == 135
        val rad = Math.toRadians(angle.toDouble())
        val dx = if (uTurn) 0f else sin(rad).toFloat()
        val dy = -cos(rad).toFloat()
        val side = if (angle < 0) -1 else 1
        val tipX = center + when {
            uTurn -> side * 22f * scale
            slightTurn -> dx * 38f * scale
            sharpTurn -> dx * 44f * scale
            else -> dx * 27f * scale
        }
        val tipY = when {
            uTurn -> bottom
            slightTurn -> shoulder + dy * 28f * scale
            sharpTurn -> shoulder + dy * 15f * scale
            else -> shoulder + dy * 23f * scale
        }
        val headLength = (if (slightTurn) 14f else 16f) * scale
        val baseX = tipX - dx * headLength
        val baseY = tipY - dy * headLength

        val stem = Path().apply {
            moveTo(center, bottom)
            if (uTurn) {
                val top = centerY - 23f * scale
                lineTo(center, shoulder)
                cubicTo(center, top, tipX, top, tipX, shoulder)
            } else if (slightTurn) {
                // Leave a visible diagonal between the bend and the arrowhead.
                val exitX = baseX - dx * 15f * scale
                val exitY = baseY - dy * 15f * scale
                lineTo(center, bottom - 10f * scale)
                quadTo(center, exitY + 9f * scale, exitX, exitY)
            } else if (sharpTurn) {
                val exitX = baseX - dx * 7f * scale
                val exitY = baseY - dy * 7f * scale
                lineTo(center, shoulder + 12f * scale)
                cubicTo(
                    center, shoulder - 16f * scale,
                    exitX - dx * 7f * scale, exitY - dy * 7f * scale,
                    exitX, exitY,
                )
            } else if (angle != 0) {
                lineTo(center, shoulder + 13f * scale)
                quadTo(center, shoulder, baseX - dx * 5f * scale, baseY - dy * 5f * scale)
            }
            lineTo(baseX + dx * 4f * scale, baseY + dy * 4f * scale)
        }
        val wing = (if (slightTurn) 9f else 11f) * scale
        return withHead(stem, paint, baseX, baseY, dx, dy, headLength, wing, 1.5f * scale)
    }

    fun withHead(
        stem: Path,
        paint: Paint,
        baseX: Float,
        baseY: Float,
        dx: Float,
        dy: Float,
        headLength: Float,
        wing: Float,
        rounding: Float,
    ): Path {
        paint.style = Paint.Style.STROKE
        val outline = Path()
        paint.getFillPath(stem, outline)

        val notch = headLength * 0.24f
        val head = Path().apply {
            // Draw in local coordinates with the direction of travel along +X.
            moveTo(headLength - rounding, -rounding)
            quadTo(headLength + rounding, 0f, headLength - rounding, rounding)
            quadTo(headLength * 0.55f, wing * 0.42f, rounding, wing)
            quadTo(-rounding, wing + rounding, -rounding, wing - rounding)
            quadTo(0f, wing * 0.5f, notch, 0f)
            quadTo(0f, -wing * 0.5f, -rounding, -wing + rounding)
            quadTo(-rounding, -wing - rounding, rounding, -wing)
            quadTo(headLength * 0.55f, -wing * 0.42f, headLength - rounding, -rounding)
            close()
            transform(Matrix().apply {
                setSinCos(dy, dx)
                postTranslate(baseX, baseY)
            })
        }
        outline.op(head, Path.Op.UNION)
        return outline
    }
}
