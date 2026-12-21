package dev.ashigaru

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/** A grey picture, values 0..255, row by row. */
class Gray(val w: Int, val h: Int, val px: FloatArray) {
    operator fun get(x: Int, y: Int) = px[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]

    /** Bilinear sample at a fractional position. */
    fun at(x: Float, y: Float): Float {
        val x0 = kotlin.math.floor(x).toInt()
        val y0 = kotlin.math.floor(y).toInt()
        val fx = x - x0
        val fy = y - y0
        val a = this[x0, y0] * (1 - fx) + this[x0 + 1, y0] * fx
        val b = this[x0, y0 + 1] * (1 - fx) + this[x0 + 1, y0 + 1] * fx
        return a * (1 - fy) + b * fy
    }
}

/**
 * Ashigaru's own tracker: a MOSSE correlation filter (Bolme et al., CVPR 2010), written from the paper.
 * It learns what the target looks like from the first frame on and keeps learning while it is sure.
 * Works for anything, not just known object classes. One update costs a few FFTs of 64 × 64: milliseconds.
 */
class Mosse(img: Gray, box: Box) {
    companion object {
        const val N = 64
        private const val RATE = 0.125f
        /** Peak to sidelobe ratio: above this the tracker is sure, below LOST it has lost the target. */
        const val SURE = 7f
        const val LOST = 4.5f
    }

    // Target centre and size in pixels of the grey picture.
    var cx = box.cx * img.w
        private set
    var cy = box.cy * img.h
        private set
    private var bw = box.w * img.w
    private var bh = box.h * img.h
    var psr = 0f
        private set

    private val window = FloatArray(N * N) { i ->
        val x = i % N
        val y = i / N
        (0.5f - 0.5f * cos(2 * PI * x / (N - 1)).toFloat()) * (0.5f - 0.5f * cos(2 * PI * y / (N - 1)).toFloat())
    }
    private val gRe: FloatArray
    private val gIm: FloatArray
    private val aRe = FloatArray(N * N)
    private val aIm = FloatArray(N * N)
    private val bRe = FloatArray(N * N)

    init {
        // Wanted answer: a sharp peak in the middle.
        val s = 2f
        val g = FloatArray(N * N) { i ->
            val dx = (i % N) - N / 2
            val dy = (i / N) - N / 2
            exp(-(dx * dx + dy * dy) / (2 * s * s))
        }
        gRe = g.copyOf()
        gIm = FloatArray(N * N)
        Fft.forward2d(gRe, gIm, N)
        // Learn from the first frame and a few shifted copies, so one picture is enough to start.
        // A patch taken a bit off-centre shows the target shifted the other way, so the wanted peak moves too.
        for ((ox, oy) in listOf(0f to 0f, 2f to 0f, -2f to 0f, 0f to 2f, 0f to -2f, 1.5f to 1.5f, -1.5f to -1.5f, 1.5f to -1.5f)) {
            learn(img, cx + ox * stepX(), cy + oy * stepY(), first = true, shiftX = -ox, shiftY = -oy)
        }
    }

    /** The box where the target is now, in 0..1. */
    fun box(img: Gray) = Box((cx - bw / 2) / img.w, (cy - bh / 2) / img.h, (cx + bw / 2) / img.w, (cy + bh / 2) / img.h)

    /** Re-centre and re-size from a detector that is sure where the target is. */
    fun anchor(img: Gray, b: Box) {
        cx = 0.5f * cx + 0.5f * b.cx * img.w
        cy = 0.5f * cy + 0.5f * b.cy * img.h
        bw = 0.7f * bw + 0.3f * b.w * img.w
        bh = 0.7f * bh + 0.3f * b.h * img.h
    }

    /** Finds the target in the new picture. Returns the confidence (peak to sidelobe ratio). */
    fun update(img: Gray): Float {
        val (re, im) = patch(img, cx, cy)
        Fft.forward2d(re, im, N)
        // Response = IFFT(H* · F), H* = A / B
        for (i in 0 until N * N) {
            val hr = aRe[i] / bRe[i]
            val hi = aIm[i] / bRe[i]
            val r = hr * re[i] - hi * im[i]
            val m = hr * im[i] + hi * re[i]
            re[i] = r
            im[i] = m
        }
        Fft.inverse2d(re, im, N)
        var best = 0
        for (i in 1 until N * N) if (re[i] > re[best]) best = i
        psr = psr(re, best)
        val px = best % N
        val py = best / N
        // Sub-pixel peak, then from patch to picture pixels.
        val dx = px - N / 2 + parabola(re[(py) * N + (px - 1).coerceAtLeast(0)], re[best], re[py * N + (px + 1).coerceAtMost(N - 1)])
        val dy = py - N / 2 + parabola(re[(py - 1).coerceAtLeast(0) * N + px], re[best], re[(py + 1).coerceAtMost(N - 1) * N + px])
        if (psr >= LOST) {
            cx = (cx + dx * stepX()).coerceIn(0f, img.w - 1f)
            cy = (cy + dy * stepY()).coerceIn(0f, img.h - 1f)
        }
        // Keep learning only while sure, so the filter does not learn the background.
        if (psr >= SURE) learn(img, cx, cy)
        return psr
    }

    private fun parabola(l: Float, c: Float, r: Float): Float {
        val d = l - 2 * c + r
        return if (d < 0) (0.5f * (l - r) / d).coerceIn(-0.5f, 0.5f) else 0f
    }

    private fun psr(r: FloatArray, peak: Int): Float {
        val px = peak % N
        val py = peak / N
        var sum = 0.0
        var sq = 0.0
        var n = 0
        for (i in 0 until N * N) {
            val x = i % N
            val y = i / N
            if (kotlin.math.abs(x - px) <= 5 && kotlin.math.abs(y - py) <= 5) continue
            sum += r[i]
            sq += r[i] * r[i]
            n++
        }
        val mean = sum / n
        val sd = sqrt((sq / n - mean * mean).coerceAtLeast(1e-12))
        return ((r[peak] - mean) / sd).toFloat()
    }

    /** Picture pixels per patch pixel; a little context around the box helps tell target from background. */
    private fun stepX() = bw * 1.5f / N
    private fun stepY() = bh * 1.5f / N

    private fun learn(img: Gray, x: Float, y: Float, first: Boolean = false, shiftX: Float = 0f, shiftY: Float = 0f) {
        val (re, im) = patch(img, x, y)
        Fft.forward2d(re, im, N)
        val (gr, gi) = if (shiftX == 0f && shiftY == 0f) gRe to gIm else shifted(shiftX, shiftY)
        for (i in 0 until N * N) {
            // A = G · conj(F), B = F · conj(F); at the start summed over all copies, later a running average.
            val nr = gr[i] * re[i] + gi[i] * im[i]
            val ni = gi[i] * re[i] - gr[i] * im[i]
            val nb = re[i] * re[i] + im[i] * im[i] + 1e-2f
            if (first) {
                aRe[i] += nr; aIm[i] += ni; bRe[i] += nb
            } else {
                aRe[i] = (1 - RATE) * aRe[i] + RATE * nr
                aIm[i] = (1 - RATE) * aIm[i] + RATE * ni
                bRe[i] = (1 - RATE) * bRe[i] + RATE * nb
            }
        }
    }

    private fun shifted(sx: Float, sy: Float): Pair<FloatArray, FloatArray> {
        val s = 2f
        val g = FloatArray(N * N) { i ->
            val dx = (i % N) - N / 2 - sx
            val dy = (i / N) - N / 2 - sy
            exp(-(dx * dx + dy * dy) / (2 * s * s))
        }
        val im = FloatArray(N * N)
        Fft.forward2d(g, im, N)
        return g to im
    }

    /** The target area scaled to N × N, log brightness, normalised, faded at the edges. */
    private fun patch(img: Gray, x: Float, y: Float): Pair<FloatArray, FloatArray> {
        val re = FloatArray(N * N)
        val sw = stepX()
        val sh = stepY()
        var mean = 0.0
        for (i in 0 until N * N) {
            val v = ln(1f + img.at(x + ((i % N) - N / 2) * sw, y + ((i / N) - N / 2) * sh))
            re[i] = v
            mean += v
        }
        mean /= N * N
        var sq = 0.0
        for (v in re) sq += (v - mean) * (v - mean)
        val sd = sqrt(sq / (N * N)).toFloat().coerceAtLeast(1e-5f)
        for (i in 0 until N * N) re[i] = ((re[i] - mean.toFloat()) / sd) * window[i]
        return re to FloatArray(N * N)
    }
}

/** In-place radix-2 FFT, enough for square power-of-two patches. */
object Fft {
    fun forward2d(re: FloatArray, im: FloatArray, n: Int) = run2d(re, im, n, false)

    fun inverse2d(re: FloatArray, im: FloatArray, n: Int) {
        run2d(re, im, n, true)
        val k = 1f / (n * n)
        for (i in re.indices) {
            re[i] *= k
            im[i] *= k
        }
    }

    private fun run2d(re: FloatArray, im: FloatArray, n: Int, inverse: Boolean) {
        val r = FloatArray(n)
        val m = FloatArray(n)
        for (y in 0 until n) {
            for (x in 0 until n) { r[x] = re[y * n + x]; m[x] = im[y * n + x] }
            fft(r, m, inverse)
            for (x in 0 until n) { re[y * n + x] = r[x]; im[y * n + x] = m[x] }
        }
        for (x in 0 until n) {
            for (y in 0 until n) { r[y] = re[y * n + x]; m[y] = im[y * n + x] }
            fft(r, m, inverse)
            for (y in 0 until n) { re[y * n + x] = r[y]; im[y * n + x] = m[y] }
        }
    }

    fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2 * PI / len * (if (inverse) 1 else -1)
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f
                var ci = 0f
                for (k in 0 until len / 2) {
                    val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k + len / 2] = re[i + k] - ar
                    im[i + k + len / 2] = im[i + k] - ai
                    re[i + k] += ar
                    im[i + k] += ai
                    val nr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }
}
