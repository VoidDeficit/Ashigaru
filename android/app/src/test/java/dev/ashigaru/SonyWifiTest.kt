package dev.ashigaru

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.concurrent.thread

class SonyWifiTest {
    private fun le(vararg v: Int) = ByteBuffer.allocate(4 * v.size).order(ByteOrder.LITTLE_ENDIAN).apply { v.forEach { putInt(it) } }.array()
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

    /**
     * Answers like the camera; records every operation it was asked for, its parameters, and any data sent along.
     * Answers 0x9209 (settings) with [props] when given.
     */
    private fun fakeCamera(
        ops: MutableList<Int>,
        calls: MutableList<Pair<Int, List<Int>>> = mutableListOf(),
        writes: MutableList<Pair<Int, ByteArray>> = mutableListOf(),
        props: ByteArray? = null,
    ): Int {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            val command = server.accept()
            val ci = DataInputStream(command.getInputStream())
            val co = command.getOutputStream()
            SonyWifi.receive(ci) // hello with id and name
            SonyWifi.send(co, 2, le(1) + ByteArray(16))
            val event = server.accept()
            SonyWifi.receive(DataInputStream(event.getInputStream()))
            SonyWifi.send(event.getOutputStream(), 4, ByteArray(0))
            try {
                while (true) {
                    val (kind, body) = SonyWifi.receive(ci)
                    if (kind != 6) continue
                    val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                    val phase = b.int
                    val op = b.short.toInt() and 0xFFFF
                    val id = b.int
                    val params = List((body.size - 10) / 4) { b.int }
                    ops += op
                    calls += op to params
                    if (phase == 2) {
                        SonyWifi.receive(ci) // data header
                        val (_, data) = SonyWifi.receive(ci)
                        writes += op to data.copyOfRange(4, data.size)
                    }
                    val answer = when (op) {
                        0x9202 -> byteArrayOf(1)
                        0x1009 -> le(12, jpeg.size, 0) + jpeg + byteArrayOf(0, 0, 0)
                        0x9209 -> props
                        else -> null
                    }
                    if (answer != null) {
                        SonyWifi.send(co, 9, le(id) + ByteArray(8))
                        SonyWifi.send(co, 12, le(id) + answer)
                    }
                    SonyWifi.send(co, 7, byteArrayOf(0x01, 0x20) + le(id))
                    if (op == 0x1003) break
                }
            } catch (_: Exception) {
            }
        }
        return server.localPort
    }

    @Test
    fun fetchesPicturesAndNothingElse() {
        val ops = Collections.synchronizedList(mutableListOf<Int>())
        val port = fakeCamera(ops)
        SonyWifi.open("127.0.0.1", ByteArray(16) { 7 }, port, 5000).use { cam ->
            assertArrayEquals(jpeg, cam.picture())
            assertArrayEquals(jpeg, cam.picture())
        }
        Thread.sleep(200)
        assertEquals(listOf(0x1001, 0x1002, 0x9201, 0x9201, 0x9202, 0x9201, 0x1009, 0x1009, 0x1003), ops.toList())
    }

    @Test
    fun readsSettingsAndChangesOnlyOfferedValues() {
        val ops = Collections.synchronizedList(mutableListOf<Int>())
        val calls = Collections.synchronizedList(mutableListOf<Pair<Int, List<Int>>>())
        val writes = Collections.synchronizedList(mutableListOf<Pair<Int, ByteArray>>())
        val dump = testDump(
            listOf(
                TestProp(0x5007, 4, 1, 1, 400, choices = listOf(280, 400, 560)),
                TestProp(SonyProps.ZOOM_SETTING, 2, 1, 1, 1, choices = listOf(1, 3, 4)),
                TestProp(SonyProps.ZOOM_BAR, 6, 0, 1, 30),
                TestProp(SonyProps.FOCUS_POSITION, 4, 0, 1, 30000),
                TestProp(0xD21E, 6, 1, 1, 800, choices = listOf(100, 200, 400, 800, 1600)),
                TestProp(SonyProps.FOCUS_MODE, 4, 1, 1, 1, choices = listOf(1, 2)),
            ),
        )
        val port = fakeCamera(ops, calls, writes, dump)
        SonyWifi.open("127.0.0.1", ByteArray(16) { 7 }, port, 5000).use { cam ->
            val props = cam.settings()
            assertEquals(6, props.size)
            val aperture = props.first { it.code == 0x5007 }
            var refused = false
            try {
                cam.set(aperture, 500)
            } catch (_: IOException) {
                refused = true
            }
            assertTrue(refused)
            cam.set(aperture, 560)
            cam.zoom(1)
            cam.focus(-3)
            cam.zoom(0)
            var tooFast = false
            try {
                cam.zoom(9)
            } catch (_: IOException) {
                tooFast = true
            }
            assertTrue(tooFast)
            var tooFar = false
            try {
                cam.focus(8)
            } catch (_: IOException) {
                tooFar = true
            }
            assertTrue(tooFar)
        }
        Thread.sleep(200)
        assertEquals(
            listOf(0x1001, 0x1002, 0x9201, 0x9201, 0x9202, 0x9201, 0x9209, 0x9205, 0x9207, 0x9207, 0x9207, 0x1003),
            ops.toList(),
        )
        assertEquals(4, writes.size)
        assertEquals(listOf(0x9205, 0x9207, 0x9207, 0x9207), writes.map { it.first })
        assertArrayEquals(byteArrayOf(0x30, 0x02), writes[0].second)
        assertArrayEquals(byteArrayOf(0x01), writes[1].second)
        assertArrayEquals(byteArrayOf(0xFD.toByte(), 0xFF.toByte()), writes[2].second)
        assertArrayEquals(byteArrayOf(0x00), writes[3].second)
        assertEquals(listOf(0x5007, 1), calls.first { it.first == 0x9205 }.second)
        val controls = calls.filter { it.first == 0x9207 }.map { it.second }
        assertEquals(listOf(listOf(SonyProps.ZOOM_OPERATION, 1), listOf(SonyProps.NEAR_FAR, 1), listOf(SonyProps.ZOOM_OPERATION, 1)), controls)
    }

    @Test
    fun pressesMovieButtonAndShutter() {
        val ops = Collections.synchronizedList(mutableListOf<Int>())
        val calls = Collections.synchronizedList(mutableListOf<Pair<Int, List<Int>>>())
        val writes = Collections.synchronizedList(mutableListOf<Pair<Int, ByteArray>>())
        val port = fakeCamera(ops, calls, writes)
        SonyWifi.open("127.0.0.1", ByteArray(16) { 7 }, port, 5000).use { cam ->
            cam.record(true)
            cam.record(false)
            cam.shutter()
        }
        Thread.sleep(200)
        assertEquals(6, writes.size)
        assertTrue(writes.all { it.first == 0x9207 })
        val codes = calls.filter { it.first == 0x9207 }.map { it.second[0] }
        assertEquals(
            listOf(
                SonyProps.MOVIE_REC, SonyProps.MOVIE_REC,
                SonyProps.SHUTTER_HALF, SonyProps.SHUTTER_RELEASE, SonyProps.SHUTTER_RELEASE, SonyProps.SHUTTER_HALF,
            ),
            codes,
        )
        val press = byteArrayOf(2, 0).toList()
        val release = byteArrayOf(1, 0).toList()
        assertEquals(listOf(press, release, press, press, release, release), writes.map { it.second.toList() })
    }

    @Test
    fun findsTheCameraPortAndKeepsTheOrder() {
        val server = ServerSocket(0)
        val closed = ServerSocket(0).run { localPort.also { close() } }
        assertEquals("127.0.0.1", SonyWifi.firstOpen(listOf("127.0.0.1"), server.localPort, 300))
        assertNull(SonyWifi.firstOpen(listOf("127.0.0.1"), closed, 300))
        server.close()
    }

    @Test
    fun brokenPicturesAreIgnored() {
        assertNull(SonyWifi.cut(byteArrayOf(1, 2, 3)))
        assertNull(SonyWifi.cut(le(8, 100)))
        assertNull(SonyWifi.cut(le(8, 2) + byteArrayOf(0, 0)))
        assertArrayEquals(jpeg, SonyWifi.cut(le(8, jpeg.size) + jpeg))
    }
}
