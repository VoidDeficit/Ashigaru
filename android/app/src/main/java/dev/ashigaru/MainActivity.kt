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
import androidx.compose.material3.FilterChip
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

private val Ink = Color(0xFF111827)
private val Cloth = Color(0xFF1F2937)
private val Washi = Color(0xFFE5E7EB)
private val Faded = Color(0xFF9CA3AF)
private val Vermilion = Color(0xFFD63B26)
private val Gold = Color(0xFFE0B341)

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
            MaterialTheme(colorScheme = darkColorScheme(primary = Gold, background = Ink, surface = Cloth, onSurface = Washi)) {
                Surface(Modifier.fillMaxSize(), color = Ink) {
                    if (granted) App(gimbal) else Column(Modifier.padding(24.dp)) {
                        Text("Ashigaru braucht Bluetooth und Kamera.", color = Washi)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { ask.launch(needed) }) { Text("Erlauben") }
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
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Ashigaru", color = Washi, fontSize = 22.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            when {
                s.connected != null -> OutlinedButton(onClick = { gimbal.disconnect() }) { Text("Trennen") }
                s.scanning -> Text("Suche …", color = Faded)
                else -> Button(onClick = { gimbal.scan() }) { Text("Gimbal suchen") }
            }
        }
        s.message?.let { Text(it, color = Vermilion, fontSize = 13.sp) }
        if (s.connected == null) {
            s.connecting?.let { Text("Verbinde mit $it …", color = Faded) }
            for (f in s.found) {
                Row(
                    Modifier.fillMaxWidth().background(Cloth, RoundedCornerShape(10.dp)).clickable { gimbal.connect(f) }.padding(14.dp),
                ) {
                    Text(f.name, color = Washi, modifier = Modifier.weight(1f))
                    Text("${f.rssi} dBm", color = Faded)
                }
            }
            if (s.found.isEmpty() && !s.scanning) {
                Text(
                    "Gimbal einschalten und die Ronin-App schließen: Er nimmt nur eine Verbindung an.",
                    color = Faded, fontSize = 13.sp,
                )
            }
        }
        Camera(gimbal, s)
        if (s.connected != null) Controls(gimbal, s)
        Text("Inoffiziell, nicht mit DJI verbunden.", color = Faded, fontSize = 11.sp, modifier = Modifier.padding(bottom = 16.dp))
    }
}

@Composable
private fun Camera(gimbal: Gimbal, s: GimbalState) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var people by remember { mutableStateOf(emptyList<Box>()) }
    var aspect by remember { mutableFloatStateOf(3f / 4f) }
    var following by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val follower = remember { Follower() }
    var target by remember { mutableStateOf<Box?>(null) }

    val detector = remember {
        Detector(context) { boxes, ts, a ->
            people = boxes
            aspect = a
            if (follower.target != null) {
                val stick = follower.update(boxes, ts)
                target = follower.target
                if (stick != null) gimbal.stick(stick[0], stick[1])
                if (follower.lost) {
                    following = false
                    note = "Person aus den Augen verloren"
                    follower.end()
                }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { detector.close() } }

    // Where the pictures come from: the phone's own camera or the Sony's live view over Wi-Fi.
    val prefs = remember { context.getSharedPreferences("ashigaru", android.content.Context.MODE_PRIVATE) }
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
                            delay(30)
                            continue
                        }
                        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
                        frame = b
                        detector.submit(b)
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
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !sony, onClick = { sony = false; sonyOn = false; prefs.edit().putBoolean("sony", false).apply() },
            label = { Text("Handykamera") })
        FilterChip(selected = sony, onClick = { sony = true; prefs.edit().putBoolean("sony", true).apply() },
            label = { Text("Sony (WLAN)") })
    }
    if (sony) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = host, onValueChange = { host = it }, singleLine = true, enabled = !sonyOn,
                label = { Text("IP-Adresse der Kamera") }, modifier = Modifier.weight(1f),
            )
            if (sonyOn) OutlinedButton(onClick = { sonyOn = false }) { Text("Trennen") }
            else Button(onClick = { sonyState = null; sonyOn = true }, enabled = host.isNotBlank()) { Text("Verbinden") }
        }
        sonyState?.let { Text(it, color = Faded, fontSize = 13.sp) }
    }

    Box(
        Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color.Black, RoundedCornerShape(12.dp)),
    ) {
        if (sony) {
            frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                ?: Text("Kein Bild", color = Faded, modifier = Modifier.align(Alignment.Center))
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
                        .build().also { it.setAnalyzer(Executors.newSingleThreadExecutor(), detector) }
                    provider.unbindAll()
                    provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                }, ContextCompat.getMainExecutor(ctx))
                view
            },
        )
        // Boxes over the picture; tap one to follow that person.
        Canvas(
            Modifier.fillMaxSize().pointerInput(following) {
                detectTapGestures { p ->
                    if (!following) return@detectTapGestures
                    val shown = shownRect(Size(size.width.toFloat(), size.height.toFloat()), aspect)
                    val x = (p.x - shown.first.x) / shown.second.width
                    val y = (p.y - shown.first.y) / shown.second.height
                    people.filter { it.contains(x, y) }.minByOrNull { it.area }?.let {
                        follower.pick(it, SystemClock.uptimeMillis())
                        target = it
                        note = null
                    }
                }
            },
        ) {
            val (origin, area) = shownRect(size, aspect)
            for (b in people) {
                val chosen = target != null && b == target
                drawRect(
                    color = if (chosen) Gold else Washi.copy(alpha = 0.6f),
                    topLeft = Offset(origin.x + b.left * area.width, origin.y + b.top * area.height),
                    size = Size(b.w * area.width, b.h * area.height),
                    style = Stroke(width = if (chosen) 6f else 3f),
                )
            }
            val st = follower.settings
            drawCircle(Gold.copy(alpha = 0.7f), 10f, Offset(origin.x + st.aimX * area.width, origin.y + st.aimY * area.height), style = Stroke(3f))
        }
        val badge = when {
            following && target == null -> "Tippe auf eine Person"
            following && !s.armed -> "Bewegung ist gesperrt"
            following -> "Verfolgt"
            else -> null
        }
        badge?.let {
            Text(
                it, color = Ink, fontSize = 13.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(8.dp).background(Washi, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilterChip(
            selected = following,
            onClick = {
                following = !following
                if (!following) {
                    follower.end()
                    target = null
                    gimbal.stop()
                }
                note = null
            },
            label = { Text(if (following) "Verfolgung aus" else "Person verfolgen") },
        )
        Spacer(Modifier.width(12.dp))
        Text("${people.size} Person(en)", color = Faded, fontSize = 13.sp)
        note?.let {
            Spacer(Modifier.width(12.dp))
            Text(it, color = Vermilion, fontSize = 13.sp)
        }
    }
    if (following) {
        var max by remember { mutableFloatStateOf(follower.settings.max) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Höchsttempo", color = Faded, fontSize = 13.sp, modifier = Modifier.width(110.dp))
            Slider(
                value = max, onValueChange = { max = it; follower.settings = follower.settings.copy(max = it) },
                valueRange = 0.1f..0.8f, modifier = Modifier.weight(1f),
            )
            Text("${(max * 100).toInt()} %", color = Washi, fontSize = 13.sp, modifier = Modifier.width(48.dp))
        }
    }
}

/** The phone's own id for the camera's pairing list; made once, then kept. */
private fun phoneId(prefs: android.content.SharedPreferences): ByteArray {
    prefs.getString("sony_id", null)?.let { return android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }
    val id = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    prefs.edit().putString("sony_id", android.util.Base64.encodeToString(id, android.util.Base64.NO_WRAP)).apply()
    return id
}

/** Where a picture of this aspect sits inside the view with FIT_CENTER. */
private fun shownRect(view: Size, aspect: Float): Pair<Offset, Size> {
    val w = min(view.width, view.height * aspect)
    val h = w / aspect
    return Offset((view.width - w) / 2, (view.height - h) / 2) to Size(w, h)
}

@Composable
private fun Controls(gimbal: Gimbal, s: GimbalState) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Bewegung freigeben", color = Washi)
            Text(
                s.attitude?.let { "Pan %+.0f°  Tilt %+.0f°".format(it.pan, it.tilt) } ?: "Noch keine Lage gemeldet",
                color = Faded, fontSize = 12.sp,
            )
        }
        Switch(checked = s.armed, onCheckedChange = { gimbal.arm(it) })
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Stick(gimbal, s.armed)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { gimbal.center() }, enabled = s.armed) { Text("Zentrieren") }
            Button(
                onClick = { gimbal.stop() },
                colors = ButtonDefaults.buttonColors(containerColor = Vermilion, contentColor = Color.White),
            ) { Text("Stopp") }
        }
    }
    Section("Folgetempo", Duml.Param.FollowSpeed, listOf("Langsam", "Mittel", "Schnell"), Duml.LEVELS.toList(), gimbal, s)
    Section("Totzone", Duml.Param.Deadband, listOf("Klein", "Mittel", "Groß"), Duml.LEVELS.toList(), gimbal, s)
    Section("Folgeverhalten", Duml.Param.Responsive, listOf("Sanft", "Direkt"), listOf(0, 1), gimbal, s)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Schlafmodus", color = Washi, modifier = Modifier.weight(1f))
        Switch(checked = s.asleep == true, onCheckedChange = { gimbal.sleep(it) })
    }
}

@Composable
private fun Section(title: String, param: Duml.Param, names: List<String>, values: List<Int>, gimbal: Gimbal, s: GimbalState) {
    val now = s.params[param]
    Column {
        Text(title, color = Washi)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            names.zip(values).forEach { (name, v) ->
                FilterChip(selected = now == v, onClick = { if (now != v) gimbal.set(param, v) }, label = { Text(name) })
            }
        }
        if (now == null) Text("Unbekannt, bis du einmal wählst", color = Faded, fontSize = 12.sp)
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
        Modifier.size(180.dp).border(2.dp, if (armed) Faded else Cloth, CircleShape).pointerInput(armed) {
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
            drawCircle(if (held) Gold else Washi.copy(alpha = 0.8f), r * 0.28f, Offset(r + knob.x * r * 0.7f, r + knob.y * r * 0.7f))
        }
    }
}
