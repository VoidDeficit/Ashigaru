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

/** The detection models in the app's assets. */
enum class Model(val file: String, val title: String) {
    Fast("efficientdet_lite0.tflite", "Schnell"),
    Accurate("efficientdet_lite2.tflite", "Genau"),
}

/**
 * Finds things in pictures, on the phone: MediaPipe's object detector with EfficientDet (Apache-2.0), all 80 kinds
 * it knows. Delivers boxes in picture coordinates 0..1. Never queues: a picture that comes while the last one is
 * still being looked at is skipped. Tries the graphics chip first, falls back to the processor if that fails.
 */
class Detector(
    private val context: Context,
    private val model: Model,
    private val threshold: Float,
    private val onFound: (List<Box>, Long) -> Unit,
) {
    private val busy = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private var detector: ObjectDetector
    @Volatile var onGpu = false
        private set

    init {
        detector = try {
            make(Delegate.GPU).also { onGpu = true }
        } catch (e: Throwable) {
            make(Delegate.CPU)
        }
    }

    private fun make(delegate: Delegate): ObjectDetector {
        val base = BaseOptions.builder().setModelAssetPath(model.file).setDelegate(delegate).build()
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setMaxResults(10)
            .setScoreThreshold(threshold)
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
            .setErrorListener {
                if (onGpu) failed.set(true)
                busy.set(false)
            }
            .build()
        return ObjectDetector.createFromOptions(context, options)
    }

    @Synchronized
    fun submit(bitmap: Bitmap) {
        if (!busy.compareAndSet(false, true)) return
        // The graphics chip refused this model while running: carry on with the processor.
        if (failed.getAndSet(false)) {
            detector.close()
            detector = make(Delegate.CPU)
            onGpu = false
        }
        try {
            detector.detectAsync(BitmapImageBuilder(bitmap).build(), SystemClock.uptimeMillis())
        } catch (e: Exception) {
            if (onGpu) failed.set(true)
            busy.set(false)
        }
    }

    @Synchronized
    fun close() = detector.close()
}
