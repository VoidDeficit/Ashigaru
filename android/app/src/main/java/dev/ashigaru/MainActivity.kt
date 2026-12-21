package dev.ashigaru

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.material3.OutlinedTextField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.min
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import kotlin.math.max

// The desktop app's palette, so both look alike.
private val Ink = Color(0xFF131925)
private val Cloth = Color(0xFF1C2535)
private val Fold = Color(0xFF29354A)
private val Seam = Color(0xFF3E4E69)
private val Washi = Color(0xFFECE7DB)
private val Faded = Color(0xFF9DA9BC)
private val Vermilion = Color(0xFFC83A24)
private val Blush = Color(0xFFFF9E8A)
private val Brass = Color(0xFFE9B558)
private val Corner = RoundedCornerShape(14.dp)

class MainActivity : ComponentActivity() {
    private lateinit var gimbal: Gimbal
    private var granted by mutableStateOf(false)

    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        granted = r.values.all { it }
    }

    private val needed = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.CAMERA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gimbal = Gimbal(this)
        granted = needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (!granted) ask.launch(needed)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Brass, onPrimary = Ink, secondary = Seam, background = Ink, onBackground = Washi,
                    surface = Cloth, onSurface = Washi, surfaceVariant = Fold, onSurfaceVariant = Faded,
                    secondaryContainer = Fold, onSecondaryContainer = Washi, outline = Seam, error = Vermilion,
                ),
            ) {
                Surface(Modifier.fillMaxSize(), color = Ink) {
                    if (granted) App(gimbal) else Column(
                        Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center,
                    ) {
                        Text("Ashigaru", color = Washi, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Text("Braucht Bluetooth für den Gimbal und die Kamera für das Bild.", color = Faded)
                        Spacer(Modifier.height(20.dp))
                        Primary("Erlauben", modifier = Modifier.fillMaxWidth()) { ask.launch(needed) }
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Out of sight means out of control: never keep moving in the background.
        gimbal.arm(false)
    }

    override fun onDestroy() {
        gimbal.disconnect()
        super.onDestroy()
    }
}

@Composable
private fun App(gimbal: Gimbal) {
    val s by gimbal.state.collectAsState()
    Column(
        Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Header(gimbal, s)
        if (s.connected == null) GimbalSearch(gimbal, s)
        Camera(gimbal, s)
        if (s.connected != null) Controls(gimbal, s)
        Text(
            "Inoffiziell, nicht mit DJI oder Sony verbunden.", color = Faded, fontSize = 11.sp,
            modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp), textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Header(gimbal: Gimbal, s: GimbalState) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Ashigaru", color = Washi, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Text(
                s.connected ?: if (s.scanning) "Suche Gimbal …" else "Kein Gimbal verbunden",
                color = Faded, fontSize = 13.sp,
            )
        }
        Pill(
            when {
                s.connected == null -> "Getrennt"
                s.armed -> "Bewegung frei"
                else -> "Gesperrt"
            },
            if (s.armed) Brass else Faded,
        )
    }
    s.message?.let { Text(it, color = Blush, fontSize = 13.sp) }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text, color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.border(1.dp, color.copy(alpha = 0.6f), CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

/** All sections share this look. */
@Composable
private fun Card(title: String? = null, trailing: @Composable (() -> Unit)? = null, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Cloth, Corner).border(1.dp, Fold, Corner).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (title != null || trailing != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title ?: "", color = Faded, fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp,
                modifier = Modifier.weight(1f))
            trailing?.invoke()
        }
        content()
    }
}

/** A row of choices of which exactly one is on. */
@Composable
private fun <T> Segments(options: List<Pair<String, T>>, now: T?, enabled: Boolean = true, pick: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(10.dp)).padding(3.dp)) {
        for ((name, v) in options) {
            val on = v == now
            Text(
                name, color = if (on) Ink else if (enabled) Washi else Faded, fontSize = 14.sp,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f).background(if (on) Brass else Color.Transparent, RoundedCornerShape(8.dp))
                    .clickable(enabled = enabled && !on) { pick(v) }.padding(vertical = 9.dp),
            )
        }
    }
}

@Composable
private fun Toggle(title: String, detail: String?, on: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Washi, fontSize = 15.sp)
            detail?.let { Text(it, color = Faded, fontSize = 12.sp) }
        }
        Switch(
            checked = on, onCheckedChange = set, enabled = enabled,
            colors = SwitchDefaults.colors(checkedThumbColor = Ink, checkedTrackColor = Brass, uncheckedTrackColor = Ink),
        )
    }
}

@Composable
private fun Level(title: String, value: Float, range: ClosedFloatingPointRange<Float>, shown: String, set: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Washi, fontSize = 14.sp, modifier = Modifier.width(104.dp))
        Slider(
            value = value, onValueChange = set, valueRange = range, modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(thumbColor = Brass, activeTrackColor = Brass, inactiveTrackColor = Fold),
        )
        Text(shown, color = Faded, fontSize = 13.sp, textAlign = TextAlign.End, modifier = Modifier.width(52.dp))
    }
}

@Composable
private fun Primary(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled, modifier = modifier.height(44.dp), shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Brass, contentColor = Ink, disabledContainerColor = Fold),
    ) { Text(text, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun Secondary(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, enabled = enabled, modifier = modifier.height(44.dp), shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Seam), colors = ButtonDefaults.outlinedButtonColors(contentColor = Washi),
    ) { Text(text) }
}

@Composable
private fun GimbalSearch(gimbal: Gimbal, s: GimbalState) {
    Card("GIMBAL", trailing = {
        if (s.scanning) Text("Suche …", color = Faded, fontSize = 13.sp)
    }) {
        s.connecting?.let { Text("Verbinde mit $it …", color = Faded, fontSize = 14.sp) }
        for (f in s.found) {
            Row(
                Modifier.fillMaxWidth().background(Fold, RoundedCornerShape(10.dp)).clickable { gimbal.connect(f) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(f.name, color = Washi, modifier = Modifier.weight(1f))
                Text("${f.rssi} dBm", color = Faded, fontSize = 12.sp)
            }
        }
        if (s.found.isEmpty() && !s.scanning) {
            Text("Gimbal einschalten und die Ronin-App schließen: Er nimmt nur eine Verbindung an.", color = Faded, fontSize = 13.sp)
        }
        if (!s.scanning) Primary("Gimbal suchen", modifier = Modifier.fillMaxWidth()) { gimbal.scan() }
    }
}

@Composable
private fun Camera(gimbal: Gimbal, s: GimbalState) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val prefs = remember { context.getSharedPreferences("ashigaru", android.content.Context.MODE_PRIVATE) }
    var sight by remember { mutableStateOf(Sight()) }
    var following by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val pilot = remember { Pilot(FollowSettings(max = prefs.getFloat("max", 0.6f), lead = prefs.getFloat("lead", 0.25f))) }
    val armed by rememberUpdatedState(s.armed)

    val vision = remember {
        Vision(context) { now ->
            sight = now
            val t = now.target
            if (t != null && now.sure) {
                val st = pilot.steer(t, SystemClock.uptimeMillis())
                if (armed) gimbal.stick(st[0], st[1])
            } else if (now.note != null) {
                // Lost for good: stand still, say so.
                gimbal.stop()
                pilot.reset()
                note = now.note
            } else if (t != null) gimbal.stop() // unsure: wait instead of steering at a guess
        }
    }
    DisposableEffect(Unit) { onDispose { vision.close() } }

    // Where the pictures come from: the phone's own camera or the Sony's live view over Wi-Fi.
    var sony by remember { mutableStateOf(prefs.getBoolean("sony", false)) }
    var host by remember { mutableStateOf(prefs.getString("sony_host", "") ?: "") }
    var sonyOn by remember { mutableStateOf(false) }
    var sonyState by remember { mutableStateOf<String?>(null) }
    var frame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(sony, sonyOn) {
        frame = null
        if (!sony || !sonyOn) return@LaunchedEffect
        prefs.edit().putString("sony_host", host.trim()).apply()
        sonyState = "Verbinde … Beim ersten Mal an der Kamera „Kopplung“ wählen und mit OK bestätigen."
        try {
            withContext(Dispatchers.IO) {
                SonyWifi.open(host.trim(), phoneId(prefs)).use { cam ->
                    sonyState = null
                    while (isActive) {
                        val jpeg = cam.picture()
                        if (jpeg == null) {
                            delay(20)
                            continue
                        }
                        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
                        frame = b
                        vision.submit(b)
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            sonyState = e.message ?: "Verbindung zur Kamera verloren"
            sonyOn = false
        }
    }

    fun stopFollowing() {
        following = false
        vision.end()
        pilot.reset()
        gimbal.stop()
    }

    Card("BILD", trailing = { if (sight.fps > 0) Text("%.0f B/s".format(sight.fps), color = Faded, fontSize = 12.sp) }) {
        Segments(listOf("Handykamera" to false, "Sony · WLAN" to true), sony) {
            sony = it
            sonyOn = false
            prefs.edit().putBoolean("sony", it).apply()
        }
        if (sony) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host, onValueChange = { host = it }, singleLine = true, enabled = !sonyOn,
                    placeholder = { Text("IP der Kamera, z. B. 10.78.5.155") }, modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Brass, unfocusedBorderColor = Seam, cursorColor = Brass,
                        focusedContainerColor = Ink, unfocusedContainerColor = Ink, disabledContainerColor = Ink,
                    ),
                )
                if (sonyOn) Secondary("Trennen") { sonyOn = false }
                else Primary("Verbinden", enabled = host.isNotBlank()) { sonyState = null; sonyOn = true }
            }
            sonyState?.let { Text(it, color = Faded, fontSize = 13.sp) }
        }

        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).clip(RoundedCornerShape(10.dp)).background(Color.Black)) {
            if (sony) {
                frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                    ?: Text(if (sonyOn) "Warte auf Bild …" else "Mit der Kamera verbinden",
                        color = Faded, modifier = Modifier.align(Alignment.Center))
            } else AndroidView(
                onRelease = { ProcessCameraProvider.getInstance(it.context).get().unbindAll() },
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val view = PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
                    val future = ProcessCameraProvider.getInstance(ctx)
                    future.addListener({
                        val provider = future.get()
                        val ratio = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
                        val preview = Preview.Builder().setResolutionSelector(ratio).build().also {
                            it.surfaceProvider = view.surfaceProvider
                        }
                        val analysis = ImageAnalysis.Builder()
                            .setResolutionSelector(ratio)
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                            .build().also { it.setAnalyzer(Executors.newSingleThreadExecutor(), vision) }
                        provider.unbindAll()
                        provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    }, ContextCompat.getMainExecutor(ctx))
                    view
                },
            )
            Overlay(sight, following, pilot) { pick ->
                // Tap: follow what is there. Drag: follow whatever is inside the frame.
                if (pick.w < 0.01f) vision.pickAt(pick.cx, pick.cy) else vision.pick(pick)
                following = true
                note = null
                pilot.reset()
            }
            val badge = when {
                !following -> "Tippe auf etwas oder zieh einen Rahmen"
                sight.target == null -> "Suche Ziel …"
                !s.armed -> "Bewegung gesperrt: Gimbal folgt nicht"
                !sight.sure -> "Unsicher, warte …"
                else -> "Folge " + (sight.target?.label?.let(::kind)?.takeIf { it.isNotEmpty() } ?: "Ziel")
            }
            Text(
                badge, color = Washi, fontSize = 13.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(10.dp).background(Ink.copy(alpha = 0.75f), CircleShape)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val seen = sight.things.groupingBy { kind(it.label) }.eachCount().entries.sortedByDescending { it.value }
            Text(
                if (seen.isEmpty()) "Nichts erkannt" else seen.take(3).joinToString(" · ") { "${it.value} ${it.key}" },
                color = Faded, fontSize = 13.sp, modifier = Modifier.weight(1f),
            )
            if (following) Secondary("Loslassen") { stopFollowing() }
        }
        note?.let { Text(it, color = Blush, fontSize = 13.sp) }
    }

    Card("VERFOLGUNG") {
        var max by remember { mutableFloatStateOf(pilot.settings.max) }
        var lead by remember { mutableFloatStateOf(pilot.settings.lead) }
        var gain by remember { mutableFloatStateOf(pilot.settings.gain) }
        Level("Höchsttempo", max, 0.1f..1f, "${(max * 100).toInt()} %") {
            max = it; pilot.settings = pilot.settings.copy(max = it); prefs.edit().putFloat("max", it).apply()
        }
        Level("Biss", gain, 0.8f..4f, "%.1f×".format(gain)) {
            gain = it; pilot.settings = pilot.settings.copy(gain = it)
        }
        Level("Vorhalt", lead, 0f..0.6f, "%.2f s".format(lead)) {
            lead = it; pilot.settings = pilot.settings.copy(lead = it); prefs.edit().putFloat("lead", it).apply()
        }
        Text(
            "Biss: wie stark der Gimbal auf Abstand zur Mitte reagiert. Vorhalt: wie weit er vorausschaut, " +
                "damit er schnellen Bewegungen nicht hinterherhinkt. Zu viel davon lässt ihn pendeln.",
            color = Faded, fontSize = 12.sp,
        )
        var pan by remember { mutableStateOf(true) }
        var tilt by remember { mutableStateOf(true) }
        Toggle("Schwenken", "Links und rechts folgen", pan) { pan = it; pilot.settings = pilot.settings.copy(pan = it) }
        Toggle("Neigen", "Hoch und runter folgen", tilt) { tilt = it; pilot.settings = pilot.settings.copy(tilt = it) }
    }
}

/** Boxes over the picture. Tap to follow a thing, drag a frame to follow anything. */
@Composable
private fun Overlay(sight: Sight, following: Boolean, pilot: Pilot, pick: (Box) -> Unit) {
    var drag by remember { mutableStateOf<Pair<Offset, Offset>?>(null) }
    val latest by rememberUpdatedState(sight)
    val measurer = rememberTextMeasurer()
    Canvas(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { p ->
                    val (o, a) = shownRect(Size(size.width.toFloat(), size.height.toFloat()), latest.aspect)
                    val x = (p.x - o.x) / a.width
                    val y = (p.y - o.y) / a.height
                    if (x in 0f..1f && y in 0f..1f) pick(Box(x, y, x, y))
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { drag = it to it },
                    onDragCancel = { drag = null },
                    onDragEnd = {
                        drag?.let { (a, b) ->
                            val (o, r) = shownRect(Size(size.width.toFloat(), size.height.toFloat()), latest.aspect)
                            fun nx(v: Float) = ((v - o.x) / r.width).coerceIn(0f, 1f)
                            fun ny(v: Float) = ((v - o.y) / r.height).coerceIn(0f, 1f)
                            val box = Box(nx(min(a.x, b.x)), ny(min(a.y, b.y)), nx(max(a.x, b.x)), ny(max(a.y, b.y)))
                            if (box.w > 0.03f && box.h > 0.03f) pick(box)
                        }
                        drag = null
                    },
                ) { change, _ -> drag = drag?.let { it.first to change.position } }
            },
    ) {
        val (origin, area) = shownRect(size, sight.aspect)
        fun rect(b: Box) = Offset(origin.x + b.left * area.width, origin.y + b.top * area.height) to Size(b.w * area.width, b.h * area.height)
        val target = sight.target
        for (b in sight.things) {
            if (target != null && b.iou(target) > 0.5f) continue
            val (tl, sz) = rect(b)
            drawRoundRect(Washi.copy(alpha = 0.55f), tl, sz, CornerRadius(8f), style = Stroke(2.5f))
            val label = kind(b.label)
            if (label.isNotEmpty()) drawText(measurer, label, tl + Offset(8f, 6f),
                style = TextStyle(color = Washi.copy(alpha = 0.8f), fontSize = 11.sp))
        }
        if (target != null) {
            val (tl, sz) = rect(target)
            val c = if (sight.sure) Brass else Blush
            drawRoundRect(c, tl, sz, CornerRadius(10f), style = Stroke(6f))
            // Corner marks read as "locked on".
            val k = min(sz.width, sz.height) * 0.22f
            for ((x, y, dx, dy) in listOf(
                listOf(tl.x, tl.y, 1f, 1f), listOf(tl.x + sz.width, tl.y, -1f, 1f),
                listOf(tl.x, tl.y + sz.height, 1f, -1f), listOf(tl.x + sz.width, tl.y + sz.height, -1f, -1f),
            )) {
                drawLine(c, Offset(x, y), Offset(x + dx * k, y), 10f, StrokeCap.Round)
                drawLine(c, Offset(x, y), Offset(x, y + dy * k), 10f, StrokeCap.Round)
            }
        }
        drag?.let { (a, b) ->
            drawRect(Brass, Offset(min(a.x, b.x), min(a.y, b.y)), Size(kotlin.math.abs(b.x - a.x), kotlin.math.abs(b.y - a.y)),
                style = Stroke(4f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f))))
        }
        if (following) {
            val st = pilot.settings
            val aim = Offset(origin.x + st.aimX * area.width, origin.y + st.aimY * area.height)
            drawLine(Brass.copy(alpha = 0.7f), aim - Offset(18f, 0f), aim + Offset(18f, 0f), 3f)
            drawLine(Brass.copy(alpha = 0.7f), aim - Offset(0f, 18f), aim + Offset(0f, 18f), 3f)
        }
    }
}

/** German names for the kinds the detector knows best; the rest keep the detector's word. */
private fun kind(label: String) = when (label) {
    "person" -> "Person"
    "dog" -> "Hund"
    "cat" -> "Katze"
    "car" -> "Auto"
    "bicycle" -> "Fahrrad"
    "motorcycle" -> "Motorrad"
    "bird" -> "Vogel"
    "horse" -> "Pferd"
    "sports ball" -> "Ball"
    "bus" -> "Bus"
    "truck" -> "Lkw"
    "boat" -> "Boot"
    "skateboard" -> "Skateboard"
    "cup" -> "Tasse"
    "bottle" -> "Flasche"
    "cell phone" -> "Handy"
    else -> label
}

/** The phone's own id for the camera's pairing list; made once, then kept. */
private fun phoneId(prefs: android.content.SharedPreferences): ByteArray {
    prefs.getString("sony_id", null)?.let { return android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }
    val id = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    prefs.edit().putString("sony_id", android.util.Base64.encodeToString(id, android.util.Base64.NO_WRAP)).apply()
    return id
}

/** Where a picture of this aspect (width / height) sits inside the view with FIT_CENTER. */
private fun shownRect(view: Size, aspect: Float): Pair<Offset, Size> {
    val w = min(view.width, view.height * aspect)
    val h = w / aspect
    return Offset((view.width - w) / 2, (view.height - h) / 2) to Size(w, h)
}

@Composable
private fun Controls(gimbal: Gimbal, s: GimbalState) {
    Card("STEUERUNG") {
        Toggle(
            "Bewegung freigeben",
            s.attitude?.let { "Pan %+.0f°  ·  Tilt %+.0f°  ·  Roll %+.0f°".format(it.pan, it.tilt, it.roll) } ?: "Noch keine Lage gemeldet",
            s.armed,
        ) { gimbal.arm(it) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Stick(gimbal, s.armed)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Secondary("Zentrieren", enabled = s.armed, modifier = Modifier.fillMaxWidth()) { gimbal.center() }
                Button(
                    onClick = { gimbal.stop() }, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Vermilion, contentColor = Color.White),
                ) { Text("Stopp", fontWeight = FontWeight.SemiBold) }
            }
        }
    }
    Card("GIMBAL-EINSTELLUNGEN") {
        Setting("Folgetempo", Duml.Param.FollowSpeed, listOf("Langsam", "Mittel", "Schnell"), Duml.LEVELS.toList(), gimbal, s)
        Setting("Totzone", Duml.Param.Deadband, listOf("Klein", "Mittel", "Groß"), Duml.LEVELS.toList(), gimbal, s)
        Setting("Folgeverhalten", Duml.Param.Responsive, listOf("Sanft", "Direkt"), listOf(0, 1), gimbal, s)
        Toggle("Schlafmodus", null, s.asleep == true) { gimbal.sleep(it) }
    }
}

@Composable
private fun Setting(title: String, param: Duml.Param, names: List<String>, values: List<Int>, gimbal: Gimbal, s: GimbalState) {
    val now = s.params[param]
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row {
            Text(title, color = Washi, fontSize = 15.sp, modifier = Modifier.weight(1f))
            if (now == null) Text("unbekannt", color = Faded, fontSize = 12.sp)
        }
        Segments(names.zip(values), now) { gimbal.set(param, it) }
    }
}

/** Drag inside the circle: pan sideways, tilt up and down. Let go and it stops. */
@Composable
private fun Stick(gimbal: Gimbal, armed: Boolean) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    var held by remember { mutableStateOf(false) }
    // Keep asking while held, so the gimbal's 300 ms dead man never runs out.
    LaunchedEffect(held, armed) {
        while (held && armed) {
            // At most half speed by hand.
            gimbal.stick(knob.x * 0.5f, -knob.y * 0.5f)
            delay(100)
        }
        gimbal.stop()
    }
    Box(
        Modifier.size(160.dp).background(Ink, CircleShape).border(1.dp, if (armed) Seam else Fold, CircleShape).pointerInput(armed) {
            val r = size.width / 2f
            detectDragGestures(
                onDragStart = { held = true },
                onDragEnd = { held = false; knob = Offset.Zero },
                onDragCancel = { held = false; knob = Offset.Zero },
            ) { change, _ ->
                val p = change.position - Offset(r, r)
                val d = hypot(p.x, p.y)
                val q = if (d > r) p * (r / d) else p
                knob = Offset(q.x / r, q.y / r)
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.width / 2
            drawLine(Fold, Offset(r, r * 0.25f), Offset(r, r * 1.75f), 2f)
            drawLine(Fold, Offset(r * 0.25f, r), Offset(r * 1.75f, r), 2f)
            drawCircle(if (held) Brass else if (armed) Washi else Seam, r * 0.26f, Offset(r + knob.x * r * 0.7f, r + knob.y * r * 0.7f))
        }
    }
}
