package dev.ashigaru

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** One setting the camera reports: its value, what it accepts right now, and how it may be changed. */
data class Prop(
    val code: Int,
    val typ: Int,
    /** 1: can be set to a value, 0: can only be stepped up or down. */
    val getset: Int,
    /** 1: in use, 0: not now, 2: shown only. */
    val enabled: Int,
    val value: Long,
    /** Values the camera accepts now. Empty for ranges. */
    val choices: List<Long> = emptyList(),
    val range: Range? = null,
) {
    data class Range(val low: Long, val high: Long, val step: Long)

    fun settable(): Boolean = enabled == 1 && SonyProps.known(code)?.change == true

    /** Can be set to [v] right now: listed by us, offered by the camera. */
    fun accepts(v: Long): Boolean {
        if (!settable() || getset != 1) return false
        val r = range
        return if (r != null) {
            v in r.low..r.high && (r.step <= 0 || (v - r.low) % r.step == 0L)
        } else {
            choices.contains(v)
        }
    }
}

/** What kind of trigger the camera wants: photo in a photo mode, movie in a movie or S&Q mode. */
enum class CaptureMode { Photo, Movie, Unknown }

/**
 * The camera counts the card in photos while in a photo mode (0xD249) and in movie seconds while in a
 * movie or S&Q mode (0xD24A) – the other count reads zero. No card or full card leaves it unknown.
 */
fun captureMode(props: Map<Int, Prop>): CaptureMode {
    val seconds = props[SonyProps.MOVIE_TIME]?.value
    val photos = props[SonyProps.PHOTOS_LEFT]?.value
    if (seconds != null && photos != null) {
        if (seconds > 0 && photos == 0L) return CaptureMode.Movie
        if (photos > 0 && seconds == 0L) return CaptureMode.Photo
        return CaptureMode.Unknown
    }
    if (seconds != null && seconds > 0) return CaptureMode.Movie
    if (photos != null && photos > 0) return CaptureMode.Photo
    return CaptureMode.Unknown
}

sealed class Kind {
    class Names(val names: List<Pair<Long, String>>) : Kind()
    object Aperture : Kind()
    object Shutter : Kind()
    object Iso : Kind()
    object Ev : Kind()
    object Kelvin : Kind()
    object Percent : Kind()
    object Scale : Kind()
    object Number : Kind()
    /** Zoom bar position, low byte. */
    object Bar : Kind()
    /** Focal length, millionths of a millimetre. */
    object Millimetre : Kind()
    /** Focus position, 0 far to 0xFFFF near, shown as percent towards far. */
    object FocusPosition : Kind()

    /** Values that line up from small to large, so a slider makes sense. */
    val ordered: Boolean
        get() = this is Aperture || this is Shutter || this is Iso || this is Ev || this is Kelvin || this is Number
}

data class Known(
    val code: Int,
    val name: String,
    val group: String,
    val kind: Kind,
    /** Shown in the quick controls. */
    val quick: Boolean,
    /** May be changed from here. Everything else is only shown. */
    val change: Boolean,
)

/**
 * Sony camera settings over PC Remote (protocol 3.00): which ones exist, how their values read, and the
 * property list the camera sends. Port of src/sony.rs of the desktop app; codes and value names from
 * libgphoto2 (LGPL-2.1) and darkgrade (Apache-2.0). Only what is listed in [KNOWN] can ever be changed,
 * and only to values the camera itself offers.
 */
object SonyProps {
    const val ZOOM_OPERATION = 0xD2DD
    /** Manual focus step, int16 from -7 (near) to 7 (far). Only in MF or DMF. */
    const val NEAR_FAR = 0xD2D1
    const val FOCUS_MODE = 0x500A
    const val ZOOM_ENABLED = 0xD25B
    const val ZOOM_SCALE = 0xD25C
    const val ZOOM_SETTING = 0xD25F
    /** Zoom speed levels the camera takes: its range maximum is the fastest. */
    const val ZOOM_SPEED = 0xD25E
    const val BATTERY = 0xD218
    /** Packed, the low byte is the zoom bar position: 0 at full wide, about 100 at the end of optical zoom. */
    const val ZOOM_BAR = 0xD25D
    /** 0 at the far end, 0xFFFF at the near end. Some bodies do not update it. */
    const val FOCUS_POSITION = 0xE043
    /** Button controls over 0x9207; u16 value: 2 = press, 1 = release (movie: 2 = start, 1 = stop). */
    const val SHUTTER_HALF = 0xD2C1
    const val SHUTTER_RELEASE = 0xD2C2
    const val MOVIE_REC = 0xD2C8
    /** 0 = not recording, 1 = recording, 2 = failed. */
    const val MOVIE_STATE = 0xD21D
    /** Seconds of movie that still fit on the card: 0 in a photo mode. */
    const val MOVIE_TIME = 0xD24A
    /** Photos that still fit on the card: 0 in a movie mode. */
    const val PHOTOS_LEFT = 0xD249

    /** Order the groups are shown in. */
    val GROUPS = listOf("Belichtung", "Farbe", "Fokus", "Zoom", "Film", "Foto", "Kamera", "Weitere (nur Anzeige)")

    private fun names(vararg pairs: Pair<Int, String>) = Kind.Names(pairs.map { it.first.toLong() to it.second })

    private val ON_OFF = names(0 to "Aus", 1 to "An")

    private fun k(
        code: Int, name: String, group: String, kind: Kind,
        quick: Boolean = false, change: Boolean = true,
    ) = Known(code, name, group, kind, quick, change)

    val KNOWN: List<Known> = listOf(
        k(0x500E, "Modus", "Belichtung", names(1 to "M", 2 to "P", 3 to "A", 4 to "S"), change = false),
        k(0x5007, "Blende", "Belichtung", Kind.Aperture, quick = true),
        k(0xD20D, "Zeit", "Belichtung", Kind.Shutter, quick = true),
        k(0xD21E, "ISO", "Belichtung", Kind.Iso, quick = true),
        k(0x5010, "Korrektur", "Belichtung", Kind.Ev, quick = true),
        k(
            0x500B, "Messmodus", "Belichtung",
            names(
                0x8001 to "Multi", 0x8002 to "Mittenbetont", 0x8003 to "Ganzes Bild",
                0x8004 to "Spot", 0x8005 to "Spot groß", 0x8006 to "Lichter",
            ),
        ),
        k(
            0x5005, "Weißabgleich", "Farbe",
            names(
                0x0002 to "Auto", 0x0004 to "Tageslicht", 0x8011 to "Schatten", 0x8010 to "Bewölkt",
                0x0006 to "Glühlampe", 0x8001 to "Leuchtst. warm", 0x8002 to "Leuchtst. kalt",
                0x8003 to "Leuchtst. Tag", 0x8004 to "Leuchtst. Tageslicht", 0x0007 to "Blitz",
                0x8030 to "Unterwasser", 0x8012 to "Farbtemperatur", 0x8020 to "Eigener 1",
                0x8021 to "Eigener 2", 0x8022 to "Eigener 3", 0x8023 to "Eigener",
            ),
            quick = true,
        ),
        k(0xD20F, "Farbtemperatur", "Farbe", Kind.Kelvin),
        k(
            0xD240, "Kreativmodus", "Farbe",
            names(
                1 to "Standard", 2 to "Lebhaft", 3 to "Porträt", 4 to "Landschaft", 5 to "Sonnenuntergang",
                6 to "Schwarzweiß", 7 to "Hell", 8 to "Neutral", 9 to "Klar", 10 to "Tief", 11 to "Nacht",
                12 to "Herbstlaub", 13 to "Sepia",
            ),
        ),
        k(
            0xD23F, "Bildprofil", "Farbe",
            names(0 to "Aus", 1 to "PP1", 2 to "PP2", 3 to "PP3", 4 to "PP4", 5 to "PP5", 6 to "PP6", 7 to "PP7", 8 to "PP8", 9 to "PP9", 10 to "PP10", 11 to "PP11"),
        ),
        k(
            0x500A, "Fokus", "Fokus",
            names(1 to "Manuell", 2 to "AF-S", 0x8004 to "AF-C", 0x8005 to "AF-A", 0x8006 to "DMF"),
            quick = true,
        ),
        k(
            0xD22C, "Fokusfeld", "Fokus",
            names(
                0x0001 to "Breit", 0x0002 to "Feld", 0x0003 to "Mitte", 0x0101 to "Flex. Spot S",
                0x0102 to "Flex. Spot M", 0x0103 to "Flex. Spot L", 0x0104 to "Erw. Flex. Spot",
                0x0201 to "Tracking breit", 0x0202 to "Tracking Feld", 0x0203 to "Tracking Mitte",
                0x0204 to "Tracking Spot S", 0x0205 to "Tracking Spot M", 0x0206 to "Tracking Spot L",
                0x0207 to "Tracking erw. Spot",
            ),
        ),
        k(ZOOM_SETTING, "Zoomart", "Zoom", names(1 to "Nur optisch", 3 to "Klarbild-Zoom", 4 to "Digitalzoom"), quick = true),
        k(ZOOM_SCALE, "Vergrößerung", "Zoom", Kind.Scale, change = false),
        k(ZOOM_ENABLED, "Zoom über PC", "Zoom", names(0 to "Nicht möglich", 1 to "Möglich"), change = false),
        k(
            0xD0DA, "SteadyShot Film", "Film",
            names(1 to "Aus", 2 to "Standard", 3 to "Aktiv", 4 to "Dynamisch aktiv"),
        ),
        k(
            0xD241, "Dateiformat", "Film",
            names(3 to "AVCHD", 8 to "XAVC S 4K", 9 to "XAVC S HD", 0x0C to "XAVC S 4K", 0x0D to "XAVC S HD"),
        ),
        k(
            0xD286, "Bildrate", "Film",
            names(
                1 to "120p", 2 to "100p", 3 to "60p", 4 to "50p", 5 to "30p", 6 to "25p", 7 to "24p",
                8 to "23,98p", 9 to "29,97p", 10 to "59,94p", 0x17 to "119,88p",
            ),
        ),
        k(0xD0D2, "Tonaufnahme", "Film", ON_OFF),
        k(0xD0D9, "SteadyShot Foto", "Foto", names(1 to "Aus", 2 to "An")),
        k(0xD211, "Seitenverhältnis", "Foto", names(1 to "3:2", 2 to "16:9", 3 to "4:3", 4 to "1:1")),
        k(0xD203, "Bildgröße", "Foto", names(1 to "L", 2 to "M", 3 to "S")),
        k(
            0x5013, "Bildfolge", "Foto",
            names(
                0x0000_0001 to "Einzelbild", 0x0001_0002 to "Serie hoch", 0x0001_8010 to "Serie hoch+",
                0x0001_8012 to "Serie niedrig", 0x0001_8015 to "Serie mittel", 0x0003_8003 to "Selbstauslöser 5 s",
                0x0003_8004 to "Selbstauslöser 10 s", 0x0003_8005 to "Selbstauslöser 2 s",
            ),
        ),
        k(0xD222, "Speicherziel", "Foto", names(1 to "Nur PC", 0x11 to "PC und Kamera", 0x10 to "Nur Kamera")),
        k(
            0x5004, "Bildqualität", "Foto",
            names(
                0x01 to "JPEG Light", 0x02 to "JPEG Standard", 0x03 to "JPEG Fine", 0x04 to "JPEG Extra Fine",
                0x10 to "RAW", 0x11 to "RAW+JPEG Light", 0x12 to "RAW+JPEG Standard", 0x13 to "RAW+JPEG Fine",
                0x14 to "RAW+JPEG Extra Fine", 0x31 to "HEIF Light", 0x32 to "HEIF Standard", 0x33 to "HEIF Fine",
                0x34 to "HEIF Extra Fine", 0x41 to "RAW+HEIF Light", 0x42 to "RAW+HEIF Standard",
                0x43 to "RAW+HEIF Fine", 0x44 to "RAW+HEIF Extra Fine",
            ),
        ),
        k(
            0xD0FA, "Creative Look", "Farbe",
            names(
                0x0001 to "Standard", 0x0002 to "Portrait", 0x0003 to "Neutral", 0x0004 to "Vivid", 0x0005 to "Vivid 2",
                0x0006 to "Film", 0x0007 to "Instant", 0x0008 to "Soft highkey", 0x0009 to "Monochrome",
                0x000a to "Sepia", 0x000b to "Film 2", 0x000c to "Film 3", 0x0101 to "Custom look 1",
                0x0102 to "Custom look 2", 0x0103 to "Custom look 3", 0x0104 to "Custom look 4",
                0x0105 to "Custom look 5", 0x0106 to "Custom look 6",
            ),
        ),
        k(0xD253, "Dateiformat Foto", "Foto", names(0x01 to "RAW", 0x02 to "RAW+JPEG", 0x03 to "JPEG")),
        k(0xD252, "JPEG-Qualität", "Foto", names(0x01 to "Extra Fine", 0x02 to "Fine", 0x03 to "Standard", 0x04 to "Light")),
        k(
            0xD242, "Aufnahmeeinstellung", "Film",
            names(
                0x01 to "60p 50M · XAVC S", 0x02 to "30p 50M · XAVC S", 0x03 to "24p 50M · XAVC S",
                0x04 to "50p 50M · XAVC S", 0x05 to "25p 50M · XAVC S", 0x06 to "60i 24M (FX) · AVCHD",
                0x07 to "50i 24M (FX) · AVCHD", 0x08 to "60i 17M (FH) · AVCHD", 0x09 to "50i 17M (FH) · AVCHD",
                0x0a to "60p 28M (PS) · AVCHD", 0x0b to "50p 28M (PS) · AVCHD", 0x0c to "24p 24M (FX) · AVCHD",
                0x0d to "25p 24M (FX) · AVCHD", 0x0e to "24p 17M (FH) · AVCHD", 0x0f to "25p 17M (FH) · AVCHD",
                0x10 to "720 120p 50M · XAVC S", 0x11 to "720 100p 50M · XAVC S", 0x12 to "1080 30p 16M · MP4",
                0x13 to "1080 25p 16M · MP4", 0x14 to "720 30p 6M · MP4", 0x15 to "720 25p 6M · MP4",
                0x16 to "1080 60p 28M · MP4", 0x17 to "1080 50p 28M · MP4", 0x18 to "60p 25M · XAVC S HD",
                0x19 to "50p 25M · XAVC S HD", 0x1a to "30p 16M · XAVC S HD", 0x1b to "25p 16M · XAVC S HD",
                0x1c to "1080 120p 100M · XAVC S HD", 0x1d to "1080 100p 100M · XAVC S HD",
                0x1e to "1080 120p 60M · XAVC S HD", 0x1f to "1080 100p 60M · XAVC S HD", 0x20 to "30p 100M · XAVC S 4K",
                0x21 to "25p 100M · XAVC S 4K", 0x22 to "24p 100M · XAVC S 4K", 0x23 to "30p 60M · XAVC S 4K",
                0x24 to "25p 60M · XAVC S 4K", 0x25 to "24p 60M · XAVC S 4K", 0x26 to "600M 4:2:2 10-bit",
                0x27 to "500M 4:2:2 10-bit", 0x28 to "400M 4:2:0 10-bit", 0x29 to "300M 4:2:2 10-bit",
                0x2a to "280M 4:2:2 10-bit", 0x2b to "250M 4:2:2 10-bit", 0x2c to "240M 4:2:2 10-bit",
                0x2d to "222M 4:2:2 10-bit", 0x2e to "200M 4:2:2 10-bit", 0x2f to "200M 4:2:0 10-bit",
                0x30 to "200M 4:2:0 8-bit", 0x31 to "185M 4:2:2 10-bit", 0x32 to "150M 4:2:0 10-bit",
                0x33 to "150M 4:2:0 8-bit", 0x34 to "140M 4:2:2 10-bit", 0x35 to "111M 4:2:2 10-bit",
                0x36 to "100M 4:2:2 10-bit", 0x37 to "100M 4:2:0 10-bit", 0x38 to "100M 4:2:0 8-bit",
                0x39 to "93M 4:2:2 10-bit", 0x3a to "89M 4:2:2 10-bit", 0x3b to "75M 4:2:0 10-bit",
                0x3c to "60M 4:2:0 8-bit", 0x3d to "50M 4:2:2 10-bit", 0x3e to "50M 4:2:0 10-bit",
                0x3f to "50M 4:2:0 8-bit", 0x40 to "45M 4:2:0 10-bit", 0x41 to "30M 4:2:0 10-bit",
                0x42 to "25M 4:2:0 8-bit", 0x43 to "16M 4:2:0 8-bit", 0x44 to "520M 4:2:2 10-bit",
                0x45 to "260M 4:2:2 10-bit",
            ),
        ),
        k(0xD157, "Gesichts-/Augenerkennung", "Fokus", names(0x01 to "Off", 0x02 to "On")),
        k(
            0xD158, "Erkennungsziel", "Fokus",
            names(
                0x01 to "Person", 0x02 to "Animal + Bird", 0x03 to "Animal", 0x04 to "Bird", 0x05 to "Insect",
                0x06 to "Car/Train", 0x07 to "Plane", 0xffff to "Auto",
            ),
        ),
        k(0xD159, "Auge rechts/links", "Fokus", names(0x01 to "Auto", 0x02 to "Right Eye", 0x03 to "Left Eye")),
        k(0xD1AF, "Vor-AF", "Fokus", names(0x01 to "Off", 0x02 to "On")),
        k(
            0xD288, "RAW-Typ", "Foto",
            names(
                0x01 to "Compressed", 0x02 to "Lossless (L)", 0x03 to "Lossless (M)", 0x04 to "Lossless (S)",
                0x05 to "Uncompressed", 0x06 to "Lossless",
            ),
        ),
        k(0xD0DB, "Lautlos", "Foto", names(0x01 to "Off", 0x02 to "On")),
        k(0xD0DF, "Verschlusstyp", "Foto", names(0x01 to "Auto", 0x02 to "Mechanical", 0x03 to "Electronic")),
        k(0xD1B8, "Gesichtsrahmen", "Fokus", names(0x01 to "OFF", 0x02 to "ON")),
        k(0xD01C, "ISO-Steuerung", "Belichtung", names(1 to "Auto", 2 to "Manual")),
        k(
            0x500C, "Blitzmodus", "Foto",
            names(0x0001 to "Auto", 0x0002 to "Off", 0x0003 to "Fill", 0x8001 to "Slow sync", 0x8003 to "Rear sync"),
        ),
        k(0xD26A, "Livebild-Qualität", "Kamera", names(0x01 to "LOW", 0x02 to "HIGH")),
        k(0xD268, "Größe für PC", "Foto", names(0x01 to "ORIGINAL", 0x02 to "REDUCED")),
        k(0xE050, "Tonpegel", "Film", Kind.Number),
        k(
            0xD201, "DRO/Auto HDR", "Farbe",
            names(
                0x01 to "Aus", 0x02 to "DRO", 0x10 to "DRO+", 0x11 to "DRO Stufe 1", 0x12 to "DRO Stufe 2",
                0x13 to "DRO Stufe 3", 0x14 to "DRO Stufe 4", 0x15 to "DRO Stufe 5", 0x1F to "DRO Auto",
                0x20 to "HDR Auto", 0x21 to "HDR 1 EV", 0x22 to "HDR 2 EV", 0x23 to "HDR 3 EV", 0x24 to "HDR 4 EV",
                0x25 to "HDR 5 EV", 0x26 to "HDR 6 EV",
            ),
        ),
        k(0xD21B, "Bildeffekt", "Farbe", Kind.Number),
        k(0xD200, "Blitzkorrektur", "Foto", Kind.Ev),
        k(0xD263, "Rote-Augen-Reduzierung", "Foto", Kind.Number),
        k(0xD219, "Sensorausschnitt", "Foto", names(1 to "Aus", 2 to "An")),
        k(0xD269, "Format für PC", "Foto", Kind.Number),
        k(0xD255, "AF-Verfolgungsempfindlichkeit", "Fokus", Kind.Number),
        k(0xD231, "Einstellungseffekt im Livebild", "Kamera", names(1 to "An", 2 to "Aus")),
        k(0xD267, "Livebild-Bereich", "Kamera", Kind.Number),
        k(ZOOM_BAR, "Zoomstellung", "Zoom", Kind.Bar, change = false),
        k(0xD214, "Brennweite", "Zoom", Kind.Millimetre, change = false),
        k(FOCUS_POSITION, "Fokusposition", "Fokus", Kind.FocusPosition, change = false),
        k(0xD213, "Fokus gefunden", "Fokus", Kind.Number, change = false),
        k(MOVIE_STATE, "Filmaufnahme", "Kamera", names(0 to "Aus", 1 to "Läuft", 2 to "Fehler"), change = false),
        k(0xD251, "Überhitzung", "Kamera", Kind.Number, change = false),
        k(PHOTOS_LEFT, "Fotos frei (Karte)", "Kamera", Kind.Number, change = false),
        k(MOVIE_TIME, "Filmzeit frei (Karte)", "Kamera", Kind.Number, change = false),
        k(BATTERY, "Akku", "Kamera", Kind.Percent, change = false),
    )

    private val byCode: Map<Int, Known> = KNOWN.associateBy { it.code }
    private val order: Map<Int, Int> = KNOWN.withIndex().associate { it.value.code to it.index }

    fun known(code: Int): Known? = byCode[code]

    /** Position of a setting in [KNOWN]; unknown ones sort last. */
    fun order(code: Int): Int = order[code] ?: (10_000 + code)

    /** Bytes of an integer of PTP type 1 (i8) to 8 (u64). */
    private fun size(typ: Int): Int? = if (typ in 1..8) 1 shl ((typ - 1) / 2) else null

    fun encode(typ: Int, v: Long): ByteArray? {
        val n = size(typ) ?: return null
        return ByteArray(n) { i -> (v shr (8 * i)).toByte() }
    }

    private class Reader(val d: ByteArray) {
        var at = 0

        fun take(n: Int): ByteArray {
            if (n < 0 || d.size - at < n) throw IllegalArgumentException("Einstellungsliste endet zu früh")
            at += n
            return d.copyOfRange(at - n, at)
        }

        fun u8(): Int = take(1)[0].toInt() and 0xFF

        fun u16(): Int {
            val b = take(2)
            return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
        }

        fun u32(): Long {
            val b = take(4)
            var v = 0L
            for (i in 0 until 4) v = v or ((b[i].toLong() and 0xFF) shl (8 * i))
            return v
        }

        /** One value. Integers come back as such, strings and arrays are skipped. */
        fun value(typ: Int): Long? {
            val n = size(typ)
            if (n != null) {
                val b = take(n)
                var u = 0L
                for (i in 0 until n) u = u or ((b[i].toLong() and 0xFF) shl (8 * i))
                if (typ % 2 == 1 && n < 8) {
                    val shift = 64 - 8 * n
                    return (u shl shift) shr shift
                }
                return u
            }
            if (typ == 0xFFFF) {
                val len = u8()
                take(2 * len)
                return null
            }
            val base = typ and 0xFF
            val inner = size(base)
            if ((typ and 0x4000) != 0 && inner != null) {
                val count = u32()
                if (count > d.size) throw IllegalArgumentException("Einstellungsliste endet zu früh")
                take((count * inner).toInt())
                return null
            }
            throw IllegalArgumentException("Unbekannter Datentyp %04x".format(typ))
        }
    }

    /** Reads the answer to 0x9209 (GetAllExtDevicePropInfo). The first one holds all settings, later ones only changes. */
    fun parse(d: ByteArray): List<Prop> {
        val r = Reader(d)
        val count = r.u32()
        r.take(4)
        val out = ArrayList<Prop>()
        for (i in 0 until count.coerceAtMost(4096L).toInt()) {
            val code = r.u16()
            val typ = r.u16()
            val getset = r.u8()
            val enabled = r.u8()
            r.value(typ)
            val value = r.value(typ)
            var p = Prop(code, typ, getset, enabled, value ?: 0L)
            when (r.u8()) {
                1 -> {
                    val low = r.value(typ)
                    val high = r.value(typ)
                    val step = r.value(typ)
                    if (low != null && high != null && step != null) p = p.copy(range = Prop.Range(low, high, step))
                }
                2 -> {
                    // All values the body knows, then the ones it accepts right now.
                    for (list in 0..1) {
                        val n = r.u16()
                        val values = ArrayList<Long>()
                        for (j in 0 until n) r.value(typ)?.let { values += it }
                        if (list == 1 || p.choices.isEmpty()) p = p.copy(choices = values)
                    }
                }
            }
            if (value != null) out += p
        }
        return out
    }

    private fun trim(v: Double): String =
        String.format(Locale.ROOT, "%.1f", v).removeSuffix(".0").replace('.', ',')

    fun show(code: Int, v: Long): String {
        val known = known(code) ?: return "$v (0x${v.toString(16)})"
        return when (val kind = known.kind) {
            is Kind.Names -> kind.names.firstOrNull { it.first == v }?.second ?: "Wert 0x${v.toString(16)}"
            Kind.Aperture -> when (v) {
                0xFFFDL -> "Geschlossen"
                0xFFFEL, 0xFFFFL -> "–"
                else -> "f/" + trim(v / 100.0)
            }
            Kind.Shutter -> when (v) {
                0L -> "Bulb"
                0xFFFFFFFFL -> "–"
                else -> {
                    val n = (v shr 16) and 0xFFFF
                    val d = v and 0xFFFF
                    if (n == 1L && d > 1) "1/$d" else "${trim(n / d.coerceAtLeast(1).toDouble())}″"
                }
            }
            Kind.Iso -> if ((v and 0xFFFFFFL) == 0xFFFFFFL) "ISO Auto" else "ISO ${v and 0xFFFFFFL}"
            Kind.Ev -> {
                val ev = v / 1000.0
                if (ev == 0.0) "±0 EV" else (if (ev > 0) "+" else "−") + trim(abs(ev)) + " EV"
            }
            Kind.Kelvin -> "$v K"
            Kind.Percent -> if (v < 0) "–" else "$v %"
            Kind.Number -> "$v"
            Kind.Bar -> "${v and 0xFF}"
            Kind.Millimetre -> if (v <= 0 || v == 0xFFFFFFFFL) "–" else "${trim(v / 1e6)} mm"
            Kind.FocusPosition -> "${((0xFFFF - v.coerceIn(0, 0xFFFF)) * 100.0 / 65535.0).roundToLong()} % fern"
            Kind.Scale -> if (v <= 0) "–" else "${trim(v / 1000.0)}×"
        }
    }
}
