package dev.ashigaru

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private enum class CameraPart(val title: String) { Source("Quelle"), Sony("Sony") }

internal enum class Source(val title: String) { Phone("Handy"), Home("WLAN"), Hotspot("Hotspot"), Direct("Direct") }

/** Shared between the picture and the camera page; the last choice is kept. */
internal val sourceState by lazy {
    mutableStateOf(Source.entries.firstOrNull { it.name == Hub.prefs.getString("source", null) } ?: Source.Phone)
}

/** Counts switch changes, so what depends on them is drawn again. */
internal val changed = mutableIntStateOf(0)

/** Picture source and, once a Sony camera is connected, its controls and every setting it reports. */
@Composable
internal fun CameraPage() {
    var part by remember { mutableStateOf(if (Hub.sony.on.value) CameraPart.Sony else CameraPart.Source) }
    val props by Hub.sony.props.collectAsState()
    val on by Hub.sony.on.collectAsState()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Segments(CameraPart.entries.map { it.title to it }, part, fontSize = 12.sp) { part = it }
        when (part) {
            CameraPart.Source -> SourcePage()
            CameraPart.Sony -> SonyPage(props, on)
        }
    }
}

// ---------------- Where the picture comes from ----------------

@Composable
private fun SourcePage() {
    var source by sourceState
    val context = LocalContext.current
    val on by Hub.sony.on.collectAsState()
    val status by Hub.sony.status.collectAsState()
    var host by remember { mutableStateOf(Hub.prefs.getString("sony_host", "") ?: "") }
    var ssid by remember { mutableStateOf(Hub.prefs.getString("sony_ssid", "") ?: "") }
    var pass by remember { mutableStateOf(Hub.prefs.getString("sony_pass", "") ?: "") }
    var scanning by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }

    Card("BILDQUELLE") {
        Segments(Source.entries.map { it.title to it }, source, fontSize = 12.sp) {
            if (it != source) {
                Hub.sony.stop()
                scanning = false
                scanned = false
                progress = null
            }
            source = it
            Hub.prefs.edit().putString("source", it.name).apply()
        }
        // Right under the source choices, so a refusal or error is never hidden below the help text.
        status?.let { Text(it, color = Blush, fontSize = 12.sp) }
        when (source) {
            Source.Phone -> {
                Flag("Frontkamera", "Statt der Rückkamera", "front", false)
                Hint("Das Handy sitzt selbst auf dem Gimbal und liefert das Bild.")
            }
            Source.Home -> {
                Field("IP der Kamera", host, !on, KeyboardType.Uri) { host = it }
                Connect(on, host.isNotBlank()) {
                    Hub.prefs.edit().putString("sony_host", host.trim()).apply()
                    Hub.sony.startHome(host)
                }
                Hint(
                    "Kamera und Handy im selben WLAN. An der Kamera: Menü › Netzwerk › PC-Fernbedienung ein, " +
                        "Verbindungsart „WLAN-Zugangspunkt“. Die IP steht in den WLAN-Infos der Kamera.",
                )
            }
            Source.Hotspot -> {
                Secondary("Hotspot-Einstellungen öffnen", modifier = Modifier.fillMaxWidth()) { openHotspotSettings(context) }
                Connect(on, true) { Hub.sony.startHotspot() }
                Hint(
                    "Sony über den Hotspot dieses Handys, ohne Router:\n" +
                        "1. Hotspot am Handy einschalten (Knopf oben), Name und Passwort merken.\n" +
                        "2. Kamera: Menü › Netzwerk › PC-Fernbedienung › ein, Verbindungsart „WLAN-Zugangspunkt“.\n" +
                        "3. Kamera: Menü › Netzwerk › WLAN › Zugangspkt.-Einstlg.: den Hotspot wählen, Passwort eingeben. Nur beim ersten Mal.\n" +
                        "4. Verbinden: Die App sucht die Kamera im Hotspot selbst.\n" +
                        "5. Beim ersten Mal an der Kamera „Kopplung“ bestätigen.",
                )
            }
            Source.Direct -> {
                Field("WLAN-Name (SSID) der Kamera", ssid, !on, KeyboardType.Text) { ssid = it }
                Field("Passwort", pass, !on, KeyboardType.Password, secret = true) { pass = it }
                if (scanning) {
                    // The phone camera reads the camera's Wi-Fi Direct info screen (SSID and password).
                    Box(
                        Modifier.fillMaxWidth().height(210.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black)
                            .border(1.dp, Seam, RoundedCornerShape(10.dp)),
                    ) {
                        DirectScanner(
                            modifier = Modifier.fillMaxSize(),
                            onFound = { info ->
                                info.ssid?.let { ssid = it }
                                info.password?.let { pass = it }
                                if (info.complete) {
                                    scanning = false
                                    scanned = true
                                    progress = null
                                } else if (info.ssid != null) {
                                    progress = "SSID erkannt. Wechsle an der Kamera auf „Per Passwort verbinden“ und zeig die Passwort-Seite."
                                } else if (info.password != null) {
                                    progress = "Passwort erkannt. Zeig noch die Seite mit der SSID."
                                }
                            },
                        )
                        Text(
                            "Kamera-Bildschirm mit SSID und Passwort ins Bild nehmen", color = Washi, fontSize = 12.sp, textAlign = TextAlign.Center,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp)
                                .background(Ink.copy(alpha = 0.75f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                    progress?.let { Text(it, color = Brass, fontSize = 12.sp) }
                    Secondary("Scannen abbrechen", modifier = Modifier.fillMaxWidth()) { scanning = false; progress = null }
                } else {
                    Secondary("SSID und Passwort scannen", enabled = !on, modifier = Modifier.fillMaxWidth()) {
                        scanned = false
                        progress = null
                        scanning = true
                    }
                }
                if (scanned) Text("Erkannt: SSID und Passwort prüfen und dann verbinden.", color = Brass, fontSize = 12.sp)
                Connect(on, ssid.isNotBlank()) {
                    Hub.prefs.edit().putString("sony_ssid", ssid.trim()).putString("sony_pass", pass).apply()
                    Hub.sony.startDirect(ssid, pass)
                }
                Hint(
                    "Ohne Router, Handy und Kamera direkt:\n" +
                        "1. Kamera: Menü › Netzwerk › PC-Fernbedienung › ein.\n" +
                        "2. Dort „Verbindungsart“ auf „Wi-Fi Direct“ stellen.\n" +
                        "3. „Wi-Fi Direct-Infos“ an der Kamera öffnen und unten auf der Kamera „Per Passwort verbinden“ " +
                        "wählen: Der Bildschirm zeigt dann „SSID DIRECT-…“ und „Passwort …“. Diese Seite mit „Scannen“ " +
                        "abfotografieren – SSID und Passwort werden gelesen und eingetragen (die QR-Code-Seite der ZV-E10 " +
                        "enthält selbst keine Zugangsdaten). Von Hand geht es ebenso.\n" +
                        "4. Verbinden. Android fragt einmal nach „WLAN-Geräte in der Nähe“ bzw. dem Kamera-WLAN: zulassen.\n" +
                        "5. Beim ersten Mal an der Kamera „Kopplung“ bestätigen.\n" +
                        "Das normale Internet des Handys läuft währenddessen über mobile Daten weiter.",
                )
            }
        }
    }
}

@Composable
private fun Connect(on: Boolean, ready: Boolean, go: () -> Unit) {
    if (on) Secondary("Trennen", modifier = Modifier.fillMaxWidth()) { Hub.sony.stop() }
    else Primary("Verbinden", enabled = ready, modifier = Modifier.fillMaxWidth(), onClick = go)
}

@Composable
private fun Field(label: String, value: String, enabled: Boolean, type: KeyboardType, secret: Boolean = false, set: (String) -> Unit) {
    var shown by remember { mutableStateOf(false) }
    val reveal: (@Composable () -> Unit)? = if (secret) {
        {
            TextButton(onClick = { shown = !shown }, enabled = enabled) {
                Text(if (shown) "Verbergen" else "Zeigen", color = Brass, fontSize = 12.sp)
            }
        }
    } else null
    OutlinedTextField(
        value = value, onValueChange = set, singleLine = true, enabled = enabled, label = { Text(label) },
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp),
        keyboardOptions = KeyboardOptions(keyboardType = type),
        visualTransformation = if (secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = reveal,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Brass, unfocusedBorderColor = Seam, cursorColor = Brass, focusedLabelColor = Brass,
            focusedContainerColor = Ink, unfocusedContainerColor = Ink, disabledContainerColor = Ink,
        ),
    )
}

/**
 * Photo and video trigger that stays on top of every tab while a Sony camera is connected, so a shot
 * never needs switching to the camera page first.
 */
@Composable
internal fun ShutterBar() {
    val on by Hub.sony.on.collectAsState()
    if (!on) return
    val props by Hub.sony.props.collectAsState()
    val reply by Hub.sony.reply.collectAsState()
    val ready = props.isNotEmpty()
    val state = props[SonyProps.MOVIE_STATE]?.value
    val recording = state == 1L
    // The camera needs 1.4–2.3 s to report a start (up to ~4.5 s to report a stop); remember what was asked
    // so a second tap during that time cannot send the opposite command.
    var pending by remember { mutableStateOf<Boolean?>(null) }
    var warn by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(recording) {
        val p = pending
        if (p != null && p == recording) {
            pending = null
            warn = null
        }
    }
    LaunchedEffect(pending) {
        val p = pending ?: return@LaunchedEffect
        delay(7000)
        if (pending == p) {
            pending = null
            warn = if (p) "Aufnahme hat nicht gestartet – Karte, Speicherplatz und Modus prüfen."
            else "Aufnahme läuft weiter – die Kamera hat das Stoppen nicht bestätigt."
        }
    }
    val hot = recording || pending == true
    val label = when {
        pending == true -> "● startet …"
        pending == false -> "■ stoppt …"
        recording -> "■ Stopp"
        else -> "● Aufnahme"
    }
    // The camera tells photo from movie by how it counts the card: photos left or minutes left.
    val mode = captureMode(props)
    val showPhoto = mode == CaptureMode.Photo || (mode == CaptureMode.Unknown && !recording)
    val showMovie = mode == CaptureMode.Movie || recording || pending != null || mode == CaptureMode.Unknown
    Column(
        Modifier.fillMaxWidth().background(Cloth, Corner).border(1.dp, Fold, Corner).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (showPhoto) Primary("Foto", enabled = ready, modifier = Modifier.weight(1f)) { Hub.sony.photo() }
            if (showMovie) Button(
                onClick = {
                    val start = !recording
                    pending = start
                    warn = null
                    Hub.sony.record(start)
                },
                enabled = ready && pending == null,
                modifier = Modifier.weight(1f).height(42.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (hot) Vermilion else Fold,
                    contentColor = if (hot) Color.White else Washi,
                    disabledContainerColor = if (hot) Vermilion.copy(alpha = 0.6f) else Fold,
                    disabledContentColor = if (hot) Color.White.copy(alpha = 0.8f) else Faded,
                ),
            ) { Text(label, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1) }
        }
        reply?.let { Text(it, color = Blush, fontSize = 11.sp) }
        warn?.let { Text(it, color = Blush, fontSize = 11.sp) }
    }
}

// ---------------- Sony: zoom, focus, quick settings and every setting it reports ----------------

@Composable
private fun SonyPage(props: Map<Int, Prop>, on: Boolean) {
    val status by Hub.sony.status.collectAsState()
    val reply by Hub.sony.reply.collectAsState()
    if (props.isEmpty()) {
        Card("SONY-KAMERA") {
            Hint(
                if (on) "Verbinde … die Einstellungen erscheinen, sobald die Kamera antwortet."
                else "Keine Sony-Kamera verbunden. Wähle unter „Quelle“ WLAN, Hotspot oder Wi-Fi Direct und verbinde.",
            )
            status?.let { Text(it, color = Blush, fontSize = 12.sp) }
        }
        return
    }

    val zoomOk = props[SonyProps.ZOOM_ENABLED]?.value?.let { it == 1L } ?: true
    val focusMode = props[SonyProps.FOCUS_MODE]?.value
    val manual = focusMode == 1L || focusMode == 0x8006L
    val fastest = props[SonyProps.ZOOM_SPEED]?.range?.high?.coerceIn(1, 8)?.toInt() ?: 1
    val speed = Hub.float("zoom_speed", 1f).roundToInt().coerceIn(1, 8).coerceAtMost(fastest)
    val focusStep = Hub.float("focus_step", 1f).roundToInt().coerceIn(1, 7)
    val focusRate = Hub.float("focus_rate", 7f).roundToInt().coerceIn(1, 30)

    Card("SCHNELLZUGRIFF") {
        Text("ZOOM", color = Faded, fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HoldButton(
                "− Weit", enabled = zoomOk, modifier = Modifier.weight(1f),
                whileHeld = { Hub.sony.zoom(-speed) }, onRelease = { Hub.sony.zoom(0) },
            )
            HoldButton(
                "Tele +", enabled = zoomOk, modifier = Modifier.weight(1f),
                whileHeld = { Hub.sony.zoom(speed) }, onRelease = { Hub.sony.zoom(0) },
            )
        }
        val scale = props[SonyProps.ZOOM_SCALE]
        val zoomText = buildString {
            append("Zoomtempo Stufe $speed")
            if (scale != null) append(" · Vergrößerung " + SonyProps.show(scale.code, scale.value))
        }
        Hint(if (zoomOk) "Halten zoomt, loslassen stoppt. $zoomText." else "Die Kamera meldet: Zoom über PC ist nicht möglich.")
        Text("FOKUS", color = Faded, fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp)
        FocusStick(enabled = manual, maxStep = focusStep, maxRate = focusRate, modifier = Modifier.fillMaxWidth())
        val pos = props[SonyProps.FOCUS_POSITION]?.let { SonyProps.show(it.code, it.value) }
        Hint(
            if (manual) "Stick nach links (nah) oder rechts (fern) ziehen: mittig langsam, außen bis ±$focusStep bei $focusRate×/s." +
                (pos?.let { " · Position $it" } ?: "")
            else "Geht nur bei Fokus Manuell oder DMF – unten unter „Fokus“ umstellen.",
        )
        val quick = SonyProps.KNOWN.filter { it.quick }
        if (quick.any { props.containsKey(it.code) }) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Fold))
            for (k in quick) props[k.code]?.let { PropRow(it, quick = true) }
        }
        reply?.let { Text(it, color = Blush, fontSize = 12.sp) }
    }

    var query by remember { mutableStateOf("") }
    val q = query.trim().lowercase()
    val shown = props.values.filter { p ->
        if (q.isEmpty()) return@filter true
        val k = SonyProps.known(p.code)
        val name = k?.name ?: "0x%04X".format(p.code)
        val group = k?.group ?: "Weitere (nur Anzeige)"
        name.lowercase().contains(q) || group.lowercase().contains(q) ||
            SonyProps.show(p.code, p.value).lowercase().contains(q)
    }.sortedBy { SonyProps.order(it.code) }

    OutlinedTextField(
        value = query, onValueChange = { query = it }, singleLine = true, label = { Text("Einstellung suchen") },
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Brass, unfocusedBorderColor = Seam, cursorColor = Brass, focusedLabelColor = Brass,
            focusedContainerColor = Ink, unfocusedContainerColor = Ink,
        ),
    )
    if (shown.isEmpty()) Hint("Nichts gefunden.")
    val byGroup = shown.groupBy { SonyProps.known(it.code)?.group ?: "Weitere (nur Anzeige)" }
    for (g in SonyProps.GROUPS) {
        val rows = byGroup[g] ?: continue
        GroupCard(g, rows, forceOpen = q.isNotEmpty())
    }
    reply?.let { Text(it, color = Blush, fontSize = 12.sp) }
}

@Composable
private fun GroupCard(title: String, rows: List<Prop>, forceOpen: Boolean) {
    var open by remember(title) { mutableStateOf(title == "Fokus" || title == "Belichtung") }
    val expanded = open || forceOpen
    Column(
        Modifier.fillMaxWidth().background(Cloth, Corner).border(1.dp, Fold, Corner).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = !forceOpen) { open = !open },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (expanded) "▾" else "▸", color = Brass, fontSize = 13.sp, modifier = Modifier.width(18.dp))
            Text(
                title.uppercase(), color = Faded, fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.sp,
                modifier = Modifier.weight(1f),
            )
            Text("${rows.size}", color = Faded, fontSize = 11.sp)
        }
        if (expanded) for (p in rows) PropRow(p)
    }
}

/** One setting: read-only, steppable, slider, or a list to pick from – only when the camera offers it right now. */
@Composable
private fun PropRow(p: Prop, quick: Boolean = false) {
    val k = SonyProps.known(p.code)
    val name = k?.name ?: "0x%04X".format(p.code)
    val now = SonyProps.show(p.code, p.value)
    if (k == null || !p.settable()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Faded, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(now, color = Faded, fontSize = 12.sp, textAlign = TextAlign.End)
        }
        return
    }
    val r = p.range
    when {
        p.getset == 0 -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Washi, fontSize = 13.sp, modifier = Modifier.weight(1f))
            StepButton("◀") { Hub.sony.step(p.code, false) }
            Text(now, color = Washi, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.width(88.dp), maxLines = 1)
            StepButton("▶") { Hub.sony.step(p.code, true) }
        }
        r != null -> {
            val steps = if (r.step > 0) (r.high - r.low) / r.step else 0L
            if (k.kind.ordered && steps in 1L..120L) RangeSliderRow(p, name, r)
            else NudgeRow(p, name, k.kind)
        }
        p.choices.isNotEmpty() -> {
            if (k.kind.ordered && p.choices.size > 2 && !quick) ChoiceSliderRow(p, name)
            else ChoiceButton(p, name)
        }
        else -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Faded, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(now, color = Faded, fontSize = 12.sp)
        }
    }
}

/**
 * − value + for ranges without a slider. Holding a button repeats and gets faster. The steps are
 * counted locally until the camera reports back, so several presses in a row really add up.
 */
@Composable
private fun NudgeRow(p: Prop, name: String, kind: Kind) {
    var pending by remember(p.code) { mutableStateOf<Long?>(null) }
    // As soon as the camera reports a value, that value is the truth again.
    LaunchedEffect(p.value) { pending = null }
    val shown = pending ?: p.value
    fun step(dir: Int) {
        val target = nudge(p, kind, dir, shown) ?: return
        pending = target
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, color = Washi, fontSize = 13.sp, modifier = Modifier.weight(1f))
        StepButton("−") { step(-1) }
        Text(SonyProps.show(p.code, shown), color = Washi, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.width(88.dp), maxLines = 1)
        StepButton("+") { step(1) }
    }
}

private fun nudge(p: Prop, kind: Kind, dir: Int, base: Long): Long? {
    val r = p.range ?: return null
    val step = r.step.coerceAtLeast(1)
    val add = if (kind is Kind.Kelvin) max(100L, step) else step
    val target = (base + dir * add).coerceIn(r.low, r.high)
    if (target == base || !p.accepts(target)) return null
    Hub.sony.set(p.code, target)
    return target
}

@Composable
private fun RangeSliderRow(p: Prop, name: String, r: Prop.Range) {
    val step = r.step.coerceAtLeast(1)
    val stepCount = ((r.high - r.low) / step).coerceAtMost(Int.MAX_VALUE.toLong())
    var drag by remember(p.code) { mutableStateOf<Float?>(null) }
    fun snap(raw: Float): Long {
        val idx = ((raw - r.low) / step).roundToLong().coerceIn(0, stepCount)
        return (r.low + idx * step).coerceIn(r.low, r.high)
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Washi, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(SonyProps.show(p.code, drag?.let { snap(it) } ?: p.value), color = Faded, fontSize = 12.sp)
        }
        Slider(
            value = (drag ?: p.value.toFloat()).coerceIn(r.low.toFloat(), r.high.toFloat()),
            onValueChange = { drag = it },
            onValueChangeFinished = {
                drag?.let { raw ->
                    val v = snap(raw)
                    if (v != p.value && p.accepts(v)) Hub.sony.set(p.code, v)
                }
                drag = null
            },
            valueRange = r.low.toFloat()..r.high.toFloat(),
            modifier = Modifier.fillMaxWidth(),
            colors = SliderDefaults.colors(thumbColor = Brass, activeTrackColor = Brass, inactiveTrackColor = Fold),
        )
    }
}

@Composable
private fun ChoiceSliderRow(p: Prop, name: String) {
    val last = p.choices.size - 1
    val current = p.choices.indexOf(p.value).coerceAtLeast(0)
    var drag by remember(p.code) { mutableStateOf<Float?>(null) }
    val shown = (drag ?: current.toFloat()).roundToInt().coerceIn(0, last)
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, color = Washi, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(SonyProps.show(p.code, p.choices[shown]), color = Faded, fontSize = 12.sp)
        }
        Slider(
            value = (drag ?: current.toFloat()).coerceIn(0f, last.toFloat()),
            onValueChange = { drag = it },
            onValueChangeFinished = {
                drag?.let { raw ->
                    val v = p.choices[raw.roundToInt().coerceIn(0, last)]
                    if (v != p.value && p.accepts(v)) Hub.sony.set(p.code, v)
                }
                drag = null
            },
            valueRange = 0f..last.toFloat(),
            steps = (last - 1).coerceAtLeast(0),
            modifier = Modifier.fillMaxWidth(),
            colors = SliderDefaults.colors(thumbColor = Brass, activeTrackColor = Brass, inactiveTrackColor = Fold),
        )
    }
}

@Composable
private fun ChoiceButton(p: Prop, name: String) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Ink, RoundedCornerShape(10.dp))
            .border(1.dp, Fold, RoundedCornerShape(10.dp))
            .clickable(enabled = p.choices.isNotEmpty()) { open = true }.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(name, color = Washi, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(SonyProps.show(p.code, p.value) + (if (p.choices.isNotEmpty()) "  ▾" else ""), color = Brass, fontSize = 13.sp, maxLines = 1)
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = Cloth,
            title = { Text(name, color = Washi, fontSize = 17.sp) },
            text = {
                Column(
                    Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (c in p.choices) {
                        val on = c == p.value
                        Row(
                            Modifier.fillMaxWidth().background(if (on) Fold else Color.Transparent, RoundedCornerShape(8.dp))
                                .clickable {
                                    open = false
                                    if (!on) Hub.sony.set(p.code, c)
                                }.padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                SonyProps.show(p.code, c), color = if (on) Brass else Washi, fontSize = 14.sp,
                                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Schließen", color = Brass) } },
        )
    }
}

/** One tap steps once; holding steps again after 0.35 s, then faster and faster. */
@Composable
private fun StepButton(text: String, onClick: () -> Unit) {
    val click by rememberUpdatedState(onClick)
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(held) {
        if (held) {
            click()
            var wait = 350L
            var count = 0
            while (true) {
                delay(wait)
                click()
                count++
                // After a moment of holding, speed up in two stages.
                if (count == 4) wait = 140L
                if (count == 12) wait = 55L
            }
        }
    }
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)).background(if (held) Fold else Ink)
            .border(1.dp, if (held) Brass else Seam, RoundedCornerShape(8.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    held = true
                    waitForUpOrCancellation()
                    held = false
                }
            },
        contentAlignment = Alignment.Center,
    ) { Text(text, color = if (held) Brass else Washi, fontSize = 14.sp) }
}

/** Pause between two focus commands: slow near the middle of the stick, up to [maxRate] per second at the ends. */
private fun focusWait(mag: Float, maxRate: Int): Long {
    val fast = (1000f / maxRate.coerceIn(1, 30)).coerceAtLeast(20f)
    val slow = maxOf(fast, 280f)
    return (slow + (fast - slow) * mag.coerceIn(0f, 1f)).toLong().coerceAtLeast(20L)
}

/**
 * Horizontal focus stick: left = near, right = far. A small drag near the middle sends single steps
 * slowly, dragging towards an end sends bigger steps faster. Letting go or returning to the middle stops it.
 */
@Composable
private fun FocusStick(enabled: Boolean, maxStep: Int, maxRate: Int, modifier: Modifier = Modifier) {
    var knob by remember { mutableStateOf(0f) }
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(held, enabled, maxStep, maxRate) {
        if (!held || !enabled) return@LaunchedEffect
        while (true) {
            val k = knob
            val mag = abs(k)
            if (mag > 0.08f) {
                val step = (mag * maxStep).roundToInt().coerceIn(1, maxStep)
                Hub.sony.focus(if (k > 0) step else -step)
                delay(focusWait(mag, maxRate))
            } else {
                delay(30)
            }
        }
    }
    val mag = abs(knob)
    val active = held && enabled && mag > 0.08f
    val shownStep = (mag * maxStep).roundToInt().coerceIn(1, maxStep)
    val rate = 1000f / focusWait(mag.coerceAtLeast(0.08f), maxRate)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Nah", color = if (enabled) Washi else Faded, fontSize = 11.sp)
            Text(
                if (active) "${if (knob > 0) "Fern" else "Nah"} · ±$shownStep · ${"%.0f".format(rate)}/s" else "ziehen: nah ↔ fern",
                color = if (active) Brass else Faded, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.weight(1f),
            )
            Text("Fern", color = if (enabled) Washi else Faded, fontSize = 11.sp)
        }
        Box(
            Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(12.dp)).background(Ink)
                .border(1.dp, if (enabled) Seam else Fold, RoundedCornerShape(12.dp))
                .pointerInput(enabled, maxStep, maxRate) {
                    if (!enabled) return@pointerInput
                    fun at(x: Float): Float {
                        val pad = 24.dp.toPx()
                        val half = ((size.width - 2 * pad) / 2f).coerceAtLeast(1f)
                        return ((x - size.width / 2f) / half).coerceIn(-1f, 1f)
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        held = true
                        knob = at(down.position.x)
                        drag(down.id) { change ->
                            knob = at(change.position.x)
                            change.consume()
                        }
                        held = false
                        knob = 0f
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val y = size.height / 2f
                val pad = 24.dp.toPx()
                val x0 = pad
                val x1 = size.width - pad
                val cx = size.width / 2f
                drawLine(Fold, Offset(x0, y), Offset(x1, y), 4f, StrokeCap.Round)
                drawLine(Seam, Offset(cx, y - 8.dp.toPx()), Offset(cx, y + 8.dp.toPx()), 2f)
                val kx = cx + knob * ((size.width - 2 * pad) / 2f)
                drawCircle(if (!enabled) Seam else if (held) Brass else Washi, 11.dp.toPx(), Offset(kx, y))
            }
        }
    }
}

/** Press and hold: calls [whileHeld] at once and then every [tickMs]; [onRelease] runs on release or when it disappears. */
@Composable
private fun HoldButton(
    text: String, enabled: Boolean = true, modifier: Modifier = Modifier, tickMs: Long = 180,
    whileHeld: () -> Unit, onRelease: () -> Unit = {},
) {
    val tick by rememberUpdatedState(whileHeld)
    val release by rememberUpdatedState(onRelease)
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(held, enabled) {
        if (held && enabled) {
            try {
                while (true) {
                    tick()
                    delay(tickMs)
                }
            } finally {
                release()
            }
        }
    }
    Box(
        modifier.height(42.dp).clip(RoundedCornerShape(10.dp))
            .background(if (held && enabled) Brass else Ink, RoundedCornerShape(10.dp))
            .border(1.dp, if (enabled) Seam else Fold, RoundedCornerShape(10.dp))
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    held = true
                    waitForUpOrCancellation()
                    held = false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, color = if (!enabled) Faded else if (held) Ink else Washi,
            fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
        )
    }
}
