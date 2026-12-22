package dev.ashigaru

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy

/** What the picture shows right now. */
data class Sight(
    val things: List<Box> = emptyList(),
    val target: Box? = null,
    /** The tracker is sure where the target is. */
    val sure: Boolean = false,
    val aspect: Float = 4f / 3f,
    val note: String? = null,
    val fps: Float = 0f,
    /** When the picture arrived, ms of uptime. */
    val at: Long = 0L,
    val gpu: Boolean = false,
)

/**
 * Every picture goes through here, from the phone camera or the Sony. Two parts work together:
 * the detector knows 80 kinds of things but is slow and forgets between pictures; Ashigaru's own
 * tracker ([Mosse]) follows anything, every picture, in milliseconds. The detector corrects the
 * tracker when it recognises the target, and finds it again after the tracker lost it.
 */
class Vision(private val context: Context, private val onSight: (Sight) -> Unit) : ImageAnalysis.Analyzer {
    @Volatile private var detector = make(Model.Fast, 0.35f)

    private fun make(model: Model, threshold: Float) =
        Detector(context, model, threshold) { boxes, _ -> synchronized(this) { found = boxes; foundAt = SystemClock.uptimeMillis() } }

    /** Switch model or threshold; the old detector is closed. */
    fun configure(model: Model, threshold: Float) {
        val old = detector
        detector = make(model, threshold)
        old.close()
    }
    private var found = emptyList<Box>()
    private var foundAt = 0L

    private var gray: Gray? = null
    private var mosse: Mosse? = null
    private var label = ""
    private var unsureSince = 0L
    private var pending: Box? = null
    private var lastFrame = 0L
    private var fps = 0f
    var patienceMs = 2000L

    companion object {
        /** Width of the grey picture the tracker works on: enough detail, little work. */
        const val WORK = 320
    }

    override fun analyze(image: ImageProxy) {
        val b = try {
            upright(image.toBitmap(), image.imageInfo.rotationDegrees)
        } finally {
            image.close()
        }
        submit(b)
    }

    /** One picture. Runs on the caller's thread; the detector runs on its own. */
    fun submit(bitmap: Bitmap) {
        val now = SystemClock.uptimeMillis()
        if (lastFrame > 0) fps = 0.9f * fps + 0.1f * (1000f / (now - lastFrame).coerceAtLeast(1))
        lastFrame = now
        val g = toGray(bitmap)
        detector.submit(bitmap)
        val sight = synchronized(this) { step(g, now, bitmap.width.toFloat() / bitmap.height) }
        onSight(sight.copy(at = now, gpu = detector.onGpu))
    }

    private fun step(g: Gray, now: Long, aspect: Float): Sight {
        gray = g
        pending?.let {
            mosse = Mosse(g, it)
            label = it.label
            unsureSince = 0
            pending = null
        }
        val things = if (now - foundAt < 600) found else emptyList()
        val m = mosse ?: return Sight(things, aspect = aspect, fps = fps)
        val psr = m.update(g)
        var box = m.box(g).copy(label = label)
        val sure = psr >= Mosse.LOST
        // The detector sees the same kind of thing where the tracker is: let it fix place and size.
        val same = things.filter { label.isEmpty() || it.label == label }
        val match = same.maxByOrNull { it.iou(box) }?.takeIf { it.iou(box) > 0.3f }
        if (match != null) {
            m.anchor(g, match)
            box = m.box(g).copy(label = label)
        }
        if (sure || match != null) {
            unsureSince = 0
            return Sight(things, box, true, aspect, fps = fps)
        }
        if (unsureSince == 0L) unsureSince = now
        // Lost: the detector may still see it near where it was going.
        val again = same.filter { kotlin.math.abs(it.cx - box.cx) < 0.25f && kotlin.math.abs(it.cy - box.cy) < 0.25f }
            .minByOrNull { kotlin.math.abs(it.area - box.area) }
        if (again != null && label.isNotEmpty()) {
            mosse = Mosse(g, again)
            unsureSince = 0
            return Sight(things, again, true, aspect, fps = fps)
        }
        if (now - unsureSince > patienceMs) {
            mosse = null
            return Sight(things, null, false, aspect, "Ziel verloren", fps)
        }
        return Sight(things, box, false, aspect, fps = fps)
    }

    /** Follow what is at this point: the smallest recognised thing there, else a square around the point. */
    @Synchronized
    fun pickAt(x: Float, y: Float) {
        val hit = found.filter { it.contains(x, y) }.minByOrNull { it.area }
        pending = hit ?: Box(x - 0.08f, y - 0.08f, x + 0.08f, y + 0.08f)
    }

    /** Follow whatever is in this frame, known or not. */
    @Synchronized
    fun pick(b: Box) {
        if (b.w > 0.02f && b.h > 0.02f) pending = b.copy(label = "")
    }

    @Synchronized
    fun end() {
        mosse = null
        pending = null
    }

    val following get() = mosse != null || pending != null

    fun close() = detector.close()

    private fun toGray(b: Bitmap): Gray {
        val h = (WORK * b.height / b.width).coerceAtLeast(1)
        val s = Bitmap.createScaledBitmap(b, WORK, h, true)
        val px = IntArray(WORK * h)
        s.getPixels(px, 0, WORK, 0, 0, WORK, h)
        if (s !== b) s.recycle()
        return Gray(WORK, h, FloatArray(px.size) { i ->
            val c = px[i]
            0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        })
    }

    private fun upright(b: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return b
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }
}
