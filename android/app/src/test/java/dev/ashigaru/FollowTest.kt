package dev.ashigaru

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowTest {
    private fun box(cx: Float, cy: Float, w: Float = 0.2f, h: Float = 0.2f) = Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)

    @Test
    fun steersTowardsTheTargetAndRestsInTheMiddle() {
        val p = Pilot()
        val right = p.steer(box(0.8f, 0.45f), 0)
        assertTrue(right[0] > 0f && right[0] <= p.settings.max)
        p.reset()
        val centred = p.steer(box(0.5f, 0.45f), 0)
        assertEquals(0f, centred[0], 1e-6f)
        assertEquals(0f, centred[1], 1e-6f)
        p.reset()
        val above = p.steer(box(0.5f, 0.1f), 0)
        assertTrue("tilt up for a target high in the picture", above[1] > 0f)
    }

    @Test
    fun leadsAMovingTarget() {
        val still = Pilot()
        val moving = Pilot()
        still.steer(box(0.55f, 0.45f), 0)
        val a = still.steer(box(0.55f, 0.45f), 66)
        moving.steer(box(0.50f, 0.45f), 0)
        val b = moving.steer(box(0.55f, 0.45f), 66)
        // Same place, but the moving one is heading right: steer harder.
        assertTrue("${b[0]} > ${a[0]}", b[0] > a[0])
    }

    @Test
    fun neverBeyondTheLimit() {
        val p = Pilot(FollowSettings(max = 0.3f))
        p.steer(box(0.1f, 0.1f), 0)
        val s = p.steer(box(0.95f, 0.95f), 30)
        assertTrue(s.all { it in -0.3f..0.3f })
    }

    @Test
    fun startsSmoothly() {
        val p = Pilot(FollowSettings(slew = 3f, max = 1f))
        val first = p.steer(box(0.95f, 0.45f), 0)
        assertTrue("${first[0]}", first[0] <= 3f * 0.066f + 1e-4f)
        val later = p.steer(box(0.95f, 0.45f), 33)
        assertTrue(later[0] > first[0] && later[0] - first[0] <= 3f * 0.033f + 1e-4f)
    }

    @Test
    fun overlap() {
        assertEquals(1f, box(0.5f, 0.5f).iou(box(0.5f, 0.5f)), 1e-5f)
        assertEquals(0f, box(0.2f, 0.2f).iou(box(0.8f, 0.8f)), 1e-5f)
    }
}
