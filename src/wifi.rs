//! Live picture of Sony cameras over Wi-Fi: PTP/IP on TCP port 15740 with Sony's "SDIO" extension, the way the camera
//! talks to Sony's own remote program. Protocol knowledge from alpha-wifi-liveview (MIT) and libgphoto2.
//! Opens a session, fetches live pictures and settings, changes settings listed in `sony::KNOWN` and drives the zoom.
//! It has no way to take pictures, record, delete or format.

use crate::sony::{self, Prop};
use anyhow::{Context as _, Result, bail, ensure};
use std::{
    io::{ErrorKind, Read, Write},
    net::{IpAddr, Ipv4Addr, Shutdown, SocketAddr, TcpStream, UdpSocket},
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

pub const PORT: u16 = 15740;
/// Shown on the camera when it asks whether to allow the connection.
const NAME: &str = "Ashigaru";
/// Time for the user to press OK on the camera.
const PAIRING: Duration = Duration::from_secs(90);
const REPLY: Duration = Duration::from_secs(8);
const LIVE_VIEW: u32 = 0xFFFF_C002;
const OK: u16 = 0x2001;

#[derive(Clone, Copy)]
enum Op {
    DeviceInfo,
    OpenSession,
    CloseSession,
    Connect(u32),
    ExtendedInfo,
    Picture,
    Settings,
    Set(u16),
    Control(u16),
}

impl Op {
    fn encode(self) -> (u16, Vec<u32>) {
        match self {
            Op::DeviceInfo => (0x1001, vec![]),
            Op::OpenSession => (0x1002, vec![1]),
            Op::CloseSession => (0x1003, vec![]),
            Op::Connect(phase) => (0x9201, vec![phase, 0, 0]),
            Op::ExtendedInfo => (0x9202, vec![0x12C]),
            Op::Picture => (0x1009, vec![LIVE_VIEW]),
            Op::Settings => (0x9209, vec![]),
            // The 1 means "enable". Sony wants it with every change.
            Op::Set(code) => (0x9205, vec![code.into(), 1]),
            Op::Control(code) => (0x9207, vec![code.into(), 1]),
        }
    }
}

pub struct Session<'a> {
    command: TcpStream,
    event: TcpStream,
    transaction: u32,
    running: &'a dyn Fn() -> bool,
}

impl<'a> Session<'a> {
    /// `id` is what the camera remembers after pairing, so it has to stay the same.
    pub fn open(address: SocketAddr, id: [u8; 16], running: &'a dyn Fn() -> bool) -> Result<Self> {
        let mut command = dial(address)?;
        let mut hello = id.to_vec();
        hello.extend(NAME.encode_utf16().chain([0]).flat_map(u16::to_le_bytes));
        hello.extend(0x0001_0000u32.to_le_bytes());
        send(&mut command, 1, &hello)?;
        let (kind, body) = receive(&mut command, PAIRING, running)
            .context("Die Kamera hat nicht zugestimmt. Wähle an der Kamera „Kopplung“ und bestätige mit OK")?;
        ensure!(kind == 2 && body.len() >= 4, "Die Kamera lehnt ab. Wähle an der Kamera „Kopplung“ und versuche es erneut.");

        let mut event = dial(address)?;
        send(&mut event, 3, &body[..4])?;
        ensure!(receive(&mut event, REPLY, running)?.0 == 4, "Die Kamera lehnt den zweiten Kanal ab.");
        let mut answers = event.try_clone()?;
        // The camera checks now and then whether we are still here. Ends when the socket is shut down.
        thread::spawn(move || {
            while let Ok((kind, _)) = receive(&mut answers, Duration::MAX, &|| true) {
                if kind == 13 && send(&mut answers, 14, &[]).is_err() {
                    break;
                }
            }
        });

        let mut s = Session { command, event, transaction: 0, running };
        for op in [Op::DeviceInfo, Op::OpenSession, Op::Connect(1), Op::Connect(2)] {
            s.expect(op)?;
        }
        let end = Instant::now() + REPLY;
        while !matches!(s.run(Op::ExtendedInfo, None)?, (OK, data) if !data.is_empty()) {
            ensure!(Instant::now() < end, "Die Kamera gibt die Fernbedienung nicht frei.");
            thread::sleep(Duration::from_millis(200));
        }
        s.expect(Op::Connect(3))?;
        Ok(s)
    }

    /// The next picture as JPEG, or None if the camera has none ready yet.
    pub fn picture(&mut self) -> Result<Option<Vec<u8>>> {
        match self.run(Op::Picture, None)? {
            (OK, data) => Ok(cut(&data).map(<[u8]>::to_vec)),
            (0x200F | 0xA009, _) => Ok(None), // too fast, or live view still starting
            (code, _) => bail!("Livebild abgelehnt (Code {code:04x})."),
        }
    }

    /// Settings that changed since the last call. The first call returns all of them.
    pub fn settings(&mut self) -> Result<Vec<Prop>> {
        match self.run(Op::Settings, None)? {
            (OK, data) => sony::parse(&data),
            _ => Ok(Vec::new()),
        }
    }

    /// Changes a setting. The caller has checked it with [`Prop::accepts`].
    pub fn set(&mut self, prop: &Prop, value: i64) -> Result<()> {
        ensure!(prop.accepts(value), "Wert wird nicht angeboten");
        let data = sony::encode(prop.typ, value).context("Unbekannter Datentyp")?;
        self.check(Op::Set(prop.code), Some(&data))
    }

    /// One step up or down, for settings the camera only lets step.
    pub fn step(&mut self, prop: &Prop, up: bool) -> Result<()> {
        ensure!(prop.settable() && prop.getset == 0, "Lässt sich nicht schrittweise ändern");
        self.check(Op::Control(prop.code), Some(&[if up { 1 } else { 0xFF }]))
    }

    /// Zooms in (positive), out (negative) or stops (0). The size is the speed level. Keeps going until told to stop.
    pub fn zoom(&mut self, level: i8) -> Result<()> {
        ensure!(level.unsigned_abs() <= 8, "Zoomstufe zu groß");
        self.check(Op::Control(sony::ZOOM_OPERATION), Some(&level.to_le_bytes()))
    }

    /// Moves the focus by a step: negative nearer, positive further. Needs manual focus on the camera.
    pub fn focus(&mut self, step: i16) -> Result<()> {
        ensure!(step != 0 && step.abs() <= 7, "Fokusschritt außerhalb von −7 bis 7");
        self.check(Op::Control(sony::NEAR_FAR), Some(&step.to_le_bytes()))
    }

    fn check(&mut self, op: Op, out: Option<&[u8]>) -> Result<()> {
        let (code, _) = self.run(op, out)?;
        ensure!(code == OK, "Die Kamera lehnt ab (Code {code:04x}).");
        Ok(())
    }

    fn expect(&mut self, op: Op) -> Result<()> {
        let (code, _) = self.run(op, None)?;
        ensure!(code == OK, "Die Kamera lehnt Schritt {:04x} ab (Code {code:04x}).", op.encode().0);
        Ok(())
    }

    fn run(&mut self, op: Op, out: Option<&[u8]>) -> Result<(u16, Vec<u8>)> {
        self.transaction += 1;
        let (code, params) = op.encode();
        // Data phase: 1 none or to us, 2 to the camera.
        let mut request = if out.is_some() { 2u32 } else { 1 }.to_le_bytes().to_vec();
        request.extend(code.to_le_bytes());
        request.extend(self.transaction.to_le_bytes());
        request.extend(params.into_iter().flat_map(u32::to_le_bytes));
        send(&mut self.command, 6, &request)?;
        if let Some(out) = out {
            let id = self.transaction.to_le_bytes();
            send(&mut self.command, 9, &[&id[..], &(out.len() as u64).to_le_bytes()].concat())?;
            send(&mut self.command, 12, &[&id[..], out].concat())?;
        }
        let mut data = Vec::new();
        loop {
            let (kind, body) = receive(&mut self.command, REPLY, self.running)?;
            match kind {
                10 | 12 if body.len() >= 4 => {
                    data.extend_from_slice(&body[4..]);
                    ensure!(data.len() <= LARGEST, "Unerwartet große Antwort der Kamera.");
                }
                7 if body.len() >= 2 => return Ok((u16::from_le_bytes([body[0], body[1]]), data)),
                _ => {}
            }
        }
    }
}

impl Drop for Session<'_> {
    fn drop(&mut self) {
        let (code, _) = Op::CloseSession.encode();
        let mut request = 1u32.to_le_bytes().to_vec();
        request.extend(code.to_le_bytes());
        request.extend((self.transaction + 1).to_le_bytes());
        send(&mut self.command, 6, &request).ok();
        self.event.shutdown(Shutdown::Both).ok();
    }
}

const LARGEST: usize = 32 << 20;

fn dial(address: SocketAddr) -> Result<TcpStream> {
    let s = TcpStream::connect_timeout(&address, Duration::from_secs(4))
        .with_context(|| format!("Keine Kamera unter {} erreichbar", address.ip()))?;
    s.set_nodelay(true)?;
    s.set_read_timeout(Some(Duration::from_millis(100)))?;
    s.set_write_timeout(Some(Duration::from_secs(2)))?;
    Ok(s)
}

fn send(s: &mut TcpStream, kind: u32, body: &[u8]) -> Result<()> {
    let mut packet = (body.len() as u32 + 8).to_le_bytes().to_vec();
    packet.extend(kind.to_le_bytes());
    packet.extend(body);
    s.write_all(&packet).context("Verbindung zur Kamera verloren")
}

/// Reads one packet. Wakes up often enough to notice when the user has given up.
fn receive(s: &mut TcpStream, patience: Duration, running: &dyn Fn() -> bool) -> Result<(u32, Vec<u8>)> {
    let start = Instant::now();
    let mut fill = |buf: &mut [u8]| -> Result<()> {
        let mut done = 0;
        while done < buf.len() {
            match s.read(&mut buf[done..]) {
                Ok(0) => bail!("Die Kamera hat die Verbindung beendet."),
                Ok(n) => done += n,
                Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut | ErrorKind::Interrupted) => {}
                Err(e) => return Err(e).context("Verbindung zur Kamera verloren"),
            }
            ensure!(running(), "Abgebrochen.");
            ensure!(done == buf.len() || start.elapsed() < patience, "Die Kamera antwortet nicht.");
        }
        Ok(())
    };
    let mut head = [0; 8];
    fill(&mut head)?;
    let [length, kind] = [0, 4].map(|i| u32::from_le_bytes([head[i], head[i + 1], head[i + 2], head[i + 3]]));
    ensure!((8..=LARGEST).contains(&(length as usize)), "Unverständliche Antwort der Kamera.");
    let mut body = vec![0; length as usize - 8];
    fill(&mut body)?;
    Ok((kind, body))
}

/// A live picture starts with the position and the size of the JPEG inside.
fn cut(data: &[u8]) -> Option<&[u8]> {
    let word = |i: usize| Some(u32::from_le_bytes(data.get(i..i + 4)?.try_into().ok()?) as usize);
    let (at, size) = (word(0)?, word(4)?);
    data.get(at..at.checked_add(size)?).filter(|d| d.starts_with(&[0xFF, 0xD8]))
}

/// Looks for the camera port in the local home network (at most 254 addresses). Runs only when the user asks for it.
pub fn search() -> Result<Vec<Ipv4Addr>> {
    // Connecting a UDP socket sends nothing. It only tells which of our addresses leads out.
    let socket = UdpSocket::bind("0.0.0.0:0")?;
    socket.connect("192.0.2.1:9").context("Kein Netzwerk")?;
    let IpAddr::V4(own) = socket.local_addr()?.ip() else { bail!("Kein IPv4-Netz") };
    ensure!(own.is_private(), "Das aktive Netz ist kein Heimnetz. Gib die Adresse der Kamera ein.");
    let [a, b, c, me] = own.octets();
    let (tx, rx) = mpsc::channel();
    for part in 0..64u8 {
        let tx = tx.clone();
        thread::spawn(move || {
            for d in (1..=254u8).filter(|d| d % 64 == part && *d != me) {
                let ip = Ipv4Addr::new(a, b, c, d);
                if TcpStream::connect_timeout(&(ip, PORT).into(), Duration::from_millis(700)).is_ok() {
                    tx.send(ip).ok();
                }
            }
        });
    }
    drop(tx);
    let mut found: Vec<_> = rx.iter().collect();
    found.sort();
    Ok(found)
}

#[cfg(test)]
pub mod tests {
    use super::*;
    use std::net::TcpListener;

    /// Operation, its parameters and the data sent along.
    type Log = Vec<(u16, Vec<u8>, Vec<u8>)>;

    /// Plays the camera on this computer. Returns its address and, at the end, the operations it was asked for.
    pub fn fake_camera(accept: bool) -> (SocketAddr, mpsc::Receiver<Log>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (tx, rx) = mpsc::channel();
        thread::spawn(move || {
            let always = || true;
            let wait = Duration::from_secs(5);
            let mut log = Vec::new();
            let (mut command, _) = listener.accept().unwrap();
            let (kind, hello) = receive(&mut command, wait, &always).unwrap();
            assert_eq!((kind, &hello[..16]), (1, &[7; 16][..]));
            assert_eq!(&hello[16..20], b"A\0s\0");
            if !accept {
                send(&mut command, 5, &1u32.to_le_bytes()).unwrap();
                return;
            }
            send(&mut command, 2, &[9, 0, 0, 0, 1, 2, 3]).unwrap();
            let (mut event, _) = listener.accept().unwrap();
            assert_eq!(receive(&mut event, wait, &always).unwrap(), (3, vec![9, 0, 0, 0]));
            send(&mut event, 4, &[]).unwrap();
            send(&mut event, 13, &[]).unwrap();
            assert_eq!(receive(&mut event, wait, &always).unwrap().0, 14);
            let mut pictures = 0;
            while let Ok((6, r)) = receive(&mut command, wait, &always) {
                let op = u16::from_le_bytes([r[4], r[5]]);
                let id = &r[6..10];
                let mut out = Vec::new();
                if r[0] == 2 {
                    assert_eq!(receive(&mut command, wait, &always).unwrap().0, 9);
                    let (kind, body) = receive(&mut command, wait, &always).unwrap();
                    assert_eq!((kind, &body[..4]), (12, id));
                    out = body[4..].to_vec();
                }
                log.push((op, r[10..].to_vec(), out));
                let mut code = OK;
                if op == 0x9209 {
                    let dump = sony::tests::dump(&[
                        (0x5007, 4, 1, 400, &[280, 400, 560]),
                        (sony::ZOOM_SETTING, 2, 1, 1, &[1, 3, 4]),
                        (sony::ZOOM_BAR, 6, 0, 30, &[]),
                        (sony::FOCUS_POSITION, 4, 0, 30000, &[]),
                        (0xD21E, 6, 1, 800, &[100, 200, 400, 800, 1600]),
                        (sony::FOCUS_MODE, 4, 1, 1, &[1, 2]),
                    ]);
                    send(&mut command, 12, &[id, &dump].concat()).unwrap();
                } else if op == 0x9202 {
                    send(&mut command, 12, &[id, &[1, 2]].concat()).unwrap();
                } else if op == 0x1009 {
                    pictures += 1;
                    if pictures == 1 {
                        code = 0xA009;
                    } else {
                        let jpeg = include_bytes!("../assets/test.jpg");
                        let blob =
                            [&12u32.to_le_bytes()[..], &(jpeg.len() as u32).to_le_bytes(), &[0; 4], jpeg, &[0; 3]].concat();
                        let (first, second) = blob.split_at(50);
                        send(&mut command, 9, &[id, &(blob.len() as u64).to_le_bytes()].concat()).unwrap();
                        send(&mut command, 10, &[id, first].concat()).unwrap();
                        send(&mut command, 12, &[id, second].concat()).unwrap();
                    }
                }
                if op == 0x1003 || send(&mut command, 7, &[&code.to_le_bytes(), id].concat()).is_err() {
                    break;
                }
            }
            tx.send(log).unwrap();
        });
        (address, rx)
    }

    #[test]
    fn fetches_pictures_and_nothing_else() {
        let (address, log) = fake_camera(true);
        let mut s = Session::open(address, [7; 16], &|| true).unwrap();
        assert!(s.picture().unwrap().is_none());
        assert_eq!(s.picture().unwrap().unwrap(), include_bytes!("../assets/test.jpg"));
        drop(s);
        let log = log.recv_timeout(Duration::from_secs(5)).unwrap();
        let ops: Vec<_> = log.iter().map(|(op, ..)| *op).collect();
        assert_eq!(ops, [0x1001, 0x1002, 0x9201, 0x9201, 0x9202, 0x9201, 0x1009, 0x1009, 0x1003]);
        assert_eq!(log[7].1, LIVE_VIEW.to_le_bytes());
    }

    #[test]
    fn changes_only_offered_values_and_zooms() {
        let (address, log) = fake_camera(true);
        let mut s = Session::open(address, [7; 16], &|| true).unwrap();
        let props = s.settings().unwrap();
        let aperture = props.iter().find(|p| p.code == 0x5007).unwrap();
        assert!(s.set(aperture, 500).is_err());
        s.set(aperture, 560).unwrap();
        s.zoom(1).unwrap();
        assert!(s.zoom(9).is_err());
        s.focus(-3).unwrap();
        assert!(s.focus(8).is_err());
        s.zoom(0).unwrap();
        drop(s);
        let log = log.recv_timeout(Duration::from_secs(5)).unwrap();
        let writes: Vec<_> = log.iter().filter(|(op, ..)| matches!(op, 0x9205 | 0x9207)).cloned().collect();
        assert_eq!(
            writes,
            [
                (0x9205, [&0x5007u32.to_le_bytes()[..], &1u32.to_le_bytes()].concat(), 560u16.to_le_bytes().to_vec()),
                (0x9207, [&0xD2DDu32.to_le_bytes()[..], &1u32.to_le_bytes()].concat(), vec![1]),
                (0x9207, [&0xD2D1u32.to_le_bytes()[..], &1u32.to_le_bytes()].concat(), (-3i16).to_le_bytes().to_vec()),
                (0x9207, [&0xD2DDu32.to_le_bytes()[..], &1u32.to_le_bytes()].concat(), vec![0]),
            ]
        );
    }

    #[test]
    fn refusal_explains_pairing() {
        let (address, _log) = fake_camera(false);
        let e = Session::open(address, [7; 16], &|| true).err().unwrap();
        assert!(e.to_string().contains("Kopplung"), "{e}");
    }

    #[test]
    fn giving_up_does_not_wait_for_the_camera() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap(); // accepts, but never answers
        let start = Instant::now();
        let running = || start.elapsed() < Duration::from_millis(150);
        assert!(Session::open(listener.local_addr().unwrap(), [7; 16], &running).is_err());
        assert!(start.elapsed() < Duration::from_millis(900));
    }

    #[test]
    fn broken_pictures_are_ignored() {
        assert!(cut(&[]).is_none());
        assert!(cut(&[8, 0, 0, 0, 9, 0, 0, 0, 0xFF, 0xD8]).is_none());
        assert!(cut(&[0xFF; 12]).is_none());
        assert_eq!(cut(&[8, 0, 0, 0, 2, 0, 0, 0, 0xFF, 0xD8]), Some(&[0xFF, 0xD8][..]));
    }
}
