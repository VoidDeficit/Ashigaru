package dev.ashigaru

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MosseTest {
    private val w = 320
    private val h = 240

    /** Noisy background with a textured square of side 40 whose top left corner is at (x, y). */
    private fun scene(x: Int, y: Int, seed: Int = 1, target: FloatArray = texture()): Gray {
        val r = Random(seed)
        val px = FloatArray(w * h) { 60f + r.nextFloat() * 40f }
        for (j in 0 until 40) for (i in 0 until 40) {
            val xx = x + i
            val yy = y + j
            if (xx in 0 until w && yy in 0 until h) px[yy * w + xx] = target[j * 40 + i]
        }
        return Gray(w, h, px)
    }

    private fun texture(seed: Int = 42): FloatArray {
        val r = Random(seed)
        return FloatArray(40 * 40) { i -> if (((i % 40) / 8 + (i / 40) / 8) % 2 == 0) 220f else 20f + r.nextFloat() * 30f }
    }

    @Test
    fun fftRoundTrip() {
        val n = 16
        val re = FloatArray(n * n) { (it * 7 % 13).toFloat() }
        val im = FloatArray(n * n)
        val orig = re.copyOf()
        Fft.forward2d(re, im, n)
        Fft.inverse2d(re, im, n)
        for (i in orig.indices) assertEquals(orig[i], re[i], 1e-3f)
    }

    @Test
    fun followsAMovingTarget() {
        var x = 100
        var y = 80
        val first = scene(x, y)
        val m = Mosse(first, Box(x / w.toFloat(), y / h.toFloat(), (x + 40) / w.toFloat(), (y + 40) / h.toFloat()))
        for (frame in 1..40) {
            x += 3
            y += 1
            // New background noise every frame, like a real camera.
            val psr = m.update(scene(x, y, seed = frame))
            assertTrue("frame $frame psr $psr", psr > Mosse.LOST)
        }
        assertEquals(x + 20f, m.cx, 4f)
        assertEquals(y + 20f, m.cy, 4f)
    }

    @Test
    fun noticesWhenTheTargetIsGone() {
        val first = scene(100, 80)
        val m = Mosse(first, Box(100 / 320f, 80 / 240f, 140 / 320f, 120 / 240f))
        val gone = Gray(w, h, FloatArray(w * h) { 60f + Random(it).nextFloat() * 40f })
        var psr = 0f
        repeat(3) { psr = m.update(gone) }
        assertTrue("psr $psr", psr < Mosse.SURE)
    }
}
