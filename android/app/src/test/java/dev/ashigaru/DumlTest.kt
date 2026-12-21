package dev.ashigaru

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DumlTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** Frames from a capture, as published in the rs4-remote tests; the same as in src/protocol.rs. */
    private val stick = bytes(
        0x55, 0x16, 0x04, 0xfc, 0x00, 0x04, 0xf7, 0x00, 0x00, 0x04, 0x01, 0x00, 0x04, 0x00, 0x04, 0x54, 0x04, 0x00, 0x00, 0x02,
        0xc7, 0x8a,
    )
    private val keepalive = bytes(0x55, 0x0d, 0x04, 0x33, 0x02, 0xe5, 0x2c, 0x00, 0x40, 0x00, 0x0e, 0x64, 0x9d)

    @Test
    fun rebuildsCapturedFrames() {
        assertArrayEquals(stick, Duml.build(0, 4, 247, 0, 4, 1, stick.copyOfRange(11, 20)))
        assertArrayEquals(keepalive, Duml.build(2, 0xE5, 0x2C, 0x40, 0, 0x0E, ByteArray(0)))
        val v = (0x0454 - 1024f) / 660f
        assertArrayEquals(stick, Duml.Command.Stick(v + 1e-4f, 0f, 0f).encode(247))
    }

    /** Our own capture: the Ronin app sets follow speed to fast, the gimbal confirms. */
    @Test
    fun followSpeedMatchesTheCapture() {
        val sent = hex("5510045602048b0440040f4101fcc3d0")
        assertArrayEquals(sent, Duml.Command.SetParam(Duml.Param.FollowSpeed, 0xFC).encode(0x048b))
        val reply = Duml.parse(hex("5511049204028b0480040f004101fc2cd7"))!!
        assertEquals(Duml.Report.Setting(Duml.Param.FollowSpeed, 0xFC), Duml.report(reply))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unseenValuesAreNeverSent() {
        Duml.Command.SetParam(Duml.Param.FollowSpeed, 0x80)
    }

    @Test
    fun stickValuesStayInRange() {
        val cases = listOf(0f to 1024, 1f to 1684, -1f to 364, 9f to 1684, -9f to 364, Float.NaN to 1024)
        for ((v, want) in cases) assertEquals(want, Duml.stickValue(v))
    }

    @Test
    fun rejectsEverySingleBitError() {
        for (bit in 0 until stick.size * 8) {
            val bad = stick.copyOf()
            bad[bit / 8] = (bad[bit / 8].toInt() xor (1 shl (bit % 8))).toByte()
            assertNull("bit $bit", Duml.parse(bad))
        }
    }

    @Test
    fun splitsAStream() {
        val stream = bytes(0x55, 0xff, 0x03, 0x00, 0x12) + stick + keepalive + bytes(0x55) + stick
        val frames = Duml.Splitter().feed(stream)
        assertEquals(listOf(0x01, 0x0E, 0x01), frames.map { it.cid })
    }

    @Test
    fun attitude() {
        val f = Duml.parse(Duml.build(4, 2, 0, 0, 4, 5, bytes(0x08, 0x07, 10, 0, 0x02, 0xFB)))!!
        val a = Duml.report(f) as Duml.Report.Attitude
        assertEquals(-127.8f, a.pan, 0.01f)
        assertEquals(0f, a.tilt, 0.01f)
        assertEquals(1f, a.roll, 0.01f)
    }

    @Test
    fun onlyGimbals() {
        assertTrue(Duml.isGimbal("DJI RS4 MINI-062M56", false))
        assertTrue(Duml.isGimbal("RS 3 Mini", true))
        assertTrue(Duml.isGimbal("Ronin-S", true))
        assertFalse(Duml.isGimbal("DJI Mini 4 Pro", true))
        assertFalse(Duml.isGimbal("RS4", false))
        assertFalse(Duml.isGimbal("ZV-E10", false))
    }
}
