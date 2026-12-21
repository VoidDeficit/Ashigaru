package dev.ashigaru

/**
 * DUML frames for DJI RS gimbals, the same as src/protocol.rs of the desktop app. Pure functions, no I/O.
 * Everything that can be sent is a [Command]; raw bytes cannot be sent from outside this file.
 */
object Duml {
    const val NEUTRAL = 1024
    private const val SPAN = 660f
    private const val GIMBAL = 0x04

    /** Slow / low, medium, fast / high, as the Ronin app sends them. */
    val LEVELS = intArrayOf(0x54, 0xA8, 0xFC)

    private fun crc(data: ByteArray, len: Int, init: Int, poly: Int): Int {
        var c = init
        for (i in 0 until len) {
            c = c xor (data[i].toInt() and 0xFF)
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor poly else c ushr 1 }
        }
        return c
    }

    fun crc8(d: ByteArray, len: Int) = crc(d, len, 0x77, 0x8C) and 0xFF
    fun crc16(d: ByteArray, len: Int) = crc(d, len, 0x3692, 0x8408) and 0xFFFF

    internal fun build(src: Int, dst: Int, seq: Int, kind: Int, cset: Int, cid: Int, payload: ByteArray): ByteArray {
        val n = 13 + payload.size
        require(n < 256) { "frames over 255 bytes are not verified" }
        val f = ByteArray(n)
        f[0] = 0x55
        f[1] = n.toByte()
        f[2] = 0x04
        f[3] = crc8(f, 3).toByte()
        f[4] = src.toByte()
        f[5] = dst.toByte()
        f[6] = (seq and 0xFF).toByte()
        f[7] = ((seq shr 8) and 0xFF).toByte()
        f[8] = kind.toByte()
        f[9] = cset.toByte()
        f[10] = cid.toByte()
        payload.copyInto(f, 11)
        val c = crc16(f, n - 2)
        f[n - 2] = (c and 0xFF).toByte()
        f[n - 1] = (c shr 8).toByte()
        return f
    }

    fun stickValue(v: Float): Int {
        val x = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
        return (NEUTRAL + x * SPAN).toInt()
    }

    enum class Param(val key: Int) {
        FollowSpeed(0x41), Deadband(0x42), Responsive(0x96);

        /** Only values seen in our own capture. */
        fun allows(v: Int) = when (this) {
            FollowSpeed, Deadband -> v in LEVELS
            Responsive -> v == 0 || v == 1
        }

        companion object {
            fun of(key: Int) = entries.firstOrNull { it.key == key }
        }
    }

    sealed class Command {
        /** Each axis -1..1. */
        data class Stick(val pan: Float, val tilt: Float, val roll: Float) : Command()
        data object Center : Command()
        data class Sleep(val on: Boolean) : Command()
        data class SetParam(val param: Param, val value: Int) : Command() {
            init {
                require(param.allows(value)) { "value $value for $param was never seen" }
            }
        }

        fun encode(seq: Int): ByteArray {
            fun app(cid: Int, p: ByteArray) = build(0x02, GIMBAL, seq, 0x40, 0x04, cid, p)
            return when (this) {
                is Stick -> {
                    val p = ByteArray(9)
                    listOf(tilt, roll, pan).forEachIndexed { i, v ->
                        val s = stickValue(v)
                        p[2 * i] = (s and 0xFF).toByte()
                        p[2 * i + 1] = (s shr 8).toByte()
                    }
                    p[8] = 2
                    build(0x00, GIMBAL, seq, 0x00, 0x04, 0x01, p)
                }
                Center -> app(0x4C, byteArrayOf(0xFE.toByte(), 0x01))
                is Sleep -> app(0x0F, byteArrayOf(0x23, 1, if (on) 0x11 else 0x10))
                is SetParam -> app(0x0F, byteArrayOf(param.key.toByte(), 1, value.toByte()))
            }
        }
    }

    data class Frame(val src: Int, val kind: Int, val cset: Int, val cid: Int, val payload: ByteArray)

    fun parse(d: ByteArray): Frame? {
        if (d.size < 13 || (d[0].toInt() and 0xFF) != 0x55) return null
        val len = (d[1].toInt() and 0xFF) or ((d[2].toInt() and 0x03) shl 8)
        if (len != d.size || crc8(d, 3) != (d[3].toInt() and 0xFF)) return null
        val c = (d[len - 2].toInt() and 0xFF) or ((d[len - 1].toInt() and 0xFF) shl 8)
        if (crc16(d, len - 2) != c) return null
        return Frame(d[4].toInt() and 0xFF, d[8].toInt() and 0xFF, d[9].toInt() and 0xFF, d[10].toInt() and 0xFF, d.copyOfRange(11, len - 2))
    }

    sealed class Report {
        data class Attitude(val pan: Float, val tilt: Float, val roll: Float) : Report()
        data class Asleep(val on: Boolean) : Report()
        data class Setting(val param: Param, val value: Int) : Report()
    }

    fun report(f: Frame): Report? {
        val p = f.payload
        fun u(i: Int) = p[i].toInt() and 0xFF
        fun word(i: Int) = ((u(i)) or (u(i + 1) shl 8)).toShort().toInt()
        return when {
            f.cset == 0x04 && f.cid == 0x05 && p.size >= 6 -> {
                val tilt = Math.floorMod(1800 - word(0) + 1800, 3600) - 1800
                Report.Attitude(word(4) / 10f, tilt / 10f, word(2) / 10f)
            }
            f.cset == 0x04 && f.cid == 0x0F && f.kind and 0x80 != 0 && p.size >= 4 && u(0) == 0 && u(2) == 1 -> when {
                u(1) == 0x23 && u(3) == 0x11 -> Report.Asleep(true)
                u(1) == 0x23 && u(3) == 0x10 -> Report.Asleep(false)
                else -> Param.of(u(1))?.takeIf { it.allows(u(3)) }?.let { Report.Setting(it, u(3)) }
            }
            else -> null
        }
    }

    /** Cuts a byte stream into frames; skips garbage and frames with bad checksums. */
    class Splitter {
        private var buf = ByteArray(0)

        fun feed(data: ByteArray): List<Frame> {
            buf += data
            val out = mutableListOf<Frame>()
            while (true) {
                val start = buf.indexOfFirst { (it.toInt() and 0xFF) == 0x55 }
                if (start < 0) {
                    buf = ByteArray(0)
                    break
                }
                if (start > 0) buf = buf.copyOfRange(start, buf.size)
                if (buf.size < 4) break
                val len = (buf[1].toInt() and 0xFF) or ((buf[2].toInt() and 0x03) shl 8)
                if (len < 13 || crc8(buf, 3) != (buf[3].toInt() and 0xFF)) {
                    buf = buf.copyOfRange(1, buf.size)
                    continue
                }
                if (buf.size < len) break
                val f = parse(buf.copyOfRange(0, len))
                if (f != null) {
                    out += f
                    buf = buf.copyOfRange(len, buf.size)
                } else {
                    buf = buf.copyOfRange(1, buf.size)
                }
            }
            return out
        }
    }

    /** RS and Ronin gimbals only. DJI drones and cameras share the maker id and must never show up. */
    fun isGimbal(name: String, djiId: Boolean): Boolean {
        var model = name.uppercase().replace(" ", "").replace("_", "")
        if (model.startsWith("DJI")) model = model.removePrefix("DJI")
        model = model.trimStart('-')
        val rs = model.startsWith("RS") && model.length > 2 && (model[2].isDigit() || model[2] == 'C')
        return (rs || model.startsWith("RONIN")) && (djiId || name.uppercase().startsWith("DJI"))
    }
}
