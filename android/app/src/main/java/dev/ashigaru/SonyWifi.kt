package dev.ashigaru

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Sony's PC remote over Wi-Fi (PTP/IP), only what the live picture needs. The same as src/wifi.rs of the
 * desktop app; protocol knowledge from alpha-wifi-liveview (MIT) and libgphoto2.
 * Sends nothing but these operations: device info, open and close session, Sony's connect steps, live picture.
 */
class SonyWifi private constructor(private val command: Socket, private val event: Socket) : AutoCloseable {
    private val input = DataInputStream(command.getInputStream())
    private val output = command.getOutputStream()
    private var transaction = 0

    companion object {
        const val PORT = 15740
        private const val NAME = "Ashigaru"
        private const val LIVE_VIEW = 0xFFFFC002.toInt()
        private const val OK = 0x2001
        private const val LARGEST = 32 shl 20

        /** `id` is what the camera remembers after pairing, so it has to stay the same. */
        fun open(
            host: String, id: ByteArray, port: Int = PORT, pairingMs: Int = 90_000,
            /** Ties a socket to one network, such as the camera's own Wi-Fi Direct network that has no internet. */
            bind: (Socket) -> Unit = {},
        ): SonyWifi {
            require(id.size == 16)
            val command = dial(host, port, bind)
            try {
                val name = (NAME + "\u0000").toByteArray(Charsets.UTF_16LE)
                send(command.getOutputStream(), 1, id + name + le32(0x0001_0000))
                command.soTimeout = pairingMs
                val (kind, body) = try {
                    receive(DataInputStream(command.getInputStream()))
                } catch (e: SocketTimeoutException) {
                    throw IOException("Die Kamera hat nicht zugestimmt. Wähle an der Kamera „Kopplung“ und bestätige mit OK")
                }
                if (kind != 2 || body.size < 4) throw IOException("Die Kamera lehnt ab. Wähle an der Kamera „Kopplung“ und versuche es erneut.")
                command.soTimeout = 8000

                val event = dial(host, port, bind)
                send(event.getOutputStream(), 3, body.copyOfRange(0, 4))
                event.soTimeout = 8000
                if (receive(DataInputStream(event.getInputStream())).first != 4) throw IOException("Die Kamera lehnt den zweiten Kanal ab.")
                event.soTimeout = 0
                // The camera checks now and then whether we are still here.
                Thread {
                    try {
                        val i = DataInputStream(event.getInputStream())
                        val o = event.getOutputStream()
                        while (true) if (receive(i).first == 13) send(o, 14, ByteArray(0))
                    } catch (_: IOException) {
                    }
                }.apply { isDaemon = true }.start()

                val s = SonyWifi(command, event)
                s.expect(0x1001)
                s.expect(0x1002, 1)
                s.expect(0x9201, 1, 0, 0)
                s.expect(0x9201, 2, 0, 0)
                val end = System.currentTimeMillis() + 8000
                while (true) {
                    val (code, data) = s.run(0x9202, intArrayOf(0x12C))
                    if (code == OK && data.isNotEmpty()) break
                    if (System.currentTimeMillis() > end) throw IOException("Die Kamera gibt die Fernbedienung nicht frei.")
                    Thread.sleep(200)
                }
                s.expect(0x9201, 3, 0, 0)
                return s
            } catch (e: Exception) {
                command.close()
                throw e
            }
        }

        private fun dial(host: String, port: Int, bind: (Socket) -> Unit): Socket {
            val s = Socket()
            try {
                bind(s)
                s.connect(InetSocketAddress(host, port), 4000)
            } catch (e: IOException) {
                s.close()
                throw IOException("Keine Kamera unter $host erreichbar")
            }
            s.tcpNoDelay = true
            return s
        }

        private fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

        internal fun send(o: OutputStream, kind: Int, body: ByteArray) {
            o.write(le32(body.size + 8) + le32(kind) + body)
            o.flush()
        }

        internal fun receive(i: DataInputStream): Pair<Int, ByteArray> {
            val head = ByteArray(8)
            i.readFully(head)
            val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            val length = b.int
            val kind = b.int
            if (length < 8 || length > LARGEST) throw IOException("Unverständliche Antwort der Kamera.")
            val body = ByteArray(length - 8)
            i.readFully(body)
            return kind to body
        }

        /**
         * Addresses that may be the camera on the phone's own hotspot or another local network: every /24
         * the phone has an IPv4 address in, hotspot interfaces first. Only looked through when the user asks.
         */
        fun neighbours(): List<String> {
            val nets = java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (Regex("^(ap|swlan|softap|wlan[1-9])").containsMatchIn(it.name)) 0 else 1 }
                .flatMap { i -> i.inetAddresses.toList().filterIsInstance<java.net.Inet4Address>().filter { it.isSiteLocalAddress } }
            val out = LinkedHashSet<String>()
            for (a in nets) {
                val b = a.address
                val own = b[3].toInt() and 0xFF
                for (n in 1..254) if (n != own) out += "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}.$n"
            }
            return out.toList()
        }

        /** The first of these addresses that takes a connection on the camera port. Only connects, sends nothing. */
        fun firstOpen(hosts: List<String>, port: Int = PORT, timeoutMs: Int = 400): String? {
            if (hosts.isEmpty()) return null
            val pool = java.util.concurrent.Executors.newFixedThreadPool(48)
            try {
                val tries = hosts.map { h ->
                    pool.submit<String?> {
                        try {
                            Socket().use { it.connect(InetSocketAddress(h, port), timeoutMs) }
                            h
                        } catch (_: IOException) {
                            null
                        }
                    }
                }
                // Keep the order: a remembered address listed first wins.
                return tries.firstNotNullOfOrNull { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }

        /** A live picture starts with the position and the size of the JPEG inside. */
        fun cut(data: ByteArray): ByteArray? {
            if (data.size < 8) return null
            val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            val at = b.getInt(0).toLong() and 0xFFFFFFFFL
            val size = b.getInt(4).toLong() and 0xFFFFFFFFL
            if (at + size > data.size) return null
            val jpeg = data.copyOfRange(at.toInt(), (at + size).toInt())
            return if (jpeg.size >= 2 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) jpeg else null
        }
    }

    /** The next picture as JPEG, or null if the camera has none ready yet. */
    @Synchronized
    fun picture(): ByteArray? {
        val (code, data) = run(0x1009, intArrayOf(LIVE_VIEW))
        return when (code) {
            OK -> cut(data)
            0x200F, 0xA009 -> null // too fast, or live view still starting
            else -> throw IOException("Livebild abgelehnt (Code %04x).".format(code))
        }
    }

    /** Settings that changed since the last call. The first call returns all of them. */
    @Synchronized
    fun settings(): List<Prop> {
        val (code, data) = run(0x9209)
        if (code != OK) return emptyList()
        return try {
            SonyProps.parse(data)
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    /** Changes a setting. Only to a value the camera offers right now. */
    @Synchronized
    fun set(prop: Prop, value: Long) {
        if (!prop.accepts(value)) throw IOException("Wert wird nicht angeboten")
        val data = SonyProps.encode(prop.typ, value) ?: throw IOException("Unbekannter Datentyp")
        check(0x9205, intArrayOf(prop.code, 1), data)
    }

    /** One step up or down, for settings the camera only lets step. */
    @Synchronized
    fun step(prop: Prop, up: Boolean) {
        if (!prop.settable() || prop.getset != 0) throw IOException("Lässt sich nicht schrittweise ändern")
        check(0x9207, intArrayOf(prop.code, 1), byteArrayOf(if (up) 1 else 0xFF.toByte()))
    }

    /** Zooms in (positive), out (negative) or stops (0). The size is the speed level, at most 8. Keeps going until told to stop. */
    @Synchronized
    fun zoom(level: Int) {
        if (abs(level) > 8) throw IOException("Zoomstufe zu groß")
        check(0x9207, intArrayOf(SonyProps.ZOOM_OPERATION, 1), byteArrayOf(level.toByte()))
    }

    /** Moves the focus by a step: negative nearer, positive further. Needs manual focus on the camera. */
    @Synchronized
    fun focus(step: Int) {
        if (step == 0 || abs(step) > 7) throw IOException("Fokusschritt außerhalb von −7 bis 7")
        check(0x9207, intArrayOf(SonyProps.NEAR_FAR, 1), byteArrayOf((step and 0xFF).toByte(), ((step shr 8) and 0xFF).toByte()))
    }

    /** Takes one photo: half-press (AF/AE), full-press, then release both. */
    @Synchronized
    fun shutter() {
        control(SonyProps.SHUTTER_HALF, le16(2))
        try {
            Thread.sleep(120)
            control(SonyProps.SHUTTER_RELEASE, le16(2))
            Thread.sleep(120)
        } finally {
            try {
                control(SonyProps.SHUTTER_RELEASE, le16(1))
            } catch (_: Exception) {
            }
            try {
                control(SonyProps.SHUTTER_HALF, le16(1))
            } catch (_: Exception) {
            }
        }
    }

    /** Presses the camera's movie button once: starts recording while idle, stops it while recording. */
    @Synchronized
    fun record() {
        control(SonyProps.MOVIE_REC, le16(2))
        try {
            Thread.sleep(100)
        } finally {
            try {
                control(SonyProps.MOVIE_REC, le16(1))
            } catch (_: Exception) {
            }
        }
    }

    private fun control(code: Int, data: ByteArray) {
        check(0x9207, intArrayOf(code, 1), data)
    }

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun check(op: Int, params: IntArray, data: ByteArray) {
        val (code, _) = run(op, params, data)
        if (code != OK) throw IOException("Die Kamera lehnt ab (Code %04x).".format(code))
    }

    private fun expect(op: Int, vararg params: Int) {
        val (code, _) = run(op, params)
        if (code != OK) throw IOException("Die Kamera lehnt Schritt %04x ab (Code %04x).".format(op, code))
    }

    @Synchronized
    private fun run(op: Int, params: IntArray = IntArray(0), out: ByteArray? = null): Pair<Int, ByteArray> {
        transaction++
        val id = transaction
        val req = ByteBuffer.allocate(10 + 4 * params.size).order(ByteOrder.LITTLE_ENDIAN)
        // Data phase: 1 none or to us, 2 to the camera.
        req.putInt(if (out != null) 2 else 1).putShort(op.toShort()).putInt(id)
        params.forEach { req.putInt(it) }
        send(output, 6, req.array())
        if (out != null) {
            val head = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(id).putLong(out.size.toLong()).array()
            send(output, 9, head)
            send(output, 12, le32(id) + out)
        }
        val data = java.io.ByteArrayOutputStream()
        while (true) {
            val (kind, body) = receive(input)
            when {
                (kind == 10 || kind == 12) && body.size >= 4 -> {
                    data.write(body, 4, body.size - 4)
                    if (data.size() > LARGEST) throw IOException("Unerwartet große Antwort der Kamera.")
                }
                kind == 7 && body.size >= 2 -> {
                    val code = (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8)
                    return code to data.toByteArray()
                }
            }
        }
    }

    @Synchronized
    override fun close() {
        try {
            val req = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putShort(0x1003).putInt(transaction + 1)
            send(output, 6, req.array())
        } catch (_: IOException) {
        }
        event.close()
        command.close()
    }
}
