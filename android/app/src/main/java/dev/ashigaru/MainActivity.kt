package dev.ashigaru

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// The desktop app's palette, so both look alike.
internal val Ink = Color(0xFF131925)
internal val Cloth = Color(0xFF1C2535)
internal val Fold = Color(0xFF29354A)
internal val Seam = Color(0xFF3E4E69)
internal val Washi = Color(0xFFECE7DB)
internal val Faded = Color(0xFF9DA9BC)
internal val Vermilion = Color(0xFFC83A24)
internal val Blush = Color(0xFFFF9E8A)
internal val Brass = Color(0xFFE9B558)
internal val Corner = RoundedCornerShape(14.dp)

class MainActivity : ComponentActivity() {
    private var granted by mutableStateOf(false)

    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = needed.all { p -> ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED }
    }

    private val needed = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.CAMERA,
        Manifest.permission.NEARBY_WIFI_DEVICES,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Full screen: the picture gets every pixel; swipe from the edge to see the bars.
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        Hub.init(this)
        Updater.init(this)
        Updater.check(auto = true)
        granted = needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        // The notification is optional: without it the connection still holds, it is just not shown.
        if (!granted) ask.launch(needed + Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Brass, onPrimary = Ink, secondary = Seam, background = Ink, onBackground = Washi,
                    surface = Cloth, onSurface = Washi, surfaceVariant = Fold, onSurfaceVariant = Faded,
                    secondaryContainer = Fold, onSecondaryContainer = Washi, outline = Seam, error = Vermilion,
                ),
            ) {
                Surface(Modifier.fillMaxSize(), color = Ink) {
                    if (granted) App() else Column(
                        Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center,
                    ) {
                        Text("Ashigaru", color = Washi, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Text("Braucht Bluetooth für den Gimbal, die Kamera fürs Bild und WLAN-Geräte in der Nähe für Wi-Fi Direct.", color = Faded)
                        Spacer(Modifier.height(20.dp))
                        Primary("Erlauben", modifier = Modifier.width(240.dp)) { ask.launch(needed + Manifest.permission.POST_NOTIFICATIONS) }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Hub.visible = true
    }

    override fun onResume() {
        super.onResume()
        // Back from the "install unknown apps" settings: carry on with the already downloaded update.
        Updater.onResume(this)
    }

    override fun onStop() {
        super.onStop()
        // Out of sight means no movement, but the connections stay: the service keeps them.
        Hub.visible = false
        Hub.gimbal.stop()
    }
}

private enum class Tab(val title: String) { Follow("Folgen"), Steer("Steuern"), Camera("Kamera"), Settings("Einstellungen") }

private enum class SettingsPart(val title: String) {
    Follow("Verfolgung"), Detect("Erkennung"), Gimbal("Gimbal"), Camera("Kamera"), Update("Update")
}

@Composable
private fun App() {
    val s by Hub.gimbal.state.collectAsState()
    var tab by remember { mutableStateOf(if (s.connected == null) Tab.Steer else Tab.Follow) }
    var settingsPart by remember { mutableStateOf(SettingsPart.Follow) }
    val openSettings: (SettingsPart) -> Unit = { part ->
        settingsPart = part
        tab = Tab.Settings
    }
    // Landscape and portrait: side by side when there is width, picture on top when there is height.
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Picture(s, Modifier.fillMaxHeight().weight(1.55f))
                SidePanel(
                    s, tab, { tab = it }, settingsPart, { settingsPart = it }, openSettings,
                    Modifier.fillMaxHeight().weight(1f), wide = true,
                )
            }
        } else {
            // A 4:3 picture as wide as the screen, but never more than a bit under half the height.
            val pictureHeight = (maxWidth * 0.75f).coerceAtMost(maxHeight * 0.42f)
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Picture(s, Modifier.fillMaxWidth().height(pictureHeight))
                SidePanel(
                    s, tab, { tab = it }, settingsPart, { settingsPart = it }, openSettings,
                    Modifier.fillMaxWidth().weight(1f), wide = false,
                )
            }
        }
    }
}

@Composable
private fun SidePanel(
    s: GimbalState, tab: Tab, onTab: (Tab) -> Unit, settingsPart: SettingsPart, onSettingsPart: (SettingsPart) -> Unit,
    onOpenSettings: (SettingsPart) -> Unit, modifier: Modifier, wide: Boolean,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val version: String? = remember {
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (_: Exception) {
            null
        }
    }
    val scroll = rememberScrollState()
    // Each tab starts at its top; otherwise a scrolled page leaves the next one cut off.
    LaunchedEffect(tab, settingsPart) { scroll.scrollTo(0) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        UpdateBanner()
        Header(s, compact = !wide)
        Segments(
            Tab.entries.map { it.title to it }, tab,
            fontSize = if (wide) 13.sp else 11.sp,
        ) { onTab(it) }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (tab) {
                Tab.Follow -> FollowPage { onOpenSettings(SettingsPart.Follow) }
                Tab.Steer -> SteerPage(s) { onOpenSettings(SettingsPart.Gimbal) }
                Tab.Camera -> CameraPage()
                Tab.Settings -> SettingsPage(s, settingsPart, onSettingsPart)
            }
            Text(
                "Inoffiziell, nicht mit DJI oder Sony verbunden." + (version?.let { " · v$it" } ?: ""), color = Faded, fontSize = 10.sp,
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.weight(1f).height(48.dp).background(Cloth, RoundedCornerShape(10.dp)).border(1.dp, Fold, RoundedCornerShape(10.dp))
                    .padding(start = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Bewegung", color = if (s.connected != null) Washi else Faded, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Switch(
                    checked = s.armed, onCheckedChange = { Hub.gimbal.arm(it) }, enabled = s.connected != null,
                    colors = SwitchDefaults.colors(checkedThumbColor = Ink, checkedTrackColor = Brass, uncheckedTrackColor = Ink),
                )
            }
            Button(
                onClick = { Hub.letGo(); Hub.gimbal.stop() }, modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Vermilion, contentColor = Color.White),
            ) { Text("Stopp", fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** Only there while an update is loading or ready; the details live under Einstellungen › Update. */
@Composable
private fun UpdateBanner() {
    val st by Updater.state.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    when (val s = st) {
        is UpdateState.Ready, is UpdateState.PermissionNeeded -> {
            val version = if (s is UpdateState.Ready) s.release.versionName else (s as UpdateState.PermissionNeeded).release.versionName
            Row(
                Modifier.fillMaxWidth().background(Fold, RoundedCornerShape(10.dp)).border(1.dp, Brass, RoundedCornerShape(10.dp))
                    .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Update v$version bereit", color = Washi, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Text(
                    "Installieren", color = Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.background(Brass, RoundedCornerShape(8.dp)).clickable { Updater.install(ctx) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
        is UpdateState.Downloading -> Text("Update v${s.release.versionName} wird geladen …", color = Faded, fontSize = 11.sp)
        is UpdateState.Installing -> Text("Update wird installiert …", color = Faded, fontSize = 11.sp)
        else -> {}
    }
}

@Composable
private fun Header(s: GimbalState, compact: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Ashigaru", color = Washi, fontSize = if (compact) 16.sp else 18.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    s.connected ?: s.connecting?.let { "Verbinde mit $it …" } ?: if (s.scanning) "Suche Gimbal …" else "Kein Gimbal verbunden",
                    color = Faded, fontSize = 12.sp, maxLines = 1,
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
        s.message?.let { Text(it, color = Blush, fontSize = 12.sp) }
    }
}

// ---------------- Picture ----------------

@Composable
private fun Picture(s: GimbalState, modifier: Modifier) {
    val owner = LocalLifecycleOwner.current
    val sight by Hub.sight.collectAsState()
    val following by Hub.following.collectAsState()
    val note by Hub.note.collectAsState()
    val sonyOn by Hub.sony.on.collectAsState()
    val frame by Hub.sony.frame.collectAsState()
    val source by sourceState
    changed.intValue // redraw when a switch below changes
    val front = Hub.flag("front", false)
    val showBoxes = Hub.flag("boxes", true)

    Box(modifier.clip(Corner).background(Color.Black)) {
        if (source != Source.Phone) {
            frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                ?: Text(
                    if (sonyOn) "Warte auf Bild …" else "Sony verbinden: unter „Kamera“",
                    color = Faded, modifier = Modifier.align(Alignment.Center),
                )
        } else androidx.compose.runtime.key(front) {
            AndroidView(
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
                        // Small pictures for looking: less to convert and copy, so less delay.
                        val small = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                            ).build()
                        val analysis = ImageAnalysis.Builder()
                            .setResolutionSelector(small)
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                            .build().also { it.setAnalyzer(Executors.newSingleThreadExecutor(), Hub.vision) }
                        provider.unbindAll()
                        val lens = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                        provider.bindToLifecycle(owner, lens, preview, analysis)
                    }, ContextCompat.getMainExecutor(ctx))
                    view
                },
            )
        }
        Overlay(sight, following, showBoxes) { Hub.follow(it) }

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
        Row(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val seen = sight.things.groupingBy { kind(it.label) }.eachCount().entries.sortedByDescending { it.value }
            Chip(if (sight.fps > 0) "%.0f B/s".format(sight.fps) else "– B/s")
            if (seen.isNotEmpty()) Chip(seen.take(3).joinToString(" · ") { "${it.value} ${it.key}" })
            Spacer(Modifier.weight(1f))
            if (following) {
                Text(
                    "Loslassen", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.background(Brass, CircleShape).clickable { Hub.letGo() }.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
        note?.let {
            Text(
                it, color = Ink, fontSize = 13.sp,
                modifier = Modifier.align(Alignment.Center).background(Blush, CircleShape).padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun Chip(text: String) {
    Text(
        text, color = Washi, fontSize = 12.sp, maxLines = 1,
        modifier = Modifier.background(Ink.copy(alpha = 0.7f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** Boxes over the picture. Tap to follow a thing, drag a frame to follow anything. */
@Composable
private fun Overlay(sight: Sight, following: Boolean, showBoxes: Boolean, pick: (Box) -> Unit) {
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
        if (showBoxes) for (b in sight.things) {
            if (target != null && b.iou(target) > 0.5f) continue
            val (tl, sz) = rect(b)
            drawRoundRect(Washi.copy(alpha = 0.55f), tl, sz, CornerRadius(8f), style = Stroke(2.5f))
            val label = kind(b.label)
            if (label.isNotEmpty()) drawText(
                measurer, label, tl + Offset(8f, 6f), style = TextStyle(color = Washi.copy(alpha = 0.85f), fontSize = 11.sp),
            )
        }
        if (target != null) {
            val (tl, sz) = rect(target)
            val c = if (sight.sure) Brass else Blush
            drawRoundRect(c, tl, sz, CornerRadius(10f), style = Stroke(5f))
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
            drawRect(
                Brass, Offset(min(a.x, b.x), min(a.y, b.y)), Size(kotlin.math.abs(b.x - a.x), kotlin.math.abs(b.y - a.y)),
                style = Stroke(4f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f))),
            )
        }
        if (following) {
            val st = Hub.pilot.settings
            val aim = Offset(origin.x + st.aimX * area.width, origin.y + st.aimY * area.height)
            drawLine(Brass.copy(alpha = 0.7f), aim - Offset(18f, 0f), aim + Offset(18f, 0f), 3f)
            drawLine(Brass.copy(alpha = 0.7f), aim - Offset(0f, 18f), aim + Offset(0f, 18f), 3f)
        }
    }
}

// ---------------- Pages ----------------

@Composable
private fun FollowPage(onSettings: () -> Unit) {
    val sight by Hub.sight.collectAsState()
    val following by Hub.following.collectAsState()
    val note by Hub.note.collectAsState()
    Card("VERFOLGEN") {
        Text(
            if (following) "Aktiv" else "Aus", color = if (following) Brass else Faded,
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
        )
        Text(
            when {
                following && sight.target != null ->
                    "Ziel: " + (sight.target?.label?.let(::kind)?.takeIf { it.isNotEmpty() } ?: "Ziel")
                following -> "Suche Ziel …"
                else -> "Tippe im Bild auf eine Person oder ein Ding oder zieh einen Rahmen darum."
            },
            color = Faded, fontSize = 13.sp, lineHeight = 18.sp,
        )
        note?.let { Text(it, color = Blush, fontSize = 12.sp) }
        if (following) Primary("Loslassen", modifier = Modifier.fillMaxWidth()) { Hub.letGo() }
    }
    Card("SO GEHT'S") {
        Hint("1. Bild wählen: Handy, Sony per WLAN, Hotspot oder Wi-Fi Direct.")
        Hint("2. Im Bild auf das Ziel tippen oder einen Rahmen darum ziehen.")
        Hint("3. Unten „Bewegung“ freigeben. „Stopp“ beendet Verfolgung und Bewegung sofort.")
    }
    Card("FEINEINSTELLUNG") {
        Hint("Tempo, Achsen, Bildausschnitt und Geduld stehen unter „Einstellungen“ › Verfolgung.")
        Secondary("Verfolgung einstellen", modifier = Modifier.fillMaxWidth(), onClick = onSettings)
    }
}

@Composable
private fun SteerPage(s: GimbalState, onGimbalSettings: () -> Unit) {
    if (s.connected == null) GimbalSearch(s)
    else {
        Card("HAND") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Stick(s.armed)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        s.attitude?.let { "Pan %+.0f°\nTilt %+.0f°\nRoll %+.0f°".format(it.pan, it.tilt, it.roll) } ?: "Keine Lage",
                        color = Faded, fontSize = 12.sp,
                    )
                    Secondary("Zentrieren", enabled = s.armed, modifier = Modifier.fillMaxWidth()) { Hub.gimbal.center() }
                    Secondary("Trennen", modifier = Modifier.fillMaxWidth()) { Hub.letGo(); Hub.gimbal.disconnect() }
                }
            }
        }
        Card("GIMBAL") {
            Toggle("Schlafmodus", "Motoren aus, Bewegung gesperrt", s.asleep == true) { Hub.gimbal.sleep(it) }
            Hint("Folgetempo, Totzone und Folgeverhalten stehen unter „Einstellungen“ › Gimbal.")
            Secondary("Gimbal-Einstellungen", modifier = Modifier.fillMaxWidth(), onClick = onGimbalSettings)
        }
    }
}

@Composable
private fun GimbalSearch(s: GimbalState) {
    Card("GIMBAL VERBINDEN") {
        s.connecting?.let { Text("Verbinde mit $it …", color = Faded, fontSize = 13.sp) }
        for (f in s.found) {
            Row(
                Modifier.fillMaxWidth().background(Fold, RoundedCornerShape(10.dp)).clickable { Hub.gimbal.connect(f) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(f.name, color = Washi, modifier = Modifier.weight(1f))
                Text("${f.rssi} dBm", color = Faded, fontSize = 12.sp)
            }
        }
        if (s.found.isEmpty() && !s.scanning) Hint("Gimbal einschalten und die Ronin-App schließen: Er nimmt nur eine Verbindung an.")
        if (s.scanning) Text("Suche …", color = Faded, fontSize = 13.sp)
        else Primary("Gimbal suchen", modifier = Modifier.fillMaxWidth()) { Hub.gimbal.scan() }
    }
}

@Composable
private fun SettingsPage(s: GimbalState, part: SettingsPart, onPart: (SettingsPart) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Segments(SettingsPart.entries.map { it.title to it }, part, fontSize = 11.sp) { onPart(it) }
        when (part) {
            SettingsPart.Follow -> FollowSettings()
            SettingsPart.Detect -> DetectSettings()
            SettingsPart.Gimbal -> GimbalSettings(s)
            SettingsPart.Camera -> CameraSettings()
            SettingsPart.Update -> UpdateSettings()
        }
    }
}

@Composable
private fun UpdateSettings() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val st by Updater.state.collectAsState()
    val version: String? = remember {
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (_: Exception) {
            null
        }
    }
    Card("APP-UPDATE") {
        Text("Installiert: v$version", color = Washi, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Hint(
            "Ashigaru prüft beim Start das öffentliche GitHub-Release dieses Repos, lädt einen neueren Build " +
                "im Hintergrund und meldet sich mit „Installieren“. Android fragt vor der Installation einmal nach.",
        )
        when (val s = st) {
            UpdateState.Idle -> {}
            UpdateState.Checking -> Text("Suche nach Update …", color = Faded, fontSize = 13.sp)
            UpdateState.UpToDate -> Text("Alles aktuell.", color = Faded, fontSize = 13.sp)
            is UpdateState.Downloading -> {
                val pct = if (s.total > 0) " ${s.received * 100 / s.total} %" else ""
                Text("Lade v${s.release.versionName} …$pct", color = Brass, fontSize = 13.sp)
            }
            is UpdateState.Ready -> {
                Text("v${s.release.versionName} ist geladen und wartet.", color = Brass, fontSize = 13.sp)
                Primary("Installieren", modifier = Modifier.fillMaxWidth()) { Updater.install(ctx) }
            }
            is UpdateState.PermissionNeeded -> {
                Text(
                    "v${s.release.versionName} ist geladen. Erlaube Ashigaru „Unbekannte Apps installieren“ – " +
                        "danach geht es automatisch weiter (sonst nochmal auf Installieren tippen).",
                    color = Brass, fontSize = 13.sp,
                )
                Primary("Installieren", modifier = Modifier.fillMaxWidth()) { Updater.install(ctx) }
            }
            is UpdateState.Installing -> Text("Android fragt nach der Bestätigung …", color = Brass, fontSize = 13.sp)
            is UpdateState.Failed -> Text(s.message, color = Blush, fontSize = 13.sp)
        }
        Secondary(
            "Nach Update suchen", modifier = Modifier.fillMaxWidth(),
            enabled = st !is UpdateState.Checking && st !is UpdateState.Downloading && st !is UpdateState.Installing,
        ) { Updater.check() }
        if (st is UpdateState.Failed) {
            Hint("Falls Android „Unbekannte Apps installieren“ verlangt: in den App-Einstellungen erlauben und danach erneut „Installieren“ tippen.")
        }
    }
    Card("SIGNATUR") {
        Hint(
            "Alle Builds sind mit demselben Schlüssel signiert. Deshalb wird ein Update direkt über die installierte " +
                "App gelegt und die Einstellungen bleiben erhalten.",
        )
    }
}

@Composable
private fun FollowSettings() {
    Card("TEMPO") {
        Level("Höchsttempo", "max", 0.6f, 0.1f..1f) { "${(it * 100).toInt()} %" }
        Level("Biss", "gain", 2.2f, 0.8f..4f) { "%.1f×".format(it) }
        Level("Vorhalt", "lead", 0.25f, 0f..0.6f) { "%.2f s".format(it) }
        Level("Anfahren", "slew", 6f, 1f..15f) { "%.0f".format(it) }
        Hint(
            "Biss: wie stark er auf Abstand zur Mitte reagiert. Vorhalt: wie weit er vorausschaut, damit er " +
                "schnellen Bewegungen nicht hinterherhinkt. Anfahren: wie ruckartig er losfährt und bremst. " +
                "Pendelt er, nimm Biss oder Vorhalt zurück.",
        )
    }
    Card("ACHSEN") {
        Flag("Schwenken", "Links und rechts folgen", "pan", true)
        Flag("Neigen", "Hoch und runter folgen", "tilt", true)
    }
    Card("BILD") {
        Level("Zielhöhe", "aimY", 0.45f, 0.2f..0.8f) { "${(it * 100).toInt()} %" }
        Level("Ruhezone", "deadzone", 0.03f, 0f..0.15f) { "${(it * 100).toInt()} %" }
        Hint("Zielhöhe: wo im Bild das Ziel stehen soll, von oben gemessen. Ruhezone: so weit darf es wandern, bevor er nachführt.")
    }
    Card("VERFOLGER") {
        Level("Geduld", "patience", 2f, 0.5f..6f) { "%.1f s".format(it) }
        Hint(
            "So lange sucht er ein verlorenes Ziel, bevor er aufgibt. Der eigene Verfolger lernt das Aussehen des " +
                "Ziels laufend nach; die Erkennung korrigiert ihn und findet es wieder.",
        )
    }
}

@Composable
private fun DetectSettings() {
    val sight by Hub.sight.collectAsState()
    var model by remember { mutableStateOf(Hub.model()) }
    var threshold by remember { mutableFloatStateOf(Hub.float("threshold", 0.35f)) }
    Card("ERKENNUNG") {
        Segments(Model.entries.map { it.title to it }, model) { model = it; Hub.setModel(it) }
        Hint(
            "Schnell: EfficientDet-Lite0, kaum Verzögerung. Genau: EfficientDet-Lite2, findet kleinere und " +
                "entferntere Dinge, braucht etwa doppelt so lange. Läuft gerade auf " +
                (if (sight.gpu) "der Grafikeinheit." else "dem Prozessor."),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Sicherheit", color = Washi, fontSize = 13.sp, modifier = Modifier.width(92.dp))
            Slider(
                value = threshold, onValueChange = { threshold = it }, onValueChangeFinished = { Hub.setThreshold(threshold) },
                valueRange = 0.2f..0.8f, modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(thumbColor = Brass, activeTrackColor = Brass, inactiveTrackColor = Fold),
            )
            Text("${(threshold * 100).toInt()} %", color = Faded, fontSize = 12.sp, textAlign = TextAlign.End, modifier = Modifier.width(44.dp))
        }
        Flag("Rahmen zeigen", "Alles Erkannte einrahmen", "boxes", true)
    }
}

@Composable
private fun GimbalSettings(s: GimbalState) {
    Card("GIMBAL") {
        if (s.connected == null) Hint("Kein Gimbal verbunden. Verbinde ihn unter „Steuern“, dann lassen sich diese Einstellungen ändern.")
        Setting("Folgetempo", Duml.Param.FollowSpeed, listOf("Langsam", "Mittel", "Schnell"), Duml.LEVELS.toList(), s)
        Setting("Totzone", Duml.Param.Deadband, listOf("Klein", "Mittel", "Groß"), Duml.LEVELS.toList(), s)
        Setting("Folgeverhalten", Duml.Param.Responsive, listOf("Sanft", "Direkt"), listOf(0, 1), s)
    }
}

@Composable
private fun CameraSettings() {
    Card("GESCHWINDIGKEIT") {
        NumberSetting(
            "Zoomtempo", "Stufe 1–8 pro Befehl, solange „Weit“/„Tele“ gehalten wird (Kamera kann weniger erlauben).",
            "zoom_speed", 1f, 1..8, "Stufe",
        )
        NumberSetting(
            "Fokusschritt", "größter Schritt am Anschlag des Fokus-Sticks (1–7 pro Befehl).",
            "focus_step", 1f, 1..7, "±",
        )
        NumberSetting(
            "Fokus-Tempo", "höchste Rate am Anschlag des Fokus-Sticks (1–30 Befehle/s).",
            "focus_rate", 7f, 1..30, "/s",
        )
        Hint(
            "Der Fokus-Stick (Kamera › Schnellzugriff) fährt mittig langsam mit Einzelschritten und wird nach außen " +
                "immer schneller – bis Fokusschritt × Fokus-Tempo (maximal 7 × 30 = 210 Schritte/s). Geht nur bei " +
                "Fokus Manuell oder DMF.",
        )
    }
    Card("KAMERA-EINSTELLUNGEN") {
        Hint("Alles, was die verbundene Sony-Kamera meldet – Blende, Zeit, ISO, Fokus, Weißabgleich und mehr – steht unter „Kamera“ › Sony.")
    }
}

/** A number field kept in the settings: typed freely, stored when in range or when editing ends. */
@Composable
private fun NumberSetting(title: String, detail: String, key: String, default: Float, range: IntRange, suffix: String) {
    var text by remember { mutableStateOf(Hub.float(key, default).roundToInt().coerceIn(range.first, range.last).toString()) }
    fun commit() {
        val n = (text.toIntOrNull() ?: Hub.float(key, default).roundToInt()).coerceIn(range.first, range.last)
        text = n.toString()
        Hub.put(key, n.toFloat())
    }
    val keyboard = LocalSoftwareKeyboardController.current
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Washi, fontSize = 13.sp)
            Text(detail, color = Faded, fontSize = 11.sp, lineHeight = 14.sp)
        }
        OutlinedTextField(
            value = text,
            onValueChange = { raw ->
                val digits = raw.filter { it.isDigit() }.take(3)
                text = digits
                // Store valid input at once; out-of-range text waits for commit() to be clamped.
                digits.toIntOrNull()?.takeIf { it in range }?.let { Hub.put(key, it.toFloat()) }
            },
            singleLine = true,
            modifier = Modifier.width(96.dp).onFocusChanged { if (!it.isFocused) commit() },
            suffix = { Text(suffix, color = Faded, fontSize = 11.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                commit()
                keyboard?.hide()
            }),
            shape = RoundedCornerShape(10.dp),
            textStyle = TextStyle(color = Washi, fontSize = 14.sp, textAlign = TextAlign.Center),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Brass, unfocusedBorderColor = Seam, cursorColor = Brass, focusedLabelColor = Brass,
                focusedContainerColor = Ink, unfocusedContainerColor = Ink,
            ),
        )
    }
}

// ---------------- Building blocks, one look everywhere ----------------

@Composable
internal fun Card(title: String? = null, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Cloth, Corner).border(1.dp, Fold, Corner).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        title?.let { Text(it, color = Faded, fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp) }
        content()
    }
}

@Composable
internal fun Hint(text: String) = Text(text, color = Faded, fontSize = 12.sp, lineHeight = 16.sp)

@Composable
internal fun Pill(text: String, color: Color) {
    Text(
        text, color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.border(1.dp, color.copy(alpha = 0.6f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** A row of choices of which exactly one is on. */
@Composable
internal fun <T> Segments(
    options: List<Pair<String, T>>, now: T?, enabled: Boolean = true, fontSize: TextUnit = 13.sp, pick: (T) -> Unit,
) {
    Row(Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(10.dp)).border(1.dp, Fold, RoundedCornerShape(10.dp)).padding(3.dp)) {
        for ((name, v) in options) {
            val on = v == now
            Text(
                name, color = if (on) Ink else if (enabled) Washi else Faded, fontSize = fontSize, maxLines = 1, softWrap = false,
                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f).background(if (on) Brass else Color.Transparent, RoundedCornerShape(8.dp))
                    .clickable(enabled = enabled && !on) { pick(v) }.padding(vertical = 8.dp, horizontal = 2.dp),
            )
        }
    }
}

@Composable
internal fun Toggle(title: String, detail: String?, on: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Washi, fontSize = 14.sp)
            detail?.let { Text(it, color = Faded, fontSize = 11.sp) }
        }
        Switch(
            checked = on, onCheckedChange = set, enabled = enabled,
            colors = SwitchDefaults.colors(checkedThumbColor = Ink, checkedTrackColor = Brass, uncheckedTrackColor = Ink),
        )
    }
}

/** A switch kept in the settings. */
@Composable
internal fun Flag(title: String, detail: String?, key: String, default: Boolean) {
    var on by remember { mutableStateOf(Hub.flag(key, default)) }
    Toggle(title, detail, on) { on = it; Hub.put(key, it); changed.intValue++ }
}

/** A slider kept in the settings. */
@Composable
internal fun Level(title: String, key: String, default: Float, range: ClosedFloatingPointRange<Float>, shown: (Float) -> String) {
    var v by remember { mutableFloatStateOf(Hub.float(key, default)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Washi, fontSize = 13.sp, modifier = Modifier.width(92.dp))
        Slider(
            value = v, onValueChange = { v = it; Hub.put(key, it) }, valueRange = range, modifier = Modifier.weight(1f),
            colors = SliderDefaults.colors(thumbColor = Brass, activeTrackColor = Brass, inactiveTrackColor = Fold),
        )
        Text(shown(v), color = Faded, fontSize = 12.sp, textAlign = TextAlign.End, modifier = Modifier.width(56.dp))
    }
}

@Composable
internal fun Primary(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled, modifier = modifier.height(42.dp), shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Brass, contentColor = Ink, disabledContainerColor = Fold),
    ) { Text(text, fontWeight = FontWeight.SemiBold) }
}

@Composable
internal fun Secondary(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, enabled = enabled, modifier = modifier.height(42.dp), shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Seam), colors = ButtonDefaults.outlinedButtonColors(contentColor = Washi),
    ) { Text(text) }
}

@Composable
private fun Setting(title: String, param: Duml.Param, names: List<String>, values: List<Int>, s: GimbalState) {
    val now = s.params[param]
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row {
            Text(title, color = Washi, fontSize = 14.sp, modifier = Modifier.weight(1f))
            if (now == null) Text("unbekannt", color = Faded, fontSize = 11.sp)
        }
        Segments(names.zip(values), now, enabled = s.connected != null) { Hub.gimbal.set(param, it) }
    }
}

/** Drag inside the circle: pan sideways, tilt up and down. Let go and it stops. */
@Composable
private fun Stick(armed: Boolean) {
    var knob by remember { mutableStateOf(Offset.Zero) }
    var held by remember { mutableStateOf(false) }
    // Keep asking while held, so the gimbal's 300 ms dead man never runs out.
    LaunchedEffect(held, armed) {
        while (held && armed) {
            // At most half speed by hand.
            Hub.gimbal.stick(knob.x * 0.5f, -knob.y * 0.5f)
            delay(50)
        }
        Hub.gimbal.stop()
    }
    Box(
        Modifier.size(130.dp).background(Ink, CircleShape).border(1.dp, if (armed) Seam else Fold, CircleShape).pointerInput(armed) {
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
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.width / 2
            drawLine(Fold, Offset(r, r * 0.25f), Offset(r, r * 1.75f), 2f)
            drawLine(Fold, Offset(r * 0.25f, r), Offset(r * 1.75f, r), 2f)
            drawCircle(if (held) Brass else if (armed) Washi else Seam, r * 0.26f, Offset(r + knob.x * r * 0.7f, r + knob.y * r * 0.7f))
        }
    }
}

/** German names for the kinds the detector knows best; the rest keep the detector's word. */
internal fun kind(label: String) = when (label) {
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

/** Where a picture of this aspect (width / height) sits inside the view with FIT_CENTER. */
private fun shownRect(view: Size, aspect: Float): Pair<Offset, Size> {
    val w = min(view.width, view.height * aspect)
    val h = w / aspect
    return Offset((view.width - w) / 2, (view.height - h) / 2) to Size(w, h)
}

/** Android has no public page for the hotspot; try the usual one, else the network settings. */
internal fun openHotspotSettings(context: android.content.Context) {
    val tether = android.content.Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings")
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(tether)
    } catch (_: Exception) {
        context.startActivity(
            android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
