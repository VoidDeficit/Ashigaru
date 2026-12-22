package dev.ashigaru

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.concurrent.thread

class SonyWifiTest {
    private fun le(vararg v: Int) = ByteBuffer.allocate(4 * v.size).order(ByteOrder.LITTLE_ENDIAN).apply { v.forEach { putInt(it) } }.array()
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

    /** Answers like the camera; records every operation it was asked for. */
    private fun fakeCamera(ops: MutableList<Int>): Int {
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
                    val (_, body) = SonyWifi.receive(ci)
                    val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                    b.int
                    val op = b.short.toInt() and 0xFFFF
                    val id = b.int
                    ops += op
                    val data = when (op) {
                        0x9202 -> byteArrayOf(1)
                        0x1009 -> le(12, jpeg.size, 0) + jpeg + byteArrayOf(0, 0, 0)
                        else -> null
                    }
                    if (data != null) {
                        SonyWifi.send(co, 9, le(id) + ByteArray(8))
                        SonyWifi.send(co, 12, le(id) + data)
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
