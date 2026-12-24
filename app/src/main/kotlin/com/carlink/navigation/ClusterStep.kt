package com.carlink.navigation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.car.app.model.CarIcon
import androidx.car.app.navigation.model.Lane
import androidx.car.app.navigation.model.LaneDirection
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.Step
import androidx.core.graphics.drawable.IconCompat
import com.carlink.logging.Logger
import com.carlink.logging.logWarn
import kotlin.math.abs

/** The primary step carries the turn and GM's separate lane strip. */
internal object ClusterStep {
    fun primary(state: NavigationState, context: Context): Step {
        val maneuver = ManeuverMapper.buildManeuver(state, context)
        if (state.lanes.isEmpty()) return builder(maneuver, state).build()

        return try {
            builder(maneuver, state).apply {
                for (hint in state.lanes) {
                    val shape = shapeFor(hint.angle)
                    val lane = Lane.Builder().addDirection(LaneDirection.create(shape, hint.recommended))
                    for (other in hint.otherAngles.map(::shapeFor).distinct()) {
                        if (other != shape) lane.addDirection(LaneDirection.create(other, false))
                    }
                    addLane(lane.build())
                }
                setLanesImage(LaneStrip.icon(state.lanes))
            }.build()
        } catch (e: RuntimeException) {
            logWarn("[LANES] Step refused; showing the turn: ${e.message}", tag = Logger.Tags.NAVI)
            builder(maneuver, state).build()
        }
    }

    private fun builder(maneuver: Maneuver, state: NavigationState): Step.Builder =
        Step.Builder().setManeuver(maneuver).also { builder ->
            state.stepCue?.let(builder::setCue)
        }

    // GM's Templates Host has dropped its session on structured U-turn lanes.
    // The strip still draws the full U-turn, while the lane shape uses a sharp turn.
    private fun shapeFor(angle: Int): Int =
        when {
            abs(angle) <= 10 -> LaneDirection.SHAPE_STRAIGHT
            abs(angle) <= 45 && angle < 0 -> LaneDirection.SHAPE_SLIGHT_LEFT
            abs(angle) <= 45 -> LaneDirection.SHAPE_SLIGHT_RIGHT
            abs(angle) <= 135 && angle < 0 -> LaneDirection.SHAPE_NORMAL_LEFT
            abs(angle) <= 135 -> LaneDirection.SHAPE_NORMAL_RIGHT
            angle < 0 -> LaneDirection.SHAPE_SHARP_LEFT
            else -> LaneDirection.SHAPE_SHARP_RIGHT
        }
}

private object LaneStrip {
    private const val WIDTH = 432
    private const val HEIGHT = 72

    private var previousLanes = emptyList<LaneHint>()
    private var previousIcon: CarIcon? = null

    @Synchronized
    fun icon(lanes: List<LaneHint>): CarIcon {
        if (lanes == previousLanes) previousIcon?.let { return it }

        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val cell = WIDTH.toFloat() / lanes.size
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = (cell * 0.08f).coerceIn(2.75f, 7.5f)
        }
        lanes.forEachIndexed { index, lane ->
            val center = cell * (index + 0.5f)
            paint.color = if (lane.recommended) Color.WHITE else Color.argb(115, 255, 255, 255)
            val angles = (listOf(lane.angle) + lane.otherAngles).map(::displayAngle).distinct()
            val glyph = Path()
            for (angle in angles) {
                val direction = HudArrowArtwork.turn(paint, center, HEIGHT / 2f, cell.coerceAtMost(72f) / 72f, angle)
                glyph.op(direction, Path.Op.UNION)
            }
            paint.style = Paint.Style.FILL
            canvas.drawPath(glyph, paint)
        }

        return CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build().also {
            previousLanes = lanes
            previousIcon = it
        }
    }

    private fun displayAngle(angle: Int): Int {
        val direction = if (angle < 0) -1 else 1
        return direction * when (abs(angle)) {
            in 0..10 -> 0
            in 11..45 -> 35
            in 46..135 -> 90
            in 136..174 -> 135
            else -> 180
        }
    }

}
