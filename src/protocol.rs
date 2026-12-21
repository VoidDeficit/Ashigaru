//! DUML frames for DJI RS gimbals. Pure functions, no I/O.
//!
//! Derived from the protocol notes and Python code of rs4-remote (GPL-3.0). See PROTOCOL.md.
//! Everything that can be sent is a [`Command`]. Raw bytes cannot be sent from outside this module.

pub const NEUTRAL: u16 = 1024;
const STICK_SPAN: f32 = 660.0;
const DST_GIMBAL: u8 = 0x04;
const DST_CAMERA: u8 = 0xE4;

fn crc(data: &[u8], init: u16, poly: u16) -> u16 {
    data.iter().fold(init, |mut crc, b| {
        crc ^= u16::from(*b);
        for _ in 0..8 {
            crc = if crc & 1 != 0 { (crc >> 1) ^ poly } else { crc >> 1 };
        }
        crc
    })
}

fn crc8(data: &[u8]) -> u8 {
    crc(data, 0x77, 0x8C) as u8
}

fn crc16(data: &[u8]) -> u16 {
    crc(data, 0x3692, 0x8408)
}

/// The complete list of things this program can tell a gimbal to do.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Command {
    /// Virtual stick, each axis -1..=1.
    Stick {
        pan: f32,
        tilt: f32,
        roll: f32,
    },
    /// Short absolute step in degrees. The duration is fixed to [`WAYPOINT_S`].
    Waypoint {
        pan: f32,
        tilt: f32,
        roll: f32,
    },
    Center,
    Photo,
    VideoStart,
    VideoStop,
    PushMode(bool),
    /// Motors off (true) or on again. From an RS 3 Mini capture published by rs3mini-bridge (MIT).
    Sleep(bool),
    /// One of the settings captured from the Ronin app on our RS 4 Mini. Only the values listed in [`Param`].
    SetParam(Param, u8),
}

/// Gimbal settings, each written with 04/0F `key 01 value`. The gimbal confirms the value it now uses.
/// Captured on our RS 4 Mini from the Ronin app, see PROTOCOL.md.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Param {
    FollowSpeed,
    Deadband,
    /// 0 smooth, 1 responsive.
    Responsive,
}

/// Slow / low, medium, fast / high, as the app sends them.
pub const LEVELS: [u8; 3] = [0x54, 0xA8, 0xFC];

impl Param {
    pub const ALL: [Param; 3] = [Param::FollowSpeed, Param::Deadband, Param::Responsive];

    pub fn key(self) -> u8 {
        match self {
            Param::FollowSpeed => 0x41,
            Param::Deadband => 0x42,
            Param::Responsive => 0x96,
        }
    }

    pub fn from_key(key: u8) -> Option<Param> {
        Param::ALL.into_iter().find(|p| p.key() == key)
    }

    /// Only values seen in the capture. Anything else is never sent.
    pub fn allows(self, v: u8) -> bool {
        match self {
            Param::FollowSpeed | Param::Deadband => LEVELS.contains(&v),
            Param::Responsive => v <= 1,
        }
    }
}

/// Travel time of one waypoint. Never 0: that is a different mode in which moves add up.
pub const WAYPOINT_S: f32 = 1.0;

pub fn stick_value(v: f32) -> u16 {
    let v = if v.is_finite() { v.clamp(-1.0, 1.0) } else { 0.0 };
    (f32::from(NEUTRAL) + v * STICK_SPAN) as u16
}

fn tenths(deg: f32) -> [u8; 2] {
    let deg = if deg.is_finite() { deg.clamp(-180.0, 180.0) } else { 0.0 };
    ((deg * 10.0).round() as i16).to_le_bytes()
}

impl Command {
    /// Encodes the command. Push mode needs three frames, everything else one.
    pub fn encode(self, seq: &mut u16) -> Vec<Vec<u8>> {
        let mut app = |dst, cset, cid, payload: &[u8]| build(0x02, dst, next(seq), 0x40, cset, cid, payload);
        match self {
            Command::Stick { pan, tilt, roll } => {
                let mut p = Vec::with_capacity(9);
                for v in [tilt, roll, pan] {
                    p.extend(stick_value(v).to_le_bytes());
                }
                p.extend([0, 0, 2]);
                vec![build(0x00, DST_GIMBAL, next(seq), 0x00, 0x04, 0x01, &p)]
            }
            Command::Waypoint { pan, tilt, roll } => {
                let mut p = Vec::with_capacity(8);
                for v in [pan, roll, tilt] {
                    p.extend(tenths(v));
                }
                p.extend([0x05, (WAYPOINT_S * 10.0) as u8]);
                vec![app(DST_GIMBAL, 0x04, 0x14, &p)]
            }
            Command::Center => vec![app(DST_GIMBAL, 0x04, 0x4C, &[0xFE, 0x01])],
            Command::Photo => vec![app(DST_CAMERA, 0x1C, 0xA2, &[1, 0])],
            Command::VideoStart => vec![app(DST_CAMERA, 0x1C, 0xA2, &[3, 0])],
            Command::VideoStop => vec![app(DST_CAMERA, 0x1C, 0xA2, &[4, 0])],
            Command::Sleep(on) => vec![app(DST_GIMBAL, 0x04, 0x0F, &[0x23, 1, if on { 0x11 } else { 0x10 }])],
            Command::SetParam(param, v) => {
                assert!(param.allows(v), "value {v:#x} for {param:?} was never seen");
                vec![app(DST_GIMBAL, 0x04, 0x0F, &[param.key(), 1, v])]
            }
            Command::PushMode(on) => [(0x14, on), (0x15, on), (0x16, false)]
                .into_iter()
                .map(|(key, v)| app(DST_GIMBAL, 0x04, 0x0F, &[key, 1, u8::from(v)]))
                .collect(),
        }
    }
}

fn next(seq: &mut u16) -> u16 {
    *seq = seq.wrapping_add(1);
    *seq
}

/// Private on purpose, except for the simulator, which has to answer.
pub(crate) fn build(src: u8, dst: u8, seq: u16, kind: u8, cset: u8, cid: u8, payload: &[u8]) -> Vec<u8> {
    let n = 13 + payload.len();
    assert!(n < 256, "frames over 255 bytes are not verified");
    let mut f = vec![0x55, n as u8, 0x04];
    f.push(crc8(&f));
    f.extend([src, dst]);
    f.extend(seq.to_le_bytes());
    f.extend([kind, cset, cid]);
    f.extend(payload);
    f.extend(crc16(&f).to_le_bytes());
    f
}

#[derive(Debug, Clone, PartialEq)]
pub struct Frame {
    pub src: u8,
    pub kind: u8,
    pub cset: u8,
    pub cid: u8,
    pub payload: Vec<u8>,
}

pub fn parse(d: &[u8]) -> Option<Frame> {
    if d.len() < 13 || d[0] != 0x55 || frame_len(d) != d.len() || crc8(&d[..3]) != d[3] {
        return None;
    }
    let (body, tail) = d.split_at(d.len() - 2);
    (crc16(body).to_le_bytes() == tail).then(|| Frame {
        src: d[4],
        kind: d[8],
        cset: d[9],
        cid: d[10],
        payload: body[11..].to_vec(),
    })
}

fn frame_len(d: &[u8]) -> usize {
    usize::from(d[1]) | usize::from(d[2] & 3) << 8
}

/// Reassembles frames that are split over, or packed into, notifications.
#[derive(Default)]
pub struct FrameBuffer(Vec<u8>);

impl FrameBuffer {
    pub fn feed(&mut self, data: &[u8]) -> Vec<Frame> {
        self.0.extend(data);
        let mut out = Vec::new();
        loop {
            let start = self.0.iter().position(|b| *b == 0x55).unwrap_or(self.0.len());
            self.0.drain(..start);
            if self.0.len() < 4 {
                return out;
            }
            let n = frame_len(&self.0);
            if n < 13 || crc8(&self.0[..3]) != self.0[3] {
                self.0.remove(0);
                continue;
            }
            if self.0.len() < n {
                return out;
            }
            match parse(&self.0[..n]) {
                Some(f) => {
                    out.push(f);
                    self.0.drain(..n);
                }
                None => {
                    self.0.remove(0);
                }
            }
        }
    }
}

/// Degrees. Pan right, tilt up and roll right are positive.
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct Attitude {
    pub pan: f32,
    pub tilt: f32,
    pub roll: f32,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Report {
    Attitude(Attitude),
    Recording(bool),
    Asleep(bool),
    Battery(u8),
    /// Current value of a setting, from the answer to a write.
    Param(Param, u8),
    /// Answer to a command; the first payload byte is 0 on success.
    Reply {
        cset: u8,
        cid: u8,
        ok: bool,
    },
}

impl Frame {
    pub fn report(&self) -> Option<Report> {
        let p = &self.payload;
        let word = |i: usize| i32::from(i16::from_le_bytes([p[i], p[i + 1]]));
        match (self.src, self.cset, self.cid) {
            (_, 0x04, 0x05) if p.len() >= 6 => Some(Report::Attitude(Attitude {
                pan: word(4) as f32 / 10.0,
                tilt: ((1800 - word(0) + 1800).rem_euclid(3600) - 1800) as f32 / 10.0,
                roll: word(2) as f32 / 10.0,
            })),
            (DST_CAMERA, 0x1C, 0x01) if p.len() >= 25 => Some(Report::Recording(p[12] == 2)),
            // Layout of the next three known from the RS 3 Mini.
            (_, 0x04, 0x0F) if p.len() >= 4 && p[..3] == [0, 0x23, 1] => match p[3] {
                0x11 => Some(Report::Asleep(true)),
                0x10 => Some(Report::Asleep(false)),
                _ => None,
            },
            (_, 0x04, 0x0F) if self.kind & 0x80 != 0 && p.len() >= 4 && p[0] == 0 && p[2] == 1 => {
                Param::from_key(p[1]).filter(|param| param.allows(p[3])).map(|param| Report::Param(param, p[3]))
            }
            (DST_GIMBAL, 0x04, 0x27) if p.len() >= 5 => Some(Report::Asleep(p[4] & 1 != 0)),
            (_, 0x0D, 0x02) if p.len() >= 17 => p.last().filter(|v| **v <= 100).map(|v| Report::Battery(*v)),
            (_, 0x04, 0x14 | 0x4C | 0x0F) | (_, 0x1C, 0xA2) if self.kind & 0x80 != 0 && !p.is_empty() => {
                Some(Report::Reply { cset: self.cset, cid: self.cid, ok: p[0] == 0 })
            }
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Frame from a capture, as published in the rs4-remote tests.
    const STICK: [u8; 22] = [
        0x55, 0x16, 0x04, 0xfc, 0x00, 0x04, 0xf7, 0x00, 0x00, 0x04, 0x01, 0x00, 0x04, 0x00, 0x04, 0x54, 0x04, 0x00, 0x00, 0x02,
        0xc7, 0x8a,
    ];
    const KEEPALIVE: [u8; 13] = [0x55, 0x0d, 0x04, 0x33, 0x02, 0xe5, 0x2c, 0x00, 0x40, 0x00, 0x0e, 0x64, 0x9d];

    #[test]
    fn rebuilds_captured_frames() {
        assert_eq!(build(0, 4, 247, 0, 4, 1, &STICK[11..20]), STICK);
        assert_eq!(build(2, 0xE5, 0x2C, 0x40, 0, 0x0E, &[]), KEEPALIVE);
        let v = (f32::from(0x0454u16) - 1024.0) / STICK_SPAN;
        assert_eq!(Command::Stick { pan: v + 1e-4, tilt: 0.0, roll: 0.0 }.encode(&mut 246), [STICK]);
    }

    #[test]
    fn rejects_every_single_bit_error() {
        for bit in 0..STICK.len() * 8 {
            let mut bad = STICK;
            bad[bit / 8] ^= 1 << (bit % 8);
            assert_eq!(parse(&bad), None, "bit {bit}");
        }
        for n in 0..STICK.len() {
            assert_eq!(parse(&STICK[..n]), None);
        }
    }

    #[test]
    fn reassembles_split_and_joined_frames_with_garbage() {
        let stream = [&[0x55, 0xff, 0x03, 0x00, 0x12][..], &STICK, &KEEPALIVE, &[0x55], &STICK].concat();
        for chunk in 1..stream.len() {
            let mut fb = FrameBuffer::default();
            let n: usize = stream.chunks(chunk).map(|c| fb.feed(c).len()).sum();
            assert_eq!(n, 3, "chunk size {chunk}");
        }
    }

    #[test]
    fn stick_values_stay_in_range() {
        for (v, want) in [(0.0, 1024), (1.0, 1684), (-1.0, 364), (9.0, 1684), (-9.0, 364), (f32::NAN, 1024)] {
            assert_eq!(stick_value(v), want);
        }
    }

    #[test]
    fn waypoint_layout_and_nonzero_time() {
        let f = Command::Waypoint { pan: 500.0, tilt: -30.2, roll: 1.0 }.encode(&mut 0).remove(0);
        let f = parse(&f).unwrap();
        assert_eq!((f.cset, f.cid, f.kind), (0x04, 0x14, 0x40));
        assert_eq!(f.payload, [0x08, 0x07, 10, 0, 0xD2, 0xFE, 5, 10]); // 1800, 10, -302
    }

    /// Frames from an RS 3 Mini capture, as published by rs3mini-bridge.
    #[test]
    fn sleep_and_wake_match_the_capture() {
        let sleep = [0x55, 0x10, 0x04, 0x56, 0x02, 0x04, 0x1e, 0, 0x40, 0x04, 0x0f, 0x23, 0x01, 0x11, 0x50, 0x34];
        let wake = [0x55, 0x10, 0x04, 0x56, 0x02, 0x04, 0x25, 0, 0x40, 0x04, 0x0f, 0x23, 0x01, 0x10, 0x3d, 0x6f];
        assert_eq!(Command::Sleep(true).encode(&mut 0x1d), [sleep]);
        assert_eq!(Command::Sleep(false).encode(&mut 0x24), [wake]);
    }

    #[test]
    fn decodes_sleep_and_battery() {
        let report = |src, cset, cid, p: &[u8]| parse(&build(src, 2, 1, 0, cset, cid, p)).unwrap().report();
        assert_eq!(report(4, 4, 0x0F, &[0, 0x23, 1, 0x11]), Some(Report::Asleep(true)));
        assert_eq!(report(4, 4, 0x27, &[0, 0, 0, 0, 0]), Some(Report::Asleep(false)));
        assert_eq!(report(4, 4, 0x27, &[0, 0, 0, 0, 0x11]), Some(Report::Asleep(true)));
        let mut p = [0u8; 21];
        p[20] = 57;
        assert_eq!(report(4, 0x0D, 2, &p), Some(Report::Battery(57)));
        p[20] = 255;
        assert_eq!(report(4, 0x0D, 2, &p), None);
    }

    #[test]
    fn decodes_attitude() {
        let mut p = Vec::new();
        for w in [1237i16, 0, -1275] {
            p.extend(w.to_le_bytes());
        }
        let f = parse(&build(4, 2, 1, 0, 4, 5, &p)).unwrap();
        assert_eq!(f.report(), Some(Report::Attitude(Attitude { pan: -127.5, tilt: 56.3, roll: 0.0 })));
    }

    /// Guards the safety rule: only these command ids may ever leave the program.
    #[test]
    fn only_known_command_ids_are_sent() {
        let all = [
            Command::Stick { pan: 0.0, tilt: 0.0, roll: 0.0 },
            Command::Waypoint { pan: 0.0, tilt: 0.0, roll: 0.0 },
            Command::Center,
            Command::Photo,
            Command::VideoStart,
            Command::VideoStop,
            Command::PushMode(true),
            Command::PushMode(false),
            Command::Sleep(true),
            Command::Sleep(false),
        ];
        for raw in all.iter().flat_map(|c| c.encode(&mut 0)) {
            let f = parse(&raw).unwrap();
            assert!(matches!((f.cset, f.cid), (4, 0x01 | 0x14 | 0x4C | 0x0F) | (0x1C, 0xA2)));
        }
    }

    fn hex(s: &str) -> Vec<u8> {
        (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect()
    }

    /// Frames from our own capture: Ronin app sets follow speed to fast, gimbal confirms.
    #[test]
    fn follow_speed_matches_the_capture() {
        let sent = hex("5510045602048b0440040f4101fcc3d0");
        assert_eq!(Command::SetParam(Param::FollowSpeed, 0xFC).encode(&mut 0x048a), [sent]);
        let reply = parse(&hex("5511049204028b0480040f004101fc2cd7")).unwrap();
        assert_eq!(reply.report(), Some(Report::Param(Param::FollowSpeed, 0xFC)));
        assert_eq!(Command::SetParam(Param::Deadband, 0x54).encode(&mut 0)[0][11..14], [0x42, 1, 0x54]);
        assert_eq!(Command::SetParam(Param::Responsive, 1).encode(&mut 0)[0][11..14], [0x96, 1, 1]);
    }

    #[test]
    #[should_panic(expected = "never seen")]
    fn unseen_values_are_never_sent() {
        Command::SetParam(Param::FollowSpeed, 0x80).encode(&mut 0);
    }
}
