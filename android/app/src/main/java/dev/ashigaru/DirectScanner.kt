package dev.ashigaru

import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Looks at the camera's Wi-Fi Direct info screen with the phone camera and reads it on the device
 * (ML Kit text recognition, bundled model, nothing sent anywhere). Reports as soon as SSID and
 * password are both found; until then it keeps looking.
 */
@Composable
internal fun DirectScanner(onFound: (DirectInfo) -> Unit, modifier: Modifier = Modifier) {
    val owner = LocalLifecycleOwner.current
    val found = remember { mutableStateOf(DirectInfo()) }
    val report by rememberUpdatedState(onFound)
    val session = remember {
        ScanSession { text ->
            val merged = found.value.fill(parseDirectInfo(text))
            if (merged != found.value) {
                found.value = merged
                if (merged.complete) report(merged)
            }
        }
    }
    DisposableEffect(session) { onDispose { session.close() } }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val view = PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
            session.start(view, owner)
            view
        },
    )
}

/** Camera, analyser and recogniser of one scanning session; closed when the scanner leaves the screen. */
private class ScanSession(private val onText: (String) -> Unit) {
    private val executor = Executors.newSingleThreadExecutor()
    private val recognizer: TextRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    @Volatile private var provider: ProcessCameraProvider? = null
    @Volatile private var closed = false
    private var bound = false

    fun start(view: PreviewView, owner: LifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(view.context)
        future.addListener({
            if (closed) return@addListener
            try {
                val p = future.get()
                provider = p
                val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                val resolution = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(android.util.Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                    ).build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolution)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(executor, TextAnalyzer(recognizer) { text -> if (!closed) onText(text) })
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                bound = true
            } catch (_: Exception) {
                // No camera or no free camera: the screen stays dark, the fields can still be filled by hand.
            }
        }, ContextCompat.getMainExecutor(view.context))
    }

    fun close() {
        closed = true
        try {
            if (bound) provider?.unbindAll()
        } catch (_: Exception) {
        }
        try {
            recognizer.close()
        } catch (_: Exception) {
        }
        executor.shutdownNow()
    }
}

/** Every ~300 ms one picture to the text recogniser; older pictures are dropped. */
private class TextAnalyzer(private val recognizer: TextRecognizer, private val onText: (String) -> Unit) : ImageAnalysis.Analyzer {
    private val busy = AtomicBoolean(false)
    @Volatile private var last = 0L

    override fun analyze(image: ImageProxy) {
        val now = SystemClock.uptimeMillis()
        if (busy.get() || now - last < 300) {
            image.close()
            return
        }
        last = now
        if (!busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        val rotation = image.imageInfo.rotationDegrees
        val bitmap = try {
            image.toBitmap()
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
        if (bitmap == null) {
            busy.set(false)
            return
        }
        recognizer.process(InputImage.fromBitmap(bitmap, rotation))
            .addOnSuccessListener { result -> onText(result.text) }
            .addOnCompleteListener { busy.set(false) }
    }
}
