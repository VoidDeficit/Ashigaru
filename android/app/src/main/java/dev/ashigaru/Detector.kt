package dev.ashigaru

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Finds people in camera pictures, on the phone. MediaPipe's object detector with EfficientDet-Lite0
 * (Apache-2.0), only the class "person". Delivers boxes in picture coordinates 0..1, upright.
 */
class Detector(context: Context, private val onPeople: (List<Box>, Long, Float) -> Unit) : ImageAnalysis.Analyzer {
    private val busy = AtomicBoolean(false)
    private var aspect = 1f
    private val detector: ObjectDetector

    init {
        val base = BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").setDelegate(Delegate.CPU).build()
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setMaxResults(6)
            .setScoreThreshold(0.4f)
            .setCategoryAllowlist(listOf("person"))
            .setResultListener { result, image ->
                val w = image.width.toFloat()
                val h = image.height.toFloat()
                val boxes = result.detections().map {
                    val b = it.boundingBox()
                    Box(b.left / w, b.top / h, b.right / w, b.bottom / h)
                }
                busy.set(false)
                onPeople(boxes, result.timestampMs(), w / h)
            }
            .setErrorListener { busy.set(false) }
            .build()
        detector = ObjectDetector.createFromOptions(context, options)
    }

    override fun analyze(image: ImageProxy) {
        // Drop pictures while the last one is still being looked at: always the newest, never a queue.
        if (!busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        val bitmap = try {
            upright(image.toBitmap(), image.imageInfo.rotationDegrees)
        } finally {
            image.close()
        }
        look(bitmap)
    }

    /** A picture from elsewhere, such as the Sony's live view. Skipped while the last one is still being looked at. */
    fun submit(bitmap: Bitmap) {
        if (busy.compareAndSet(false, true)) look(bitmap)
    }

    private fun look(bitmap: Bitmap) {
        aspect = bitmap.width.toFloat() / bitmap.height
        try {
            detector.detectAsync(BitmapImageBuilder(bitmap).build(), SystemClock.uptimeMillis())
        } catch (e: Exception) {
            busy.set(false)
        }
    }

    private fun upright(b: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return b
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    fun close() = detector.close()
}
