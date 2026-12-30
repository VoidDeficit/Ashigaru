package dev.ashigaru

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SonyPropsTest {
    @Test
    fun readsTheListAndSkipsStrings() {
        var d = testDump(
            listOf(
                TestProp(0x5007, 4, 1, 1, 400, choices = listOf(280, 400, 560)),
                TestProp(0x5010, 3, 1, 1, -700, choices = listOf(-700, 0, 700)),
            ),
        )
        // A string property in between, as real bodies send them.
        d[0] = 3
        d += byteArrayOf(0x01, 0xD2.toByte(), 0xFF.toByte(), 0xFF.toByte(), 1, 1, 0, 2, 'a'.code.toByte(), 0, 'b'.code.toByte(), 0, 0)
        val props = SonyProps.parse(d)
        assertEquals(2, props.size)
        assertEquals(400L, props[0].value)
        assertEquals(listOf(280L, 400L, 560L), props[0].choices)
        assertEquals(-700L, props[1].value)
        assertTrue(props[0].accepts(560))
        assertFalse(props[0].accepts(500))
        assertThrows(IllegalArgumentException::class.java) { SonyProps.parse(d.copyOf(d.size - 5)) }
    }

    @Test
    fun readsRangesAndSignedValues() {
        val props = SonyProps.parse(
            testDump(
                listOf(
                    TestProp(0x5010, 3, 1, 1, -700, range = Triple(-900, 900, 300)),
                    TestProp(0xD20D, 6, 1, 1, 0xFFFFFFFFL, range = Triple(0, 0xFFFFFFFFL, 1)),
                    TestProp(0x5007, 5, 1, 1, 280, range = Triple(280, 2200, 10)),
                ),
            ),
        )
        assertEquals(3, props.size)
        assertEquals(Prop.Range(-900, 900, 300), props[0].range)
        assertEquals(-700L, props[0].value)
        assertTrue(props[0].accepts(600))
        assertFalse(props[0].accepts(650))
        assertEquals(0xFFFFFFFFL, props[1].value)
        assertTrue(props[2].accepts(560))
        assertFalse(props[2].accepts(561))
        assertEquals(0xFFFFFFFFL, SonyProps.parse(testDump(listOf(TestProp(0xD20D, 6, 0, 1, 0xFFFFFFFFL))))[0].value)
    }

    @Test
    fun valuesReadLikeOnTheCamera() {
        assertEquals("f/5,6", SonyProps.show(0x5007, 560))
        assertEquals("1/125", SonyProps.show(0xD20D, (1L shl 16) or 125))
        assertEquals("2,5″", SonyProps.show(0xD20D, (25L shl 16) or 10))
        assertEquals("ISO Auto", SonyProps.show(0xD21E, 0xFFFFFF))
        assertEquals("ISO 800", SonyProps.show(0xD21E, 800))
        assertEquals("−0,7 EV", SonyProps.show(0x5010, -700))
        assertEquals("Digitalzoom", SonyProps.show(SonyProps.ZOOM_SETTING, 4))
        assertEquals("2×", SonyProps.show(SonyProps.ZOOM_SCALE, 2000))
        assertEquals("Wert 0x1234", SonyProps.show(0x5005, 0x1234))
        assertEquals("16 (0x10)", SonyProps.show(0xD999, 16))
        assertEquals("30", SonyProps.show(SonyProps.ZOOM_BAR, 0x011E))
        assertEquals("50 % fern", SonyProps.show(SonyProps.FOCUS_POSITION, 0x8000))
    }

    @Test
    fun onlyListedSettingsAreChanged() {
        fun p(code: Int, enabled: Int) = Prop(code, 2, 1, enabled, 1, choices = listOf(1, 2))
        assertTrue(p(0xD0DA, 1).accepts(2))
        assertFalse(p(0xD0DA, 0).accepts(2))
        assertFalse("priority between PC and camera", p(0xD25A, 1).accepts(1))
        assertFalse("formats the card", p(0xD2CA, 1).accepts(1))
        assertFalse("mode dial", p(0x500E, 1).accepts(1))
        assertFalse(Prop(0xD999, 1, 1, 1, 0, choices = listOf(1)).accepts(1))
        assertFalse("only stepping", Prop(0xD0DA, 2, 0, 1, 1, choices = listOf(1, 2)).accepts(2))
        // Buttons, USB power, PC priority, formatting: never changed from here.
        val never = listOf(0xD25A, 0xD150, 0xD223, 0xD2CA, 0xD2E2, 0xD2C1, 0xD2C2, 0xD2C8, 0xD2E6, 0xD2C7)
        assertTrue(SonyProps.KNOWN.none { it.code in never })
        val codes = SonyProps.KNOWN.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test
    fun tellsPhotoAndMovieModesByTheRemainingCount() {
        fun prop(code: Int, value: Long) = Prop(code, 6, 0, 1, value)
        // Movie mode: the card is counted in movie seconds, photos left reads 0.
        val inMovie = mapOf(SonyProps.MOVIE_TIME to prop(SonyProps.MOVIE_TIME, 54051), SonyProps.PHOTOS_LEFT to prop(SonyProps.PHOTOS_LEFT, 0))
        assertEquals(CaptureMode.Movie, captureMode(inMovie))
        // Photo mode: photos left > 0, movie seconds 0.
        val inPhoto = mapOf(SonyProps.MOVIE_TIME to prop(SonyProps.MOVIE_TIME, 0), SonyProps.PHOTOS_LEFT to prop(SonyProps.PHOTOS_LEFT, 1234))
        assertEquals(CaptureMode.Photo, captureMode(inPhoto))
        // No card, both zero, or nothing reported yet: unknown, the bar shows both triggers.
        val empty = mapOf(SonyProps.MOVIE_TIME to prop(SonyProps.MOVIE_TIME, 0), SonyProps.PHOTOS_LEFT to prop(SonyProps.PHOTOS_LEFT, 0))
        assertEquals(CaptureMode.Unknown, captureMode(empty))
        assertEquals(CaptureMode.Unknown, captureMode(emptyMap()))
        assertEquals(CaptureMode.Movie, captureMode(mapOf(SonyProps.MOVIE_TIME to prop(SonyProps.MOVIE_TIME, 60))))
        assertEquals(CaptureMode.Photo, captureMode(mapOf(SonyProps.PHOTOS_LEFT to prop(SonyProps.PHOTOS_LEFT, 5))))
    }

    @Test
    fun encodesLittleEndianOfTheTypesWidth() {
        assertEquals(1, SonyProps.encode(2, 1)?.size)
        assertEquals(4, SonyProps.encode(6, 800)?.size)
        assertEquals(8, SonyProps.encode(8, 1)?.size)
        val b = SonyProps.encode(4, 560)!!
        assertEquals(0x30.toByte(), b[0])
        assertEquals(0x02.toByte(), b[1])
        val neg = SonyProps.encode(3, -3)!!
        assertEquals(0xFD.toByte(), neg[0])
        assertEquals(0xFF.toByte(), neg[1])
        assertNull(SonyProps.encode(0xFFFF, 1))
        assertNotNull(SonyProps.known(SonyProps.FOCUS_MODE))
        assertNull(SonyProps.known(0xD999))
    }
}
