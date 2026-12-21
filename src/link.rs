//! Ways to reach a gimbal: Bluetooth LE or a simulator.

use crate::protocol::{Attitude, Command, build, parse};
use anyhow::{Context, Result, anyhow, bail};
use bluer::{Address, AddressType, l2cap};
use futures::StreamExt;
use std::{collections::VecDeque, time::Duration};
use tokio::time::{Instant, sleep, sleep_until, timeout};

const DJI_COMPANY_ID: u16 = 0x08AA;
const ATT_CID: u16 = 4;
const ENOTCONN: i32 = 107;

#[derive(Debug, Clone, PartialEq)]
pub struct Found {
    pub name: String,
    pub address: Address,
    pub address_type: AddressType,
    pub rssi: i16,
}

impl Found {
    /// Models this program has been connected to for real. Others share the protocol according to other projects.
    pub fn tested(&self) -> bool {
        plain(&self.name).starts_with("RS4MINI")
    }
}

/// Lists DJI handheld gimbals in range. Does not connect.
pub async fn scan(time: Duration) -> Result<Vec<Found>> {
    let session = bluer::Session::new().await.context("BlueZ ist nicht erreichbar")?;
    let adapter = session.default_adapter().await.context("Kein Bluetooth-Adapter gefunden")?;
    if !adapter.is_powered().await? {
        bail!("Bluetooth ist ausgeschaltet");
    }
    adapter
        .set_discovery_filter(bluer::DiscoveryFilter { transport: bluer::DiscoveryTransport::Le, ..Default::default() })
        .await?;
    let events = adapter.discover_devices().await?;
    tokio::pin!(events);
    let _ = timeout(time, async { while events.next().await.is_some() {} }).await;
    // Discovery keeps running until `events` is dropped: BlueZ forgets the signal strength when it ends.
    let mut out = Vec::new();
    for address in adapter.device_addresses().await? {
        let device = adapter.device(address)?;
        let name = device.name().await.ok().flatten().unwrap_or_default();
        let dji = device.manufacturer_data().await.ok().flatten().is_some_and(|m| m.contains_key(&DJI_COMPANY_ID));
        // No signal strength means BlueZ only remembers the device.
        let rssi = device.rssi().await.ok().flatten();
        if let (true, Some(rssi)) = (is_gimbal(&name, dji), rssi) {
            let address_type = device.address_type().await.unwrap_or(AddressType::LePublic);
            out.push(Found { name, address, address_type, rssi });
        }
    }
    out.sort_by_key(|f| -f.rssi);
    Ok(out)
}

/// Upper case, no spaces, no maker's name.
fn plain(name: &str) -> String {
    let name = name.to_uppercase().replace([' ', '_'], "");
    name.strip_prefix("DJI").unwrap_or(&name).trim_start_matches('-').to_owned()
}

/// RS and Ronin gimbals only. DJI drones and cameras share the maker id and must never show up here.
fn is_gimbal(name: &str, dji_id: bool) -> bool {
    let model = plain(name);
    let rs = model.strip_prefix("RS").is_some_and(|r| r.starts_with(|c: char| c.is_ascii_digit() || c == 'C'));
    (rs || model.starts_with("RONIN")) && (dji_id || name.to_uppercase().starts_with("DJI"))
}

pub enum Link {
    Ble(Ble),
    Sim(Box<Sim>),
}

impl Link {
    pub async fn send(&mut self, cmd: Command, seq: &mut u16) -> Result<()> {
        for frame in cmd.encode(seq) {
            match self {
                Link::Ble(b) => b.write(&frame).await?,
                Link::Sim(s) => s.write(&frame),
            }
        }
        Ok(())
    }

    /// Next bytes from the gimbal. Safe to cancel.
    pub async fn recv(&mut self) -> Result<Vec<u8>> {
        match self {
            Link::Ble(b) => b.recv().await,
            Link::Sim(s) => Ok(s.recv().await),
        }
    }
}

/// Minimal ATT client on its own L2CAP channel.
///
/// Going through BlueZ's GATT client would also start its HID driver, because the gimbal offers an HID
/// service, and that can trigger pairing.
pub struct Ble {
    sock: l2cap::SeqPacket,
    notify: u16,
    write: u16,
}

impl Ble {
    pub async fn connect(address: Address, addr_type: AddressType) -> Result<Self> {
        let local = l2cap::SocketAddr { addr: Address::any(), addr_type: AddressType::LePublic, psm: 0, cid: ATT_CID };
        let peer = l2cap::SocketAddr { addr: address, addr_type, ..local };
        let socket = l2cap::Socket::new_seq_packet()?;
        socket.bind(local)?;
        let sock = timeout(Duration::from_secs(12), async {
            let sock = socket.connect(peer).await?;
            // bluer can return while the link is still being set up. The kernel only has connection
            // details once it is really there.
            while let Err(e) = sock.as_ref().conn_info() {
                if e.raw_os_error() != Some(ENOTCONN) {
                    return Err(e);
                }
                sleep(Duration::from_millis(30)).await;
            }
            Ok(sock)
        })
        .await
        .map_err(|_| anyhow!("Zeitüberschreitung. Ist der Gimbal wach und die Ronin-App am Handy geschlossen?"))?
        .context("Verbindung fehlgeschlagen")?;
        let mut ble = Ble { sock, notify: 0, write: 0 };
        ble.setup().await?;
        Ok(ble)
    }

    async fn setup(&mut self) -> Result<()> {
        // Stick frames need 25 bytes, the default MTU only carries 23.
        let r = self.request(&[0x02, 247, 0]).await?;
        let mtu = u16::from_le_bytes([r[1], r[2]]);
        if mtu < 32 {
            bail!("Gimbal erlaubt nur {mtu} Byte pro Paket");
        }
        let mut start = 1u16;
        while self.notify == 0 || self.write == 0 {
            let mut req = vec![0x08];
            for v in [start, 0xFFFF, 0x2803] {
                req.extend(v.to_le_bytes());
            }
            let r = self.request(&req).await.context("DJI-Dienst nicht gefunden")?;
            let size = usize::from(r[1]);
            if size < 7 {
                bail!("Ungültige Antwort bei der Dienstsuche");
            }
            for e in r[2..].chunks_exact(size) {
                start = u16::from_le_bytes([e[0], e[1]]).saturating_add(1);
                let value = u16::from_le_bytes([e[3], e[4]]);
                match &e[5..] {
                    [0xF4, 0xFF] if e[2] & 0x10 != 0 => self.notify = value,
                    [0xF5, 0xFF] if e[2] & 0x04 != 0 => self.write = value,
                    _ => {}
                }
            }
        }
        // The descriptor that enables notifications sits right behind the value; check before writing to it.
        let cccd = self.notify + 1;
        let mut req = vec![0x04];
        req.extend(cccd.to_le_bytes());
        req.extend(cccd.to_le_bytes());
        let r = self.request(&req).await?;
        if r.get(4..6) != Some(&[0x02, 0x29]) {
            bail!("Benachrichtigungen lassen sich nicht einschalten");
        }
        let h = cccd.to_le_bytes();
        self.request(&[0x12, h[0], h[1], 1, 0]).await.context("Benachrichtigungen einschalten")?;
        Ok(())
    }

    async fn request(&mut self, req: &[u8]) -> Result<Vec<u8>> {
        self.sock.send(req).await?;
        timeout(Duration::from_secs(5), async {
            loop {
                let pdu = self.pdu().await?;
                match pdu[0] {
                    op if op == req[0] + 1 => return Ok(pdu),
                    0x01 if pdu.get(1) == Some(&req[0]) => match pdu.get(4) {
                        Some(0x05 | 0x08 | 0x0F) => bail!("Der Gimbal verlangt eine Kopplung (Pairing)"),
                        code => bail!("Gimbal lehnt Anfrage 0x{:02x} ab (Code {code:02x?})", req[0]),
                    },
                    _ => {} // early notification
                }
            }
        })
        .await
        .map_err(|_| anyhow!("Der Gimbal antwortet nicht"))?
    }

    /// Next PDU that is not housekeeping.
    async fn pdu(&mut self) -> Result<Vec<u8>> {
        let mut buf = [0u8; 672];
        loop {
            let n = self.sock.recv(&mut buf).await?;
            match buf[0] {
                _ if n == 0 => bail!("Der Gimbal hat die Verbindung beendet"),
                0x1D => {
                    self.sock.send(&[0x1E]).await?; // confirm indication
                }
                // We are not a server: refuse requests, ignore commands.
                op @ (0x02 | 0x04 | 0x06 | 0x08 | 0x0A | 0x0C | 0x0E | 0x10 | 0x12 | 0x16 | 0x18 | 0x20) => {
                    self.sock.send(&[0x01, op, 0, 0, 0x06]).await?;
                }
                _ if n >= 3 || buf[0] == 0x13 => return Ok(buf[..n].to_vec()),
                _ => {}
            }
        }
    }

    async fn recv(&mut self) -> Result<Vec<u8>> {
        loop {
            let pdu = self.pdu().await?;
            if pdu[0] == 0x1B && u16::from_le_bytes([pdu[1], pdu[2]]) == self.notify {
                return Ok(pdu[3..].to_vec());
            }
        }
    }

    async fn write(&self, frame: &[u8]) -> Result<()> {
        let mut pdu = vec![0x52];
        pdu.extend(self.write.to_le_bytes());
        pdu.extend(frame);
        timeout(Duration::from_millis(500), self.sock.send(&pdu)).await.map_err(|_| anyhow!("Funkverbindung stockt"))??;
        Ok(())
    }
}

/// Fake gimbal that speaks the same frames, including telemetry at only 1 Hz.
pub struct Sim {
    pos: Attitude,
    rate: [f32; 3],
    step: Option<(Attitude, f32)>, // target, seconds left
    recording: bool,
    asleep: bool,
    last: Instant,
    next_report: Instant,
    replies: VecDeque<Vec<u8>>,
    params: std::collections::HashMap<u8, u8>,
}

impl Sim {
    pub fn new() -> Self {
        let now = Instant::now();
        Sim {
            pos: Attitude::default(),
            rate: [0.0; 3],
            step: None,
            recording: false,
            asleep: false,
            last: now,
            next_report: now,
            replies: VecDeque::new(),
            params: Default::default(),
        }
    }

    fn advance(&mut self) {
        let dt = self.last.elapsed().as_secs_f32();
        self.last = Instant::now();
        if self.asleep {
            self.step = None;
        } else if let Some((to, left)) = &mut self.step {
            let f = (dt / *left).min(1.0);
            self.pos.pan += (to.pan - self.pos.pan) * f;
            self.pos.tilt += (to.tilt - self.pos.tilt) * f;
            *left -= dt;
            if *left <= 0.0 {
                self.step = None;
            }
        } else {
            self.pos.pan = (self.pos.pan + self.rate[0] * dt + 180.0).rem_euclid(360.0) - 180.0;
            self.pos.tilt = (self.pos.tilt + self.rate[1] * dt).clamp(-60.0, 60.0);
            self.pos.roll = (self.pos.roll + self.rate[2] * dt).clamp(-30.0, 30.0);
        }
    }

    fn write(&mut self, raw: &[u8]) {
        self.advance();
        let Some(f) = parse(raw) else { return };
        let p = &f.payload;
        let word = |i: usize| f32::from(i16::from_le_bytes([p[i], p[i + 1]]));
        match (f.cset, f.cid) {
            (0x04, 0x01) => {
                let rate = |i| (word(i) - 1024.0) / 660.0 * 32.0; // about 32 deg/s at full stick
                self.rate = [rate(4), rate(0), rate(2)];
                if self.rate != [0.0; 3] {
                    self.step = None;
                }
                return;
            }
            (0x04, 0x14) => {
                let to = Attitude { pan: word(0) / 10.0, tilt: word(4) / 10.0, roll: self.pos.roll };
                self.step = Some((to, f32::from(p[7]) / 10.0));
            }
            (0x04, 0x4C) => self.step = Some((Attitude::default(), 1.5)),
            (0x1C, 0xA2) => self.recording = p[0] == 3,
            (0x04, 0x0F) if p[0] == 0x23 => self.asleep = p[2] == 0x11,
            (0x04, 0x0F) if p.len() >= 3 => {
                self.params.insert(p[0], p[2]);
            }

            _ => {}
        }
        let reply = [&[0], &p[..]].concat();
        self.replies.push_back(build(raw[5], 2, 0, 0x80, f.cset, f.cid, &reply));
    }

    async fn recv(&mut self) -> Vec<u8> {
        if let Some(r) = self.replies.pop_front() {
            return r;
        }
        sleep_until(self.next_report).await;
        self.next_report = Instant::now() + Duration::from_secs(1);
        self.advance();
        let mut p = Vec::new();
        for v in [180.0 - self.pos.tilt, self.pos.roll, self.pos.pan] {
            p.extend(((v * 10.0).round() as i16).to_le_bytes());
        }
        let mut cam = [0u8; 56];
        cam[12] = if self.recording { 2 } else { 0 };
        let mut out = build(0x04, 2, 0, 0, 0x04, 0x05, &p);
        out.extend(build(0xE4, 2, 0, 0, 0x1C, 0x01, &cam));
        out.extend(build(0x04, 2, 0, 0, 0x04, 0x27, &[0, 0, 0, 0, u8::from(self.asleep)]));
        let mut power = [0u8; 21];
        power[20] = 76;
        out.extend(build(0x04, 2, 0, 0, 0x0D, 0x02, &power));
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_gimbals_are_listed() {
        for name in ["DJI RS4 MINI-ABC123", "DJI RS 4 Pro", "DJI RS 3 Mini-1", "DJI RS 2", "DJI RSC 2", "Ronin-S", "RS3-9"] {
            assert!(is_gimbal(name, true), "{name}");
        }
        for name in ["", "DJI Mavic 3", "Osmo Pocket 3", "DJI Mini 4", "DJI RSX", "RS232 Adapter"] {
            assert!(!is_gimbal(name, name.starts_with("DJI") || name.starts_with("Osmo")), "{name}");
        }
        let found =
            |name: &str| Found { name: name.into(), address: Address::any(), address_type: AddressType::LePublic, rssi: 0 };
        assert!(found("DJI RS4 MINI-ABC123").tested());
        assert!(!found("DJI RS4-ABC123").tested() && !found("DJI RS3 MINI-1").tested());
    }
}
