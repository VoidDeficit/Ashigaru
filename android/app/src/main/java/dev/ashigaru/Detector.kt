package dev.ashigaru

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Finds things in pictures, on the phone: MediaPipe's object detector with EfficientDet-Lite0 (Apache-2.0),
 * all 80 kinds it knows. Delivers boxes in picture coordinates 0..1. Never queues: a picture that comes while
 * the last one is still being looked at is skipped.
 */
class Detector(context: Context, private val onFound: (List<Box>, Long) -> Unit) {
    private val busy = AtomicBoolean(false)
    private val detector: ObjectDetector

    init {
        val base = BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").setDelegate(Delegate.CPU).build()
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setMaxResults(10)
            .setScoreThreshold(0.35f)
            .setResultListener { result, image ->
                val w = image.width.toFloat()
                val h = image.height.toFloat()
                val boxes = result.detections().map {
                    val b = it.boundingBox()
                    val c = it.categories().firstOrNull()
                    Box(b.left / w, b.top / h, b.right / w, b.bottom / h, c?.categoryName() ?: "", c?.score() ?: 0f)
                }
                busy.set(false)
                onFound(boxes, result.timestampMs())
            }
            .setErrorListener { busy.set(false) }
            .build()
        detector = ObjectDetector.createFromOptions(context, options)
    }

    fun submit(bitmap: Bitmap) {
        if (!busy.compareAndSet(false, true)) return
        try {
            detector.detectAsync(BitmapImageBuilder(bitmap).build(), SystemClock.uptimeMillis())
        } catch (e: Exception) {
            busy.set(false)
        }
    }

    fun close() = detector.close()
}
