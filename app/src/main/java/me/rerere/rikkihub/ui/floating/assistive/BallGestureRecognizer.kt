package me.rerere.rikkihub.ui.floating.assistive

import me.rerere.rikkihub.data.assistive.AssistiveActionRef
import me.rerere.rikkihub.data.assistive.AssistiveGestureBindings
import kotlin.math.hypot

internal data class BallPoint(val x: Float, val y: Float) {
    operator fun minus(other: BallPoint) = BallPoint(x - other.x, y - other.y)
    operator fun plus(other: BallPoint) = BallPoint(x + other.x, y + other.y)
    operator fun times(scale: Float) = BallPoint(x * scale, y * scale)
    val distance: Float get() = hypot(x, y)
    companion object { val Zero = BallPoint(0f, 0f) }
}

internal data class BallBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val center get() = BallPoint((left + right) / 2, (top + bottom) / 2)
}

/** Coordinates and thresholds are in dp, timestamps use a monotonic clock. */
internal class BallGestureRecognizer(private val touchSlop: Float) {
    sealed interface Effect {
        data object OpenMenu : Effect
        data class Invoke(val action: AssistiveActionRef, val haptic: Boolean = false) : Effect
        data class Drag(val pointer: BallPoint, val offset: BallPoint) : Effect
        data object Snap : Effect
    }

    private enum class Phase { PRESS, DRAGGING, CONSUMED }
    private data class Touch(
        val id: Long,
        val start: BallPoint,
        val started: Long,
        val bindings: AssistiveGestureBindings,
        var phase: Phase = Phase.PRESS,
    )

    private var touch: Touch? = null

    val isActive: Boolean
        get() = touch != null

    val nextDeadlineUptimeMs: Long?
        get() {
            val current = touch ?: return null
            return if (current.phase == Phase.PRESS) current.bindings.longPress?.let { current.started + 400 } else null
        }

    fun down(id: Long, point: BallPoint, time: Long, bindings: AssistiveGestureBindings): List<Effect> {
        if (touch != null) return emptyList()
        touch = Touch(id, point, time, bindings)
        return emptyList()
    }

    fun move(id: Long, point: BallPoint): List<Effect> {
        val current = touch?.takeIf { it.id == id && it.phase != Phase.CONSUMED } ?: return emptyList()
        val delta = point - current.start
        if (current.phase == Phase.PRESS && delta.distance <= touchSlop) return emptyList()
        current.phase = Phase.DRAGGING
        return listOf(Effect.Drag(point, delta))
    }

    fun up(id: Long, point: BallPoint, time: Long): List<Effect> {
        val current = touch?.takeIf { it.id == id } ?: return emptyList()
        val moved = move(id, point)
        val timed = tick(time)
        touch = null
        return when (current.phase) {
            Phase.CONSUMED -> timed
            Phase.DRAGGING -> moved + Effect.Snap
            Phase.PRESS -> listOf(Effect.OpenMenu)
        }
    }

    fun tick(time: Long): List<Effect> {
        val current = touch ?: return emptyList()
        val action = current.bindings.longPress
        if (current.phase == Phase.PRESS && time - current.started >= 400 && action != null) {
            current.phase = Phase.CONSUMED
            return listOf(Effect.Invoke(action, haptic = true))
        }
        return emptyList()
    }

    fun cancel() {
        touch = null
    }
}
