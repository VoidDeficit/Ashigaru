//! Sony's Bluetooth remote, the camera menu item "Bluetooth-Fernbedienung" (Bluetooth Rmt Ctrl).
//!
//! Byte values as published by freemote (Apache-2.0) and furble (MIT). No code was copied.
//! Photo and the UUIDs: both sources agree. Record, zoom and focus: freemote only, marked as guesses there.
//! Only the commands below are ever written. No picture: the remote has none.

use std::{
    sync::{Arc, Mutex},
    thread::JoinHandle,
    time::{Duration, Instant},
};

use anyhow::{Context, Result, bail};
use bluer::{Uuid, gatt::remote::Characteristic};
use futures::StreamExt;
use tokio::{
    sync::mpsc,
    time::{sleep, timeout},
};

pub const SONY_COMPANY_ID: u16 = 0x012D;
const SERVICE: Uuid = Uuid::from_u128(0x8000ff00_ff00_ffff_ffff_ffffffffffff);
const COMMAND: Uuid = Uuid::from_u128(0x0000ff01_0000_1000_8000_00805f9b34fb);
const NOTIFY: Uuid = Uuid::from_u128(0x0000ff02_0000_1000_8000_00805f9b34fb);
/// Zoom and focus stop when the window stops asking for this long.
pub const HOLD: Duration = Duration::from_millis(300);

/// Buttons that can be held down.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Hold {
    Tele,
    Wide,
    /// Freemote calls these focus in and out; which one is near is not known yet.
    FocusIn,
    FocusOut,
}

impl Hold {
    /// Speed 1 to 8, as for the Wi-Fi zoom.
    pub fn press(self, speed: u8) -> [u8; 3] {
        let s = speed.clamp(1, 8);
        match self {
            // Freemote: 0x10 to 0x8f is accepted.
            Hold::Tele => [2, 0x45, 0x10 * s - 1 + u8::from(s == 1)],
            Hold::Wide => [2, 0x47, 0x10 * s - 1 + u8::from(s == 1)],
            // Freemote: 0x00 to 0x7f.
            Hold::FocusIn => [2, 0x6b, 0x10 * s - 1],
            Hold::FocusOut => [2, 0x6d, 0x10 * s - 1],
        }
    }

    pub fn release(self) -> [u8; 3] {
        match self {
            Hold::Tele => [2, 0x44, 0],
            Hold::Wide => [2, 0x46, 0],
            Hold::FocusIn => [2, 0x6a, 0],
            Hold::FocusOut => [2, 0x6c, 0],
        }
    }
}

/// Half press, full press, full release, half release: the order freemote and furble send.
pub const PHOTO: [[u8; 2]; 4] = [[1, 0x07], [1, 0x09], [1, 0x08], [1, 0x06]];
/// Movie button down and up. The camera toggles recording.
pub const RECORD: [[u8; 2]; 2] = [[1, 0x0f], [1, 0x0e]];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Note {
    Focus(bool),
    Shutter(bool),
    Recording(bool),
}

/// FF02 notifications as freemote lists them: `02 <what> <00 or 20>`.
pub fn note(d: &[u8]) -> Option<Note> {
    let [2, what, v] = *d else { return None };
    let on = match v {
        0x20 => true,
        0x00 => false,
        _ => return None,
    };
    match what {
        0x3F => Some(Note::Focus(on)),
        0xA0 => Some(Note::Shutter(on)),
        0xD5 => Some(Note::Recording(on)),
        _ => None,
    }
}

#[derive(Debug, Clone, Default, PartialEq)]
pub enum Phase {
    #[default]
    Off,
    Busy(String),
    Connected(String),
}

#[derive(Debug, Clone, Default)]
pub struct View {
    pub phase: Phase,
    pub recording: Option<bool>,
    pub focused: Option<bool>,
    pub error: Option<String>,
}

impl View {
    pub fn connected(&self) -> bool {
        matches!(self.phase, Phase::Connected(_))
    }
}

enum Request {
    /// true: the camera is waiting for pairing.
    Connect(bool),
    /// Take over a paired camera the system has already connected, quietly.
    Attach,
    Disconnect,
    Photo,
    Record,
    Hold(Hold, u8, Instant),
    Quit,
}

pub struct Remote {
    tx: mpsc::UnboundedSender<Request>,
    shared: Arc<Mutex<View>>,
    thread: Option<JoinHandle<()>>,
}

impl Remote {
    pub fn start(wake: impl Fn() + Send + 'static) -> Self {
        let (tx, rx) = mpsc::unbounded_channel();
        let shared = Arc::new(Mutex::new(View::default()));
        let state = shared.clone();
        let thread = std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_current_thread().enable_all().build().expect("tokio");
            rt.block_on(run(rx, state, Box::new(wake)));
        });
        Remote { tx, shared, thread: Some(thread) }
    }

    pub fn view(&self) -> View {
        self.shared.lock().unwrap().clone()
    }

    pub fn connect(&self, pairing: bool) {
        let _ = self.tx.send(Request::Connect(pairing));
    }

    /// Watch for a paired camera that is already connected, and take it.
    pub fn watch(&self) {
        let _ = self.tx.send(Request::Attach);
    }

    pub fn disconnect(&self) {
        let _ = self.tx.send(Request::Disconnect);
    }

    pub fn photo(&self) {
        let _ = self.tx.send(Request::Photo);
    }

    pub fn record(&self) {
        let _ = self.tx.send(Request::Record);
    }

    /// Keep a button down for `HOLD`; call again to keep it down.
    pub fn hold(&self, what: Hold, speed: u8) {
        self.hold_for(what, speed, HOLD);
    }

    /// One wheel notch: down for `length`, at most a second.
    pub fn hold_for(&self, what: Hold, speed: u8, length: Duration) {
        let _ = self.tx.send(Request::Hold(what, speed, Instant::now() + length.min(Duration::from_secs(1))));
    }
}

impl Drop for Remote {
    fn drop(&mut self) {
        let _ = self.tx.send(Request::Quit);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

struct Camera {
    device: bluer::Device,
    command: Characteristic,
}

impl Camera {
    async fn write(&self, d: &[u8]) -> Result<()> {
        self.command.write(d).await.context("Kamera hat den Befehl nicht angenommen")
    }
}

async fn run(mut rx: mpsc::UnboundedReceiver<Request>, state: Arc<Mutex<View>>, wake: Box<dyn Fn() + Send>) {
    let set = |f: &dyn Fn(&mut View)| {
        f(&mut state.lock().unwrap());
        wake();
    };
    let mut camera: Option<Camera> = None;
    let mut notes: Option<std::pin::Pin<Box<dyn futures::Stream<Item = Vec<u8>> + Send>>> = None;
    // What is held, at which speed, until when.
    let mut held: Option<(Hold, u8, Instant)> = None;
    // Watching for a connected camera; off after the user disconnects.
    let mut watch = false;
    let mut next_look = Instant::now();
    loop {
        if watch && camera.is_none() && Instant::now() >= next_look {
            next_look = Instant::now() + Duration::from_secs(3);
            if let Ok(Some((c, name, n))) = attach().await {
                camera = Some(c);
                notes = n;
                set(&|v| {
                    v.phase = Phase::Connected(name.clone());
                    v.error = None;
                });
            }
        }
        let tick = sleep(Duration::from_millis(50));
        tokio::select! {
            r = rx.recv() => {
                let Some(r) = r else { break };
                let result = match r {
                    Request::Quit => break,
                    Request::Connect(pairing) => {
                        set(&|v| { v.phase = Phase::Busy(if pairing { "Kopple …" } else { "Verbinde …" }.into()); v.error = None; });
                        match open(pairing).await {
                            Ok((c, name, n)) => {
                                camera = Some(c);
                                notes = n;
                                set(&|v| v.phase = Phase::Connected(name.clone()));
                                Ok(())
                            }
                            Err(e) => {
                                set(&|v| v.phase = Phase::Off);
                                Err(e)
                            }
                        }
                    }
                    Request::Attach => {
                        watch = true;
                        next_look = Instant::now();
                        Ok(())
                    }
                    Request::Disconnect => {
                        watch = false;
                        release(&camera, &mut held).await;
                        if let Some(c) = camera.take() {
                            let _ = c.device.disconnect().await;
                        }
                        notes = None;
                        set(&|v| *v = View::default());
                        Ok(())
                    }
                    Request::Photo => match &camera {
                        Some(c) => async {
                            for d in PHOTO {
                                c.write(&d).await?;
                                sleep(Duration::from_millis(80)).await;
                            }
                            Ok(())
                        }.await,
                        None => Ok(()),
                    },
                    Request::Record => match &camera {
                        Some(c) => async {
                            c.write(&RECORD[0]).await?;
                            sleep(Duration::from_millis(80)).await;
                            c.write(&RECORD[1]).await
                        }.await,
                        None => Ok(()),
                    },
                    Request::Hold(what, speed, until) => {
                        match held {
                            Some((w, s, _)) if w == what && s == speed => {
                                held = Some((what, speed, until));
                                Ok(())
                            }
                            _ => {
                                release(&camera, &mut held).await;
                                match &camera {
                                    Some(c) => {
                                        let r = c.write(&what.press(speed)).await;
                                        if r.is_ok() {
                                            held = Some((what, speed, until));
                                        }
                                        r
                                    }
                                    None => Ok(()),
                                }
                            }
                        }
                    }
                };
                if let Err(e) = result {
                    let lost = camera.as_ref().is_some();
                    let text = format!("{e:#}");
                    set(&|v| v.error = Some(text.clone()));
                    if lost {
                        // A failed write usually means the link is gone.
                        if let Some(c) = &camera && !c.device.is_connected().await.unwrap_or(false) {
                            camera = None;
                            notes = None;
                            held = None;
                            set(&|v| { v.phase = Phase::Off; v.recording = None; v.focused = None; });
                        }
                    }
                }
            }
            n = async { match &mut notes { Some(s) => s.next().await, None => std::future::pending().await } } => {
                match n.as_deref().and_then(note) {
                    Some(Note::Recording(on)) => set(&|v| v.recording = Some(on)),
                    Some(Note::Focus(on)) => set(&|v| v.focused = Some(on)),
                    Some(Note::Shutter(_)) => {}
                    None if n.is_none() => {
                        camera = None;
                        notes = None;
                        held = None;
                        set(&|v| { *v = View::default(); v.error = Some("Verbindung zur Kamera verloren".into()); });
                    }
                    None => {}
                }
            }
            _ = tick => {
                if held.is_some_and(|h| Instant::now() >= h.2) {
                    release(&camera, &mut held).await;
                }
            }
        }
    }
    release(&camera, &mut held).await;
    if let Some(c) = camera {
        let _ = c.device.disconnect().await;
    }
}

async fn release(camera: &Option<Camera>, held: &mut Option<(Hold, u8, Instant)>) {
    if let (Some(c), Some((what, ..))) = (camera, held.take()) {
        let _ = c.write(&what.release()).await;
    }
}

type Notes = Option<std::pin::Pin<Box<dyn futures::Stream<Item = Vec<u8>> + Send>>>;

/// A paired Sony camera that is already connected, without searching. None if there is none.
async fn attach() -> Result<Option<(Camera, String, Notes)>> {
    let session = bluer::Session::new().await?;
    let adapter = session.default_adapter().await?;
    for address in adapter.device_addresses().await? {
        let d = adapter.device(address)?;
        let sony = d.manufacturer_data().await.ok().flatten().is_some_and(|m| m.contains_key(&SONY_COMPANY_ID));
        if sony && d.is_paired().await.unwrap_or(false) && d.is_connected().await.unwrap_or(false) {
            return ready(d).await.map(Some);
        }
    }
    Ok(None)
}

/// Finds the remote on a connected camera and listens to it.
async fn ready(device: bluer::Device) -> Result<(Camera, String, Notes)> {
    let name = device.name().await.ok().flatten().unwrap_or_else(|| "Sony".into());
    let (command, notify) =
        timeout(Duration::from_secs(10), find(&device)).await.context("Fernbedienung der Kamera nicht gefunden")??;
    let notes: Notes = match notify {
        Some(n) => Some(Box::pin(n.notify().await.context("Kamera-Meldungen nicht abonnierbar")?) as _),
        None => None,
    };
    Ok((Camera { device, command }, name, notes))
}

/// A paired Sony camera, or with `pairing` the nearest one waiting for pairing.
async fn open(pairing: bool) -> Result<(Camera, String, Notes)> {
    let session = bluer::Session::new().await.context("BlueZ ist nicht erreichbar")?;
    let adapter = session.default_adapter().await.context("Kein Bluetooth-Adapter gefunden")?;
    if !adapter.is_powered().await? {
        bail!("Bluetooth ist ausgeschaltet");
    }
    let sony = |d: &bluer::Device| {
        let d = d.clone();
        async move { d.manufacturer_data().await.ok().flatten().is_some_and(|m| m.contains_key(&SONY_COMPANY_ID)) }
    };
    let mut pick: Option<(bluer::Device, i16)> = None;
    // A paired camera first, connected ones before others: once connected, a camera stops advertising.
    if !pairing {
        for address in adapter.device_addresses().await? {
            let d = adapter.device(address)?;
            if sony(&d).await && d.is_paired().await.unwrap_or(false) {
                let rank = if d.is_connected().await.unwrap_or(false) { 1 } else { 0 };
                if pick.as_ref().is_none_or(|p| rank > p.1) {
                    pick = Some((d, rank));
                }
            }
        }
    }
    if pick.is_none() {
        let events = adapter.discover_devices().await?;
        tokio::pin!(events);
        let _ =
            timeout(Duration::from_secs(if pairing { 12 } else { 6 }), async { while events.next().await.is_some() {} }).await;
        for address in adapter.device_addresses().await? {
            let d = adapter.device(address)?;
            if !sony(&d).await {
                continue;
            }
            let paired = d.is_paired().await.unwrap_or(false);
            let Some(rssi) = d.rssi().await.ok().flatten() else { continue };
            if paired != pairing && pick.as_ref().is_none_or(|p| rssi > p.1) {
                pick = Some((d, rssi));
            }
        }
    }
    let Some((device, _)) = pick else {
        bail!(if pairing {
            "Keine Sony-Kamera in Kopplungsbereitschaft gefunden"
        } else {
            "Keine gekoppelte Sony-Kamera in Reichweite. Erst koppeln."
        });
    };
    if pairing {
        device.pair().await.context("Kopplung abgelehnt. Kopplung an der Kamera gestartet?")?;
        let _ = device.set_trusted(true).await;
    }
    if !device.is_connected().await.unwrap_or(false) {
        timeout(Duration::from_secs(10), device.connect()).await.context("Kamera antwortet nicht")??;
    }
    ready(device).await
}

async fn find(device: &bluer::Device) -> Result<(Characteristic, Option<Characteristic>)> {
    loop {
        if device.is_services_resolved().await.unwrap_or(false) {
            for s in device.services().await? {
                if s.uuid().await? != SERVICE {
                    continue;
                }
                let (mut cmd, mut note) = (None, None);
                for c in s.characteristics().await? {
                    match c.uuid().await? {
                        u if u == COMMAND => cmd = Some(c),
                        u if u == NOTIFY => note = Some(c),
                        _ => {}
                    }
                }
                if let Some(cmd) = cmd {
                    return Ok((cmd, note));
                }
            }
            bail!("Kamera hat keine Fernbedienung. „Bluetooth-Fernbedienung“ im Kameramenü einschalten.");
        }
        sleep(Duration::from_millis(200)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bytes_match_the_published_table() {
        assert_eq!(PHOTO, [[1, 7], [1, 9], [1, 8], [1, 6]]);
        assert_eq!(RECORD, [[1, 0x0f], [1, 0x0e]]);
        assert_eq!(Hold::Tele.press(1), [2, 0x45, 0x10]);
        assert_eq!(Hold::Wide.press(8), [2, 0x47, 0x7f]);
        assert_eq!(Hold::Tele.release(), [2, 0x44, 0]);
        assert_eq!(Hold::FocusOut.release(), [2, 0x6c, 0]);
        // Within freemote's ranges at every speed.
        for s in 0..=20 {
            assert!((0x10..=0x8f).contains(&Hold::Tele.press(s)[2]));
            assert!(Hold::FocusIn.press(s)[2] <= 0x7f);
        }
    }

    #[test]
    fn notifications() {
        assert_eq!(note(&[2, 0xD5, 0x20]), Some(Note::Recording(true)));
        assert_eq!(note(&[2, 0xD5, 0]), Some(Note::Recording(false)));
        assert_eq!(note(&[2, 0x3F, 0x20]), Some(Note::Focus(true)));
        assert_eq!(note(&[2, 0xD5, 0x11]), None);
        assert_eq!(note(&[2, 0xD5]), None);
    }
}
