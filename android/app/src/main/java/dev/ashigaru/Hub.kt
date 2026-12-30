package dev.ashigaru

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Everything that has to outlive the screen: the gimbal link, the picture pipeline and the Sony link.
 * The activity only shows it. A foreground service keeps the app alive while something is connected,
 * so minimizing no longer drops the connections.
 */
object Hub {
    lateinit var app: Context
        private set
    lateinit var gimbal: Gimbal
        private set
    lateinit var vision: Vision
        private set
    lateinit var prefs: SharedPreferences
        private set
    val pilot = Pilot()
    val sony = SonyFeed()

    val sight = MutableStateFlow(Sight())
    val following = MutableStateFlow(false)
    val note = MutableStateFlow<String?>(null)

    /** Set by the activity: moving the gimbal only while someone is looking at the app. */
    @Volatile var visible = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        prefs = app.getSharedPreferences("ashigaru", Context.MODE_PRIVATE)
        gimbal = Gimbal(app)
        vision = Vision(app) { now -> sight.value = now; steer(now) }
        loadSettings()
        // Run the service exactly while something is connected (or while a connection is being retried).
        scope.launch {
            combine(gimbal.state, sony.on) { g, s -> g.connected != null || g.connecting != null || s }
                .distinctUntilChanged()
                .collect { busy ->
                    val i = Intent(app, LinkService::class.java)
                    if (busy) app.startForegroundService(i) else app.stopService(i)
                }
        }
    }

    private fun steer(now: Sight) {
        if (!following.value) return
        val t = now.target
        when {
            t != null && now.sure -> {
                val st = pilot.steer(t, now.at)
                if (visible) gimbal.stick(st[0], st[1])
            }
            now.note != null -> {
                // Lost for good: stand still, say so.
                gimbal.stop()
                pilot.reset()
                following.value = false
                note.value = now.note
            }
            // Unsure: wait instead of steering at a guess.
            else -> gimbal.stop()
        }
    }

    fun follow(pick: Box) {
        if (pick.w < 0.01f) vision.pickAt(pick.cx, pick.cy) else vision.pick(pick)
        pilot.reset()
        note.value = null
        following.value = true
    }

    fun letGo() {
        following.value = false
        vision.end()
        pilot.reset()
        gimbal.stop()
    }

    /** Everything off: used by the notification's button. */
    fun shutDown() {
        letGo()
        sony.stop()
        gimbal.disconnect()
    }

    // ---- Settings, kept between starts ----

    fun float(key: String, default: Float) = prefs.getFloat(key, default)
    fun flag(key: String, default: Boolean) = prefs.getBoolean(key, default)

    fun put(key: String, v: Float) {
        prefs.edit().putFloat(key, v).apply()
        loadSettings()
    }

    fun put(key: String, v: Boolean) {
        prefs.edit().putBoolean(key, v).apply()
        loadSettings()
    }

    fun model() = Model.entries.firstOrNull { it.name == prefs.getString("model", null) } ?: Model.Fast

    fun setModel(m: Model) {
        prefs.edit().putString("model", m.name).apply()
        vision.configure(m, float("threshold", 0.35f))
    }

    fun setThreshold(v: Float) {
        prefs.edit().putFloat("threshold", v).apply()
        vision.configure(model(), v)
    }

    private var configured = false

    private fun loadSettings() {
        val d = FollowSettings()
        pilot.settings = FollowSettings(
            gain = float("gain", d.gain), max = float("max", d.max), deadzone = float("deadzone", d.deadzone),
            lead = float("lead", d.lead), slew = float("slew", d.slew), aimX = d.aimX, aimY = float("aimY", d.aimY),
            pan = flag("pan", true), tilt = flag("tilt", true),
        )
        vision.patienceMs = (float("patience", 2f) * 1000).toLong()
        if (!configured) {
            configured = true
            if (model() != Model.Fast || float("threshold", 0.35f) != 0.35f) vision.configure(model(), float("threshold", 0.35f))
        }
    }

    /** The phone's own id for the camera's pairing list; made once, then kept. */
    fun phoneId(): ByteArray {
        prefs.getString("sony_id", null)?.let { return android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }
        val id = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        prefs.edit().putString("sony_id", android.util.Base64.encodeToString(id, android.util.Base64.NO_WRAP)).apply()
        return id
    }
}

/**
 * The Sony's live view. A supervisor keeps the chosen connection alive: when it fails or drops it
 * reconnects by itself (1 s, 2 s, 4 s, then every 8 s) until the user presses Trennen. One thread
 * fetches pictures, another one looks at them: fetching never waits for the looking, and the looking
 * always takes the newest picture, so the delay stays as short as it can be.
 */
class SonyFeed {
    val on = MutableStateFlow(false)
    val status = MutableStateFlow<String?>(null)
    val frame = MutableStateFlow<Bitmap?>(null)

    /** Every camera setting reported so far, by its PTP code. Empty until the camera answers. */
    val props = MutableStateFlow<Map<Int, Prop>>(emptyMap())

    /** The last refusal or error from a setting change or control. */
    val reply = MutableStateFlow<String?>(null)

    private sealed interface Mode {
        data class Home(val host: String) : Mode
        data class Direct(val ssid: String, val password: String) : Mode
        data object Hotspot : Mode
    }

    /** A live camera connection and, for Wi-Fi Direct, the network request that belongs to it. */
    private class Joined(val cam: SonyWifi, val direct: NetworkCallbackRef? = null)

    private class NetworkCallbackRef(
        val callback: ConnectivityManager.NetworkCallback,
        /** Filled with the opened camera once the supervisor has it, so onLost can break the fetch loop. */
        val cam: Array<SonyWifi?>,
    )

    /** Each connection attempt has its own number, so a closing one never touches the next. */
    @Volatile private var generation = 0
    @Volatile private var cam: SonyWifi? = null
    @Volatile private var zoomingAt = 0L
    @Volatile private var directCallback: ConnectivityManager.NetworkCallback? = null
    private var supervisor: Job? = null
    private val orders = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val latest = ArrayBlockingQueue<Bitmap>(1)

    /** Over the home network: the camera's address. */
    fun startHome(host: String) = launch(Mode.Home(host.trim()))

    /**
     * Over Wi-Fi Direct: the phone joins the camera's own network (Android asks once for permission),
     * then talks to the camera on it. The camera is the network's router, so its address comes from there.
     */
    fun startDirect(ssid: String, password: String) = launch(Mode.Direct(ssid.trim(), password))

    /**
     * Over the phone's own hotspot: the camera joins it like a router's Wi-Fi. Its address is not known,
     * so look for the camera port among the hotspot's addresses, the last one found first.
     */
    fun startHotspot() = launch(Mode.Hotspot)

    private fun launch(mode: Mode) {
        stop()
        val mine = ++generation
        on.value = true
        supervisor = orders.launch { supervise(mode, mine) }
        // Looking thread for this generation, reading the newest picture only.
        Thread({
            while (mine == generation) {
                val b = latest.poll(200, TimeUnit.MILLISECONDS) ?: continue
                Hub.vision.submit(b)
            }
        }, "sony-look").apply { isDaemon = true }.start()
    }

    private fun connectingText(mode: Mode): String = when (mode) {
        is Mode.Home -> "Verbinde mit ${mode.host} … Beim ersten Mal an der Kamera „Kopplung“ wählen und mit OK bestätigen."
        is Mode.Direct -> "Verbinde mit dem WLAN „${mode.ssid}“ … Android fragt einmal nach."
        Mode.Hotspot -> "Suche die Kamera im Hotspot …"
    }

    /** Connect, fetch, and on any failure or drop wait a little and try again until stopped. */
    private suspend fun supervise(mode: Mode, mine: Int) {
        var wait = 1000L
        var joined: Joined? = null
        try {
            while (mine == generation) {
                joined = null
                try {
                    status.value = connectingText(mode)
                    joined = connect(mode, mine)
                    if (mine != generation) break
                    cam = joined.cam
                    wait = 1000L
                    status.value = null
                    reply.value = null
                    fetch(joined.cam, mine)
                    if (mine != generation) break
                    throw java.io.IOException("Verbindung zur Kamera verloren")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (mine != generation) break
                    val msg = e.message ?: "Verbindung fehlgeschlagen"
                    release(joined)
                    joined = null
                    props.value = emptyMap()
                    frame.value = null
                    reply.value = null
                    status.value = "$msg Neuer Versuch in ${(wait / 1000).coerceAtLeast(1)} s …"
                }
                delay(wait)
                wait = (wait * 2).coerceAtMost(8000L)
            }
        } finally {
            release(joined)
            if (mine == generation) {
                cam = null
                on.value = false
                frame.value = null
                props.value = emptyMap()
                reply.value = null
            }
        }
    }

    private fun release(j: Joined?) {
        if (j == null) return
        if (cam === j.cam) cam = null
        try {
            j.cam.close()
        } catch (_: Exception) {
        }
        val ref = j.direct ?: return
        j.direct.cam[0] = null
        if (directCallback === ref.callback) directCallback = null
        try {
            Hub.app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(ref.callback)
        } catch (_: Exception) {
        }
    }

    private suspend fun connect(mode: Mode, mine: Int): Joined = when (mode) {
        is Mode.Home -> Joined(open(mode.host, null))
        Mode.Hotspot -> {
            val last = Hub.prefs.getString("sony_hot_ip", null)
            val hosts = listOfNotNull(last) + SonyWifi.neighbours().filter { it != last }
            val host = SonyWifi.firstOpen(hosts) ?: throw java.io.IOException(
                "Keine Kamera im Hotspot gefunden. Ist der Hotspot an, die Kamera damit verbunden und die PC-Fernbedienung an?",
            )
            Hub.prefs.edit().putString("sony_hot_ip", host).apply()
            Joined(open(host, null))
        }
        is Mode.Direct -> {
            val (host, network, ref) = awaitDirectNetwork(mode, mine)
            val c = open(host, network)
            ref.cam[0] = c
            Joined(c, ref)
        }
    }

    private fun open(host: String, network: Network?): SonyWifi {
        status.value = "Verbinde mit $host … Beim ersten Mal an der Kamera „Kopplung“ wählen und mit OK bestätigen."
        return SonyWifi.open(host, Hub.phoneId(), bind = { s: Socket -> network?.bindSocket(s) })
    }

    /** Asks Android to join the camera's Wi-Fi Direct network and waits until it is connected. */
    private suspend fun awaitDirectNetwork(mode: Mode.Direct, mine: Int): Triple<String, Network, NetworkCallbackRef> {
        val cm = Hub.app.getSystemService(ConnectivityManager::class.java)
        val spec = WifiNetworkSpecifier.Builder().setSsid(mode.ssid).apply {
            if (mode.password.isNotEmpty()) setWpa2Passphrase(mode.password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        return suspendCancellableCoroutine { cont ->
            val camHolder = arrayOfNulls<SonyWifi>(1)
            val callback = object : ConnectivityManager.NetworkCallback() {
                private var done = false

                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                    if (done) return
                    done = true
                    val host = lp.dhcpServerAddress?.hostAddress
                        ?: lp.routes.firstNotNullOfOrNull { r -> r.gateway?.takeIf { it is Inet4Address && !it.isAnyLocalAddress }?.hostAddress }
                        ?: "192.168.122.1"
                    if (cont.isActive) cont.resume(Triple(host, network, NetworkCallbackRef(this, camHolder)))
                }

                override fun onUnavailable() {
                    if (done) return
                    done = true
                    if (cont.isActive) cont.resumeWithException(
                        java.io.IOException(
                            "Kamera-WLAN „${mode.ssid}“ nicht gefunden oder abgelehnt. Passwort mit „Zeigen“ prüfen, " +
                                "WLAN-Geräte in der Nähe erlauben und an der Kamera PC-Fernbedienung › Wi-Fi Direct einschalten.",
                        ),
                    )
                }

                override fun onLost(network: Network) {
                    if (!done) {
                        done = true
                        if (cont.isActive) cont.resumeWithException(java.io.IOException("Kamera-WLAN getrennt."))
                        return
                    }
                    // Close the camera socket: the fetch loop fails and the supervisor joins the network again.
                    val active = camHolder[0] ?: return
                    try {
                        active.close()
                    } catch (_: Exception) {
                    }
                }
            }
            directCallback = callback
            if (mine != generation) {
                directCallback = null
                if (cont.isActive) cont.resumeWithException(java.io.IOException("Abgebrochen."))
                return@suspendCancellableCoroutine
            }
            try {
                cm.requestNetwork(request, callback, 60_000)
            } catch (e: SecurityException) {
                if (directCallback === callback) directCallback = null
                if (cont.isActive) cont.resumeWithException(
                    java.io.IOException("Keine Berechtigung für WLAN-Geräte in der Nähe. Bitte Ashigaru in den App-Einstellungen erlauben."),
                )
            } catch (e: Exception) {
                if (directCallback === callback) directCallback = null
                if (cont.isActive) cont.resumeWithException(java.io.IOException(e.message ?: "WLAN-Anfrage fehlgeschlagen."))
            }
        }
    }

    private fun fetch(c: SonyWifi, mine: Int) {
        var polled = 0L
        while (mine == generation) {
            // Settings only change now and then; ask a few times a second so changes show up quickly.
            val now = System.currentTimeMillis()
            if (now - polled >= 400) {
                polled = now
                val changed = c.settings()
                if (changed.isNotEmpty()) props.value = props.value + changed.associateBy { it.code }
            }
            val jpeg = c.picture()
            if (jpeg == null) {
                Thread.sleep(15)
                continue
            }
            val opts = BitmapFactory.Options().apply { inMutable = false }
            val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: continue
            frame.value = b
            latest.clear()
            latest.offer(b)
        }
    }

    // ---- Camera settings and controls, always sent one after the other ----

    /** Changes a setting, but only to a value the camera itself offers right now. */
    fun set(code: Int, value: Long) {
        val p = props.value[code]
        if (p == null || !p.accepts(value)) {
            reply.value = "Wert wird nicht angeboten"
            return
        }
        order { it.set(p, value) }
    }

    fun step(code: Int, up: Boolean) {
        val p = props.value[code]
        if (p == null || !p.settable() || p.getset != 0) {
            reply.value = "Lässt sich nicht schrittweise ändern"
            return
        }
        order { it.step(p, up) }
    }

    /** Zooms while held: level is the speed 1..8 with a sign, 0 stops. Stops by itself 0.35 s after the last call. */
    fun zoom(level: Int) {
        if (kotlin.math.abs(level) > 8) return
        zoomingAt = System.currentTimeMillis()
        order { it.zoom(level) }
        if (level != 0) {
            orders.launch {
                delay(350)
                if (System.currentTimeMillis() - zoomingAt >= 350) order { it.zoom(0) }
            }
        }
    }

    /** One focus step while held: negative nearer, positive further, at most 7. Needs manual focus on the camera. */
    fun focus(step: Int) {
        if (step == 0 || kotlin.math.abs(step) > 7) return
        order { it.focus(step) }
    }

    private fun order(block: (SonyWifi) -> Unit) {
        val c = cam
        if (c == null) {
            reply.value = "Keine Kamera verbunden"
            return
        }
        orders.launch {
            try {
                block(c)
                reply.value = null
            } catch (e: Exception) {
                reply.value = e.message ?: "Die Kamera hat abgelehnt."
            }
        }
    }

    /** User stop: cancels any reconnect attempts and closes the camera connection. */
    fun stop() {
        generation++
        supervisor?.cancel()
        supervisor = null
        val c = cam
        cam = null
        try {
            c?.close()
        } catch (_: Exception) {
        }
        val cb = directCallback
        directCallback = null
        if (cb != null) {
            try {
                Hub.app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        on.value = false
        frame.value = null
        props.value = emptyMap()
        reply.value = null
        status.value = null
    }
}

/** Keeps the app alive while the gimbal or the camera is connected; its notification can end everything. */
class LinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "end") {
            Hub.shutDown()
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("link", "Verbindung", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val end = PendingIntent.getService(this, 1, Intent(this, LinkService::class.java).setAction("end"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "link")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Ashigaru ist verbunden")
            .setContentText("Gimbal und Kamera bleiben verbunden, auch im Hintergrund.")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Alles trennen", end).build())
            .setOngoing(true)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        return START_NOT_STICKY
    }
}
