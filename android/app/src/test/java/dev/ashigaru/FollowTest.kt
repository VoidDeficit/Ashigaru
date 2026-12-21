package dev.ashigaru

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowTest {
    private fun box(cx: Float, cy: Float, w: Float = 0.2f, h: Float = 0.5f) = Box(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)

    @Test
    fun keepsThePickedPersonWhenAnotherWalksBy() {
        val f = Follower()
        f.pick(box(0.3f, 0.5f), 0)
        var t = 0L
        // The picked person walks right, another one stands still on the right.
        for (i in 1..20) {
            t += 66
            f.update(listOf(box(0.8f, 0.5f), box(0.3f + i * 0.01f, 0.5f)), t)
        }
        assertEquals(0.5f, f.target!!.cx, 0.02f)
    }

    @Test
    fun steersTowardsThePersonAndRestsInTheMiddle() {
        val f = Follower()
        val right = f.stick(box(0.8f, 0.6f))
        assertTrue(right[0] > 0f)
        assertTrue(right[0] <= f.settings.max)
        val centred = f.stick(Box(0.4f, 0.3f, 0.6f, 0.75f))
        assertEquals(0f, centred[0], 1e-6f)
        assertEquals(0f, centred[1], 1e-6f)
    }

    @Test
    fun endsAfterPatience() {
        val f = Follower()
        f.pick(box(0.5f, 0.5f), 0)
        assertNull(f.update(emptyList(), 1000))
        assertTrue(f.target != null)
        f.update(emptyList(), 1600)
        assertNull(f.target)
        assertTrue(f.lost)
    }
}
