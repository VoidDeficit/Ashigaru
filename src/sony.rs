//! Settings of Sony cameras over PC Remote (protocol 3.00): which ones exist, how their values read, and the
//! property list the camera sends. Codes and value names from libgphoto2 (LGPL-2.1) and darkgrade (Apache-2.0).
//! Only what is listed in `KNOWN` can ever be changed, and only to values the camera itself offers.

use anyhow::{Result, ensure};

pub const ZOOM_OPERATION: u16 = 0xD2DD;
/// Manual focus step, int16 from -7 (near) to 7 (far). Only in MF or DMF.
pub const NEAR_FAR: u16 = 0xD2D1;
pub const FOCUS_MODE: u16 = 0x500A;
pub const ZOOM_ENABLED: u16 = 0xD25B;
pub const ZOOM_SCALE: u16 = 0xD25C;
pub const ZOOM_SETTING: u16 = 0xD25F;
/// Zoom speed levels the camera takes: its range maximum is the fastest.
pub const ZOOM_SPEED: u16 = 0xD25E;
pub const BATTERY: u16 = 0xD218;
/// Packed, the low byte is the zoom bar position: 0 at full wide, about 100 at the end of optical zoom.
pub const ZOOM_BAR: u16 = 0xD25D;
/// 0 at the far end, 0xFFFF at the near end. Some bodies do not update it.
pub const FOCUS_POSITION: u16 = 0xE043;

pub fn bar(v: i64) -> i64 {
    v & 0xFF
}

#[derive(Clone, Copy, PartialEq)]
pub enum Kind {
    Names(&'static [(i64, &'static str)]),
    Aperture,
    Shutter,
    Iso,
    Ev,
    Kelvin,
    Percent,
    Scale,
    Number,
    /// Zoom bar position, low byte.
    Bar,
    /// Focal length, millionths of a millimetre.
    Millimetre,
    /// Focus position, 0 far to 0xFFFF near, shown as percent towards far.
    FocusPosition,
}

impl Kind {
    /// Values that line up from small to large, so a slider makes sense.
    pub fn ordered(self) -> bool {
        matches!(self, Kind::Aperture | Kind::Shutter | Kind::Iso | Kind::Ev | Kind::Kelvin | Kind::Number)
    }
}

pub struct Known {
    pub code: u16,
    pub name: &'static str,
    pub group: &'static str,
    pub kind: Kind,
    /// Shown in the bar below the picture.
    pub quick: bool,
    /// May be changed from here. Everything else is only shown.
    pub change: bool,
}

const ON_OFF: &[(i64, &str)] = &[(0, "Aus"), (1, "An")];

const fn k(code: u16, name: &'static str, group: &'static str, kind: Kind, quick: bool, change: bool) -> Known {
    Known { code, name, group, kind, quick, change }
}

pub const KNOWN: &[Known] = &[
    k(0x500E, "Modus", "Belichtung", Kind::Names(&[(1, "M"), (2, "P"), (3, "A"), (4, "S")]), false, false),
    k(0x5007, "Blende", "Belichtung", Kind::Aperture, true, true),
    k(0xD20D, "Zeit", "Belichtung", Kind::Shutter, true, true),
    k(0xD21E, "ISO", "Belichtung", Kind::Iso, true, true),
    k(0x5010, "Korrektur", "Belichtung", Kind::Ev, true, true),
    k(
        0x500B,
        "Messmodus",
        "Belichtung",
        Kind::Names(&[
            (0x8001, "Multi"),
            (0x8002, "Mittenbetont"),
            (0x8003, "Ganzes Bild"),
            (0x8004, "Spot"),
            (0x8005, "Spot groß"),
            (0x8006, "Lichter"),
        ]),
        false,
        true,
    ),
    k(
        0x5005,
        "Weißabgleich",
        "Farbe",
        Kind::Names(&[
            (0x0002, "Auto"),
            (0x0004, "Tageslicht"),
            (0x8011, "Schatten"),
            (0x8010, "Bewölkt"),
            (0x0006, "Glühlampe"),
            (0x8001, "Leuchtst. warm"),
            (0x8002, "Leuchtst. kalt"),
            (0x8003, "Leuchtst. Tag"),
            (0x8004, "Leuchtst. Tageslicht"),
            (0x0007, "Blitz"),
            (0x8030, "Unterwasser"),
            (0x8012, "Farbtemperatur"),
            (0x8020, "Eigener 1"),
            (0x8021, "Eigener 2"),
            (0x8022, "Eigener 3"),
            (0x8023, "Eigener"),
        ]),
        true,
        true,
    ),
    k(0xD20F, "Farbtemperatur", "Farbe", Kind::Kelvin, false, true),
    k(
        0xD240,
        "Kreativmodus",
        "Farbe",
        Kind::Names(&[
            (1, "Standard"),
            (2, "Lebhaft"),
            (3, "Porträt"),
            (4, "Landschaft"),
            (5, "Sonnenuntergang"),
            (6, "Schwarzweiß"),
            (7, "Hell"),
            (8, "Neutral"),
            (9, "Klar"),
            (10, "Tief"),
            (11, "Nacht"),
            (12, "Herbstlaub"),
            (13, "Sepia"),
        ]),
        false,
        true,
    ),
    k(
        0xD23F,
        "Bildprofil",
        "Farbe",
        Kind::Names(&[
            (0, "Aus"),
            (1, "PP1"),
            (2, "PP2"),
            (3, "PP3"),
            (4, "PP4"),
            (5, "PP5"),
            (6, "PP6"),
            (7, "PP7"),
            (8, "PP8"),
            (9, "PP9"),
            (10, "PP10"),
            (11, "PP11"),
        ]),
        false,
        true,
    ),
    k(
        0x500A,
        "Fokus",
        "Fokus",
        Kind::Names(&[(1, "Manuell"), (2, "AF-S"), (0x8004, "AF-C"), (0x8005, "AF-A"), (0x8006, "DMF")]),
        true,
        true,
    ),
    k(
        0xD22C,
        "Fokusfeld",
        "Fokus",
        Kind::Names(&[
            (0x0001, "Breit"),
            (0x0002, "Feld"),
            (0x0003, "Mitte"),
            (0x0101, "Flex. Spot S"),
            (0x0102, "Flex. Spot M"),
            (0x0103, "Flex. Spot L"),
            (0x0104, "Erw. Flex. Spot"),
            (0x0201, "Tracking breit"),
            (0x0202, "Tracking Feld"),
            (0x0203, "Tracking Mitte"),
            (0x0204, "Tracking Spot S"),
            (0x0205, "Tracking Spot M"),
            (0x0206, "Tracking Spot L"),
            (0x0207, "Tracking erw. Spot"),
        ]),
        false,
        true,
    ),
    k(ZOOM_SETTING, "Zoomart", "Zoom", Kind::Names(&[(1, "Nur optisch"), (3, "Klarbild-Zoom"), (4, "Digitalzoom")]), true, true),
    k(ZOOM_SCALE, "Vergrößerung", "Zoom", Kind::Scale, false, false),
    k(ZOOM_ENABLED, "Zoom über PC", "Zoom", Kind::Names(&[(0, "Nicht möglich"), (1, "Möglich")]), false, false),
    k(
        0xD0DA,
        "SteadyShot Film",
        "Film",
        Kind::Names(&[(1, "Aus"), (2, "Standard"), (3, "Aktiv"), (4, "Dynamisch aktiv")]),
        false,
        true,
    ),
    k(
        0xD241,
        "Dateiformat",
        "Film",
        Kind::Names(&[(3, "AVCHD"), (8, "XAVC S 4K"), (9, "XAVC S HD"), (0x0C, "XAVC S 4K"), (0x0D, "XAVC S HD")]),
        false,
        true,
    ),
    k(
        0xD286,
        "Bildrate",
        "Film",
        Kind::Names(&[
            (1, "120p"),
            (2, "100p"),
            (3, "60p"),
            (4, "50p"),
            (5, "30p"),
            (6, "25p"),
            (7, "24p"),
            (8, "23,98p"),
            (9, "29,97p"),
            (10, "59,94p"),
            (0x17, "119,88p"),
        ]),
        false,
        true,
    ),
    k(0xD0D2, "Tonaufnahme", "Film", Kind::Names(ON_OFF), false, true),
    k(0xD0D9, "SteadyShot Foto", "Foto", Kind::Names(&[(1, "Aus"), (2, "An")]), false, true),
    k(0xD211, "Seitenverhältnis", "Foto", Kind::Names(&[(1, "3:2"), (2, "16:9"), (3, "4:3"), (4, "1:1")]), false, true),
    k(0xD203, "Bildgröße", "Foto", Kind::Names(&[(1, "L"), (2, "M"), (3, "S")]), false, true),
    k(
        0x5013,
        "Bildfolge",
        "Foto",
        Kind::Names(&[
            (0x0000_0001, "Einzelbild"),
            (0x0001_0002, "Serie hoch"),
            (0x0001_8010, "Serie hoch+"),
            (0x0001_8012, "Serie niedrig"),
            (0x0001_8015, "Serie mittel"),
            (0x0003_8003, "Selbstauslöser 5 s"),
            (0x0003_8004, "Selbstauslöser 10 s"),
            (0x0003_8005, "Selbstauslöser 2 s"),
        ]),
        false,
        true,
    ),
    k(0xD222, "Speicherziel", "Foto", Kind::Names(&[(1, "Nur PC"), (0x11, "PC und Kamera"), (0x10, "Nur Kamera")]), false, true),
    k(
        0x5004,
        "Bildqualität",
        "Foto",
        Kind::Names(&[
            (0x01, "JPEG Light"),
            (0x02, "JPEG Standard"),
            (0x03, "JPEG Fine"),
            (0x04, "JPEG Extra Fine"),
            (0x10, "RAW"),
            (0x11, "RAW+JPEG Light"),
            (0x12, "RAW+JPEG Standard"),
            (0x13, "RAW+JPEG Fine"),
            (0x14, "RAW+JPEG Extra Fine"),
            (0x31, "HEIF Light"),
            (0x32, "HEIF Standard"),
            (0x33, "HEIF Fine"),
            (0x34, "HEIF Extra Fine"),
            (0x41, "RAW+HEIF Light"),
            (0x42, "RAW+HEIF Standard"),
            (0x43, "RAW+HEIF Fine"),
            (0x44, "RAW+HEIF Extra Fine"),
        ]),
        false,
        true,
    ),
    k(
        0xD0FA,
        "Creative Look",
        "Farbe",
        Kind::Names(&[
            (0x0001, "Standard"),
            (0x0002, "Portrait"),
            (0x0003, "Neutral"),
            (0x0004, "Vivid"),
            (0x0005, "Vivid 2"),
            (0x0006, "Film"),
            (0x0007, "Instant"),
            (0x0008, "Soft highkey"),
            (0x0009, "Monochrome"),
            (0x000a, "Sepia"),
            (0x000b, "Film 2"),
            (0x000c, "Film 3"),
            (0x0101, "Custom look 1"),
            (0x0102, "Custom look 2"),
            (0x0103, "Custom look 3"),
            (0x0104, "Custom look 4"),
            (0x0105, "Custom look 5"),
            (0x0106, "Custom look 6"),
        ]),
        false,
        true,
    ),
    k(0xD253, "Dateiformat Foto", "Foto", Kind::Names(&[(0x01, "RAW"), (0x02, "RAW+JPEG"), (0x03, "JPEG")]), false, true),
    k(
        0xD252,
        "JPEG-Qualität",
        "Foto",
        Kind::Names(&[(0x01, "Extra Fine"), (0x02, "Fine"), (0x03, "Standard"), (0x04, "Light")]),
        false,
        true,
    ),
    k(
        0xD242,
        "Aufnahmeeinstellung",
        "Film",
        Kind::Names(&[
            (0x01, "60p 50M · XAVC S"),
            (0x02, "30p 50M · XAVC S"),
            (0x03, "24p 50M · XAVC S"),
            (0x04, "50p 50M · XAVC S"),
            (0x05, "25p 50M · XAVC S"),
            (0x06, "60i 24M (FX) · AVCHD"),
            (0x07, "50i 24M (FX) · AVCHD"),
            (0x08, "60i 17M (FH) · AVCHD"),
            (0x09, "50i 17M (FH) · AVCHD"),
            (0x0a, "60p 28M (PS) · AVCHD"),
            (0x0b, "50p 28M (PS) · AVCHD"),
            (0x0c, "24p 24M (FX) · AVCHD"),
            (0x0d, "25p 24M (FX) · AVCHD"),
            (0x0e, "24p 17M (FH) · AVCHD"),
            (0x0f, "25p 17M (FH) · AVCHD"),
            (0x10, "720 120p 50M · XAVC S"),
            (0x11, "720 100p 50M · XAVC S"),
            (0x12, "1080 30p 16M · MP4"),
            (0x13, "1080 25p 16M · MP4"),
            (0x14, "720 30p 6M · MP4"),
            (0x15, "720 25p 6M · MP4"),
            (0x16, "1080 60p 28M · MP4"),
            (0x17, "1080 50p 28M · MP4"),
            (0x18, "60p 25M · XAVC S HD"),
            (0x19, "50p 25M · XAVC S HD"),
            (0x1a, "30p 16M · XAVC S HD"),
            (0x1b, "25p 16M · XAVC S HD"),
            (0x1c, "1080 120p 100M · XAVC S HD"),
            (0x1d, "1080 100p 100M · XAVC S HD"),
            (0x1e, "1080 120p 60M · XAVC S HD"),
            (0x1f, "1080 100p 60M · XAVC S HD"),
            (0x20, "30p 100M · XAVC S 4K"),
            (0x21, "25p 100M · XAVC S 4K"),
            (0x22, "24p 100M · XAVC S 4K"),
            (0x23, "30p 60M · XAVC S 4K"),
            (0x24, "25p 60M · XAVC S 4K"),
            (0x25, "24p 60M · XAVC S 4K"),
            (0x26, "600M 4:2:2 10-bit"),
            (0x27, "500M 4:2:2 10-bit"),
            (0x28, "400M 4:2:0 10-bit"),
            (0x29, "300M 4:2:2 10-bit"),
            (0x2a, "280M 4:2:2 10-bit"),
            (0x2b, "250M 4:2:2 10-bit"),
            (0x2c, "240M 4:2:2 10-bit"),
            (0x2d, "222M 4:2:2 10-bit"),
            (0x2e, "200M 4:2:2 10-bit"),
            (0x2f, "200M 4:2:0 10-bit"),
            (0x30, "200M 4:2:0 8-bit"),
            (0x31, "185M 4:2:2 10-bit"),
            (0x32, "150M 4:2:0 10-bit"),
            (0x33, "150M 4:2:0 8-bit"),
            (0x34, "140M 4:2:2 10-bit"),
            (0x35, "111M 4:2:2 10-bit"),
            (0x36, "100M 4:2:2 10-bit"),
            (0x37, "100M 4:2:0 10-bit"),
            (0x38, "100M 4:2:0 8-bit"),
            (0x39, "93M 4:2:2 10-bit"),
            (0x3a, "89M 4:2:2 10-bit"),
            (0x3b, "75M 4:2:0 10-bit"),
            (0x3c, "60M 4:2:0 8-bit"),
            (0x3d, "50M 4:2:2 10-bit"),
            (0x3e, "50M 4:2:0 10-bit"),
            (0x3f, "50M 4:2:0 8-bit"),
            (0x40, "45M 4:2:0 10-bit"),
            (0x41, "30M 4:2:0 10-bit"),
            (0x42, "25M 4:2:0 8-bit"),
            (0x43, "16M 4:2:0 8-bit"),
            (0x44, "520M 4:2:2 10-bit"),
            (0x45, "260M 4:2:2 10-bit"),
        ]),
        false,
        true,
    ),
    k(0xD157, "Gesichts-/Augenerkennung", "Fokus", Kind::Names(&[(0x01, "Off"), (0x02, "On")]), false, true),
    k(
        0xD158,
        "Erkennungsziel",
        "Fokus",
        Kind::Names(&[
            (0x01, "Person"),
            (0x02, "Animal + Bird"),
            (0x03, "Animal"),
            (0x04, "Bird"),
            (0x05, "Insect"),
            (0x06, "Car/Train"),
            (0x07, "Plane"),
            (0xffff, "Auto"),
        ]),
        false,
        true,
    ),
    k(0xD159, "Auge rechts/links", "Fokus", Kind::Names(&[(0x01, "Auto"), (0x02, "Right Eye"), (0x03, "Left Eye")]), false, true),
    k(0xD1AF, "Vor-AF", "Fokus", Kind::Names(&[(0x01, "Off"), (0x02, "On")]), false, true),
    k(
        0xD288,
        "RAW-Typ",
        "Foto",
        Kind::Names(&[
            (0x01, "Compressed"),
            (0x02, "Lossless (L)"),
            (0x03, "Lossless (M)"),
            (0x04, "Lossless (S)"),
            (0x05, "Uncompressed"),
            (0x06, "Lossless"),
        ]),
        false,
        true,
    ),
    k(0xD0DB, "Lautlos", "Foto", Kind::Names(&[(0x01, "Off"), (0x02, "On")]), false, true),
    k(0xD0DF, "Verschlusstyp", "Foto", Kind::Names(&[(0x01, "Auto"), (0x02, "Mechanical"), (0x03, "Electronic")]), false, true),
    k(0xD1B8, "Gesichtsrahmen", "Fokus", Kind::Names(&[(0x01, "OFF"), (0x02, "ON")]), false, true),
    k(0xD01C, "ISO-Steuerung", "Belichtung", Kind::Names(&[(1, "Auto"), (2, "Manual")]), false, true),
    k(
        0x500C,
        "Blitzmodus",
        "Foto",
        Kind::Names(&[(0x0001, "Auto"), (0x0002, "Off"), (0x0003, "Fill"), (0x8001, "Slow sync"), (0x8003, "Rear sync")]),
        false,
        true,
    ),
    k(0xD26A, "Livebild-Qualität", "Kamera", Kind::Names(&[(0x01, "LOW"), (0x02, "HIGH")]), false, true),
    k(0xD268, "Größe für PC", "Foto", Kind::Names(&[(0x01, "ORIGINAL"), (0x02, "REDUCED")]), false, true),
    k(0xE050, "Tonpegel", "Film", Kind::Number, false, true),
    k(
        0xD201,
        "DRO/Auto HDR",
        "Farbe",
        Kind::Names(&[
            (0x01, "Aus"),
            (0x02, "DRO"),
            (0x10, "DRO+"),
            (0x11, "DRO Stufe 1"),
            (0x12, "DRO Stufe 2"),
            (0x13, "DRO Stufe 3"),
            (0x14, "DRO Stufe 4"),
            (0x15, "DRO Stufe 5"),
            (0x1F, "DRO Auto"),
            (0x20, "HDR Auto"),
            (0x21, "HDR 1 EV"),
            (0x22, "HDR 2 EV"),
            (0x23, "HDR 3 EV"),
            (0x24, "HDR 4 EV"),
            (0x25, "HDR 5 EV"),
            (0x26, "HDR 6 EV"),
        ]),
        false,
        true,
    ),
    k(0xD21B, "Bildeffekt", "Farbe", Kind::Number, false, true),
    k(0xD200, "Blitzkorrektur", "Foto", Kind::Ev, false, true),
    k(0xD263, "Rote-Augen-Reduzierung", "Foto", Kind::Number, false, true),
    k(0xD219, "Sensorausschnitt", "Foto", Kind::Names(&[(1, "Aus"), (2, "An")]), false, true),
    k(0xD269, "Format für PC", "Foto", Kind::Number, false, true),
    k(0xD255, "AF-Verfolgungsempfindlichkeit", "Fokus", Kind::Number, false, true),
    k(0xD231, "Einstellungseffekt im Livebild", "Kamera", Kind::Names(&[(1, "An"), (2, "Aus")]), false, true),
    k(0xD267, "Livebild-Bereich", "Kamera", Kind::Number, false, true),
    k(ZOOM_BAR, "Zoomstellung", "Zoom", Kind::Bar, false, false),
    k(0xD214, "Brennweite", "Zoom", Kind::Millimetre, false, false),
    k(FOCUS_POSITION, "Fokusposition", "Fokus", Kind::FocusPosition, false, false),
    k(0xD213, "Fokus gefunden", "Fokus", Kind::Number, false, false),
    k(0xD21D, "Filmaufnahme", "Kamera", Kind::Names(&[(0, "Aus"), (1, "Läuft")]), false, false),
    k(0xD251, "Überhitzung", "Kamera", Kind::Number, false, false),
    k(0xD249, "Fotos frei (Karte)", "Kamera", Kind::Number, false, false),
    k(0xD24A, "Filmzeit frei (Karte)", "Kamera", Kind::Number, false, false),
    k(BATTERY, "Akku", "Kamera", Kind::Percent, false, false),
];

pub fn known(code: u16) -> Option<&'static Known> {
    KNOWN.iter().find(|k| k.code == code)
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct Prop {
    pub code: u16,
    pub typ: u16,
    /// 1: can be set to a value, 0: can only be stepped up or down.
    pub getset: u8,
    /// 1: in use, 0: not now, 2: shown only.
    pub enabled: u8,
    pub value: i64,
    /// Values the camera accepts now. Empty for ranges.
    pub choices: Vec<i64>,
    pub range: Option<(i64, i64, i64)>,
}

impl Prop {
    pub fn settable(&self) -> bool {
        self.enabled == 1 && known(self.code).is_some_and(|k| k.change)
    }

    /// Can be set to `v` right now: listed by us, offered by the camera.
    pub fn accepts(&self, v: i64) -> bool {
        self.settable()
            && self.getset == 1
            && match self.range {
                Some((low, high, step)) => (low..=high).contains(&v) && (step <= 0 || (v - low) % step == 0),
                None => self.choices.contains(&v),
            }
    }
}

/// Bytes of an integer of PTP type 1 (i8) to 8 (u64).
fn size(typ: u16) -> Option<usize> {
    (1..=8).contains(&typ).then(|| 1 << ((typ - 1) / 2))
}

pub fn encode(typ: u16, v: i64) -> Option<Vec<u8>> {
    Some(v.to_le_bytes()[..size(typ)?].to_vec())
}

struct Reader<'a> {
    d: &'a [u8],
    at: usize,
}

impl Reader<'_> {
    fn take(&mut self, n: usize) -> Result<&[u8]> {
        ensure!(self.d.len() - self.at >= n, "Einstellungsliste endet zu früh");
        self.at += n;
        Ok(&self.d[self.at - n..self.at])
    }

    fn u8(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }

    fn u16(&mut self) -> Result<u16> {
        Ok(u16::from_le_bytes(self.take(2)?.try_into()?))
    }

    fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes(self.take(4)?.try_into()?))
    }

    /// One value. Integers come back as such, strings and arrays are skipped.
    fn value(&mut self, typ: u16) -> Result<Option<i64>> {
        if let Some(n) = size(typ) {
            let b = self.take(n)?;
            let mut raw = [0; 8];
            raw[..n].copy_from_slice(b);
            let u = u64::from_le_bytes(raw);
            let shift = 64 - 8 * n as u32;
            // Odd types are signed.
            return Ok(Some(if typ % 2 == 1 { ((u << shift) as i64) >> shift } else { u as i64 }));
        }
        match typ {
            0xFFFF => {
                let n = self.u8()? as usize;
                self.take(2 * n)?;
            }
            t if t & 0x4000 != 0 && size(t & 0xFF).is_some() => {
                let n = self.u32()? as usize;
                self.take(n.saturating_mul(size(t & 0xFF).unwrap_or(1)))?;
            }
            t => anyhow::bail!("Unbekannter Datentyp {t:04x}"),
        }
        Ok(None)
    }
}

/// Reads the answer to 0x9209 (GetAllExtDevicePropInfo). The first one holds all settings, later ones only changes.
pub fn parse(d: &[u8]) -> Result<Vec<Prop>> {
    let mut r = Reader { d, at: 0 };
    let count = r.u32()?;
    r.take(4)?;
    let mut out = Vec::new();
    for _ in 0..count.min(4096) {
        let (code, typ) = (r.u16()?, r.u16()?);
        let (getset, enabled) = (r.u8()?, r.u8()?);
        r.value(typ)?;
        let value = r.value(typ)?;
        let mut p = Prop { code, typ, getset, enabled, value: value.unwrap_or(0), ..Prop::default() };
        match r.u8()? {
            1 => {
                let [low, high, step] = [r.value(typ)?, r.value(typ)?, r.value(typ)?];
                if let (Some(low), Some(high), Some(step)) = (low, high, step) {
                    p.range = Some((low, high, step));
                }
            }
            2 => {
                // All values the body knows, then the ones it accepts right now.
                for list in 0..2 {
                    let n = r.u16()?;
                    let mut values = Vec::new();
                    for _ in 0..n {
                        values.extend(r.value(typ)?);
                    }
                    if list == 1 || p.choices.is_empty() {
                        p.choices = values;
                    }
                }
            }
            _ => {}
        }
        if value.is_some() {
            out.push(p);
        }
    }
    Ok(out)
}

fn trim(v: f64) -> String {
    let s = format!("{v:.1}");
    s.strip_suffix(".0").unwrap_or(&s).replace('.', ",")
}

pub fn show(code: u16, v: i64) -> String {
    let Some(known) = known(code) else { return format!("{v} ({v:#x})") };
    match known.kind {
        Kind::Names(names) => names.iter().find(|(n, _)| *n == v).map_or(format!("Wert {v:#x}"), |(_, s)| (*s).into()),
        Kind::Aperture => match v {
            0xFFFD => "Geschlossen".into(),
            0xFFFE | 0xFFFF => "–".into(),
            v => format!("f/{}", trim(v as f64 / 100.0)),
        },
        Kind::Shutter => match v {
            0 => "Bulb".into(),
            0xFFFF_FFFF => "–".into(),
            v => {
                let (n, d) = ((v >> 16) & 0xFFFF, v & 0xFFFF);
                if n == 1 && d > 1 { format!("1/{d}") } else { format!("{}″", trim(n as f64 / d.max(1) as f64)) }
            }
        },
        Kind::Iso => match v & 0xFF_FFFF {
            0xFF_FFFF => "ISO Auto".into(),
            iso => format!("ISO {iso}"),
        },
        Kind::Ev => {
            let ev = v as f64 / 1000.0;
            if ev == 0.0 { "±0 EV".into() } else { format!("{}{} EV", if ev > 0.0 { "+" } else { "−" }, trim(ev.abs())) }
        }
        Kind::Kelvin => format!("{v} K"),
        Kind::Percent => {
            if v < 0 {
                "–".into()
            } else {
                format!("{v} %")
            }
        }
        Kind::Number => format!("{v}"),
        Kind::Bar => format!("{}", bar(v)),
        Kind::Millimetre => {
            if v <= 0 || v == 0xFFFF_FFFF {
                "–".into()
            } else {
                format!("{} mm", trim(v as f64 / 1e6))
            }
        }
        Kind::FocusPosition => format!("{:.0} % fern", (0xFFFF - v.clamp(0, 0xFFFF)) as f64 * 100.0 / 65535.0),
        Kind::Scale => {
            if v <= 0 {
                "–".into()
            } else {
                format!("{}×", trim(v as f64 / 1000.0))
            }
        }
    }
}

#[cfg(test)]
pub mod tests {
    use super::*;

    /// Builds a property list in the camera's layout.
    pub fn dump(props: &[(u16, u16, u8, i64, &[i64])]) -> Vec<u8> {
        let mut d = (props.len() as u32).to_le_bytes().to_vec();
        d.extend([0; 4]);
        for &(code, typ, getset, value, choices) in props {
            let n = size(typ).unwrap();
            let v = |v: i64| v.to_le_bytes()[..n].to_vec();
            d.extend(code.to_le_bytes());
            d.extend(typ.to_le_bytes());
            d.extend([getset, 1]);
            d.extend(v(value));
            d.extend(v(value));
            d.push(2);
            for _ in 0..2 {
                d.extend((choices.len() as u16).to_le_bytes());
                choices.iter().for_each(|c| d.extend(v(*c)));
            }
        }
        d
    }

    #[test]
    fn reads_the_list_and_skips_strings() {
        let mut d = dump(&[(0x5007, 4, 1, 400, &[280, 400, 560]), (0x5010, 3, 1, -700, &[-700, 0, 700])]);
        // A string property in between, as real bodies send them
        d[0] = 3;
        d.extend([0x01, 0xD2, 0xFF, 0xFF, 1, 1, 0, 2, b'a', 0, b'b', 0, 0]);
        let props = parse(&d).unwrap();
        assert_eq!(props.len(), 2);
        assert_eq!((props[0].value, &props[0].choices[..]), (400, &[280, 400, 560][..]));
        assert_eq!(props[1].value, -700);
        assert!(props[0].accepts(560) && !props[0].accepts(500));
        assert!(parse(&d[..d.len() - 5]).is_err());
    }

    #[test]
    fn values_read_like_on_the_camera() {
        assert_eq!(show(0x5007, 560), "f/5,6");
        assert_eq!(show(0xD20D, 1 << 16 | 125), "1/125");
        assert_eq!(show(0xD20D, 25 << 16 | 10), "2,5″");
        assert_eq!(show(0xD21E, 0x00FF_FFFF), "ISO Auto");
        assert_eq!(show(0xD21E, 800), "ISO 800");
        assert_eq!(show(0x5010, -700), "−0,7 EV");
        assert_eq!(show(ZOOM_SETTING, 4), "Digitalzoom");
        assert_eq!(show(ZOOM_SCALE, 2000), "2×");
        assert_eq!(show(0x5005, 0x1234), "Wert 0x1234");
        assert_eq!(show(0xD999, 16), "16 (0x10)");
    }

    #[test]
    fn only_listed_settings_are_changed() {
        let p = |code, enabled| Prop { code, typ: 2, getset: 1, enabled, choices: vec![1, 2], ..Prop::default() };
        assert!(p(0xD0DA, 1).accepts(2));
        assert!(!p(0xD0DA, 0).accepts(2), "camera says not now");
        assert!(!p(0xD25A, 1).accepts(1), "priority between PC and camera");
        assert!(!p(0xD2CA, 1).accepts(1), "formats the card");
        assert!(!p(0x500E, 1).accepts(1), "mode dial");
        assert!(!Prop { code: 0xD999, enabled: 1, getset: 1, choices: vec![1], ..Prop::default() }.accepts(1), "unknown code");
        // Buttons, USB power, PC priority, formatting: never changed from here
        let never = [0xD25A, 0xD150, 0xD223, 0xD2CA, 0xD2E2, 0xD2C1, 0xD2C2, 0xD2C8, 0xD2E6, 0xD2C7];
        assert!(KNOWN.iter().all(|k| !never.contains(&k.code)));
        let mut codes: Vec<_> = KNOWN.iter().map(|k| k.code).collect();
        codes.sort();
        codes.dedup();
        assert_eq!(codes.len(), KNOWN.len(), "listed twice");
    }
}
