package dev.ashigaru

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** A box in picture coordinates 0..1, with what the detector thinks it is. */
data class Box(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val label: String = "",
    val score: Float = 1f,
) {
    val cx get() = (left + right) / 2
    val cy get() = (top + bottom) / 2
    val w get() = right - left
    val h get() = bottom - top
    val area get() = max(0f, w) * max(0f, h)

    fun iou(o: Box): Float {
        val iw = min(right, o.right) - max(left, o.left)
        val ih = min(bottom, o.bottom) - max(top, o.top)
        val inter = if (iw > 0 && ih > 0) iw * ih else 0f
        val union = area + o.area - inter
        return if (union > 0) inter / union else 0f
    }

    fun contains(x: Float, y: Float) = x in left..right && y in top..bottom
}

data class FollowSettings(
    /** Stick per picture width of offset. */
    val gain: Float = 2.2f,
    /** Share of full stick the follower may use. */
    val max: Float = 0.6f,
    val deadzone: Float = 0.03f,
    /** How far ahead to steer, in seconds of the target's own movement. */
    val lead: Float = 0.25f,
    /** How fast the stick may change, in full sticks per second; 0 for no limit. Keeps starts and stops smooth. */
    val slew: Float = 6f,
    val aimX: Float = 0.5f,
    val aimY: Float = 0.45f,
    val pan: Boolean = true,
    val tilt: Boolean = true,
)

/**
 * Turns where the target is, and where it is heading, into stick values.
 * Leading by the target's own speed lets the gimbal keep up with fast movement instead of trailing it.
 */
class Pilot(@Volatile var settings: FollowSettings = FollowSettings()) {
    private var last: Box? = null
    private var lastAt = 0L
    private var vx = 0f
    private var vy = 0f
    private val out = FloatArray(2)

    @Synchronized
    fun reset() {
        last = null
        vx = 0f
        vy = 0f
        out.fill(0f)
    }

    /** [pan, tilt] for the target box seen at time `now` (ms). */
    @Synchronized
    fun steer(b: Box, now: Long): FloatArray {
        val s = settings
        var dt = 0f
        last?.let { p ->
            dt = (now - lastAt) / 1000f
            if (dt in 0.005f..0.5f) {
                // Smoothed speed in picture widths per second.
                vx = 0.6f * vx + 0.4f * (b.cx - p.cx) / dt
                vy = 0.6f * vy + 0.4f * (b.cy - p.cy) / dt
            }
        }
        last = b
        lastAt = now
        // Aim at the upper part of tall things (people), the middle of everything else.
        val y = if (b.h > b.w * 1.4f) b.top + b.h / 3 else b.cy
        fun axis(off: Float): Float {
            val beyond = max(abs(off) - s.deadzone, 0f) * sign(off)
            return (beyond * s.gain).coerceIn(-s.max, s.max)
        }
        val want = floatArrayOf(
            if (s.pan) axis(b.cx + vx * s.lead - s.aimX) else 0f,
            if (s.tilt) -axis(y + vy * s.lead - s.aimY) else 0f,
        )
        // Limit how fast the stick may change; the first frame counts as one camera frame.
        val step = if (s.slew > 0) s.slew * (if (dt in 0.005f..0.5f) dt else 0.066f) else Float.MAX_VALUE
        for (i in 0..1) out[i] += (want[i] - out[i]).coerceIn(-step, step)
        return out.copyOf()
    }
}
