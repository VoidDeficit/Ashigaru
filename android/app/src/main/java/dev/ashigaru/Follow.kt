package dev.ashigaru

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** A box in picture coordinates 0..1. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val cx get() = (left + right) / 2
    val cy get() = (top + bottom) / 2
    val w get() = right - left
    val h get() = bottom - top
    val area get() = max(0f, w) * max(0f, h)

    fun iou(o: Box): Float {
        val i = Box(max(left, o.left), max(top, o.top), min(right, o.right), min(bottom, o.bottom))
        val inter = if (i.w > 0 && i.h > 0) i.area else 0f
        val union = area + o.area - inter
        return if (union > 0) inter / union else 0f
    }

    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
}

data class FollowSettings(
    val gain: Float = 1.5f,
    /** Share of full stick the follower may use. */
    val max: Float = 0.4f,
    val deadzone: Float = 0.04f,
    val aimX: Float = 0.5f,
    val aimY: Float = 0.45f,
    val pan: Boolean = true,
    val tilt: Boolean = true,
    /** How long the person may be hidden before following ends, in ms. */
    val patienceMs: Long = 1500,
)

/**
 * Keeps one chosen person among the detections of each picture, like ByteTrack's matching step:
 * the box that overlaps the predicted one best, else the nearest of similar size.
 */
class Follower(var settings: FollowSettings = FollowSettings()) {
    var target: Box? = null
        private set
    private var velocity = floatArrayOf(0f, 0f)
    private var seenAt = 0L
    var lost = false
        private set

    fun pick(b: Box, now: Long) {
        target = b
        velocity = floatArrayOf(0f, 0f)
        seenAt = now
        lost = false
    }

    fun end() {
        target = null
        lost = false
    }

    /** Feed the people found in one picture; returns the stick [pan, tilt] or null when nothing to steer. */
    fun update(people: List<Box>, now: Long): FloatArray? {
        val t = target ?: return null
        val guess = Box(t.left + velocity[0], t.top + velocity[1], t.right + velocity[0], t.bottom + velocity[1])
        val best = people.maxByOrNull { it.iou(guess) }?.takeIf { it.iou(guess) > 0.2f }
            ?: people.filter { abs(it.area - t.area) < 0.6f * t.area }
                .minByOrNull { (it.cx - guess.cx) * (it.cx - guess.cx) + (it.cy - guess.cy) * (it.cy - guess.cy) }
                ?.takeIf { abs(it.cx - guess.cx) < 1.5f * t.w && abs(it.cy - guess.cy) < 1.0f * t.h }
        if (best == null) {
            if (now - seenAt > settings.patienceMs) {
                target = null
                lost = true
            }
            return null
        }
        velocity = floatArrayOf(0.7f * velocity[0] + 0.3f * (best.left - t.left), 0.7f * velocity[1] + 0.3f * (best.top - t.top))
        target = best
        seenAt = now
        return stick(best)
    }

    fun stick(b: Box): FloatArray {
        val s = settings
        fun axis(off: Float): Float {
            val beyond = max(abs(off) - s.deadzone, 0f) * sign(off)
            return (beyond * s.gain).coerceIn(-s.max, s.max)
        }
        // Aim at the upper body: a third down from the top of the box.
        val y = b.top + b.h / 3
        return floatArrayOf(if (s.pan) axis(b.cx - s.aimX) else 0f, if (s.tilt) -axis(y - s.aimY) else 0f)
    }
}
