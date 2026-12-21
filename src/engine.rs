//! Owns the connection. Runs on its own thread, so a stalled UI trips the deadman instead of blocking the radio.

use crate::{
    link::{self, Ble, Found, Link, Sim},
    motion::{Motion, Rules, TICK},
    protocol::{Attitude, Command, FrameBuffer, Report},
};
use anyhow::Result;
use std::{
    sync::{Arc, Mutex, MutexGuard},
    thread::JoinHandle,
    time::{Duration, Instant},
};
use tokio::{
    signal::unix::{SignalKind, signal},
    sync::mpsc,
    time::{MissedTickBehavior, interval, sleep},
};

#[derive(Debug, Clone)]
pub enum Request {
    Scan,
    Connect(Found),
    Simulate,
    Disconnect,
    Arm(bool),
    Velocity([f32; 3]),
    Stop,
    Goto { pan: f32, tilt: f32, speed: f32 },
    Do(Command),
    Rules(Rules),
    Quit,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub enum Phase {
    #[default]
    Idle,
    Scanning,
    Connecting(String),
    Connected(String),
}

#[derive(Debug, Clone, Default)]
pub struct Snapshot {
    pub phase: Phase,
    pub simulated: bool,
    pub since: Option<Instant>,
    pub found: Vec<Found>,
    pub scanned: bool,
    pub attitude: Option<(Attitude, Instant)>,
    pub recording: Option<bool>,
    pub asleep: Option<bool>,
    pub battery: Option<u8>,
    /// Gimbal settings as last reported.
    pub params: std::collections::BTreeMap<crate::protocol::Param, u8>,
    pub armed: bool,
    pub stick: [f32; 3],
    /// A limit is holding the stick back.
    pub limited: bool,
    pub target: Option<Attitude>,
    pub message: Option<(String, bool)>, // text, is an error
    /// A signal asked the program to end; the window should close.
    pub quit: bool,
}

enum Event {
    Scanned(Result<Vec<Found>>),
    Linked(Result<Link>, String),
}

pub struct Engine {
    tx: mpsc::UnboundedSender<Request>,
    shared: Arc<Mutex<Snapshot>>,
    thread: Option<JoinHandle<()>>,
}

impl Engine {
    /// `wake` is called whenever the snapshot has changed.
    pub fn start(wake: impl Fn() + Send + 'static) -> Self {
        let (tx, rx) = mpsc::unbounded_channel();
        let shared = Arc::new(Mutex::new(Snapshot::default()));
        let state = shared.clone();
        let thread = std::thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().expect("tokio");
            rt.block_on(Worker::new(state, Box::new(wake)).run(rx));
            rt.shutdown_timeout(Duration::from_millis(200));
        });
        Engine { tx, shared, thread: Some(thread) }
    }

    pub fn send(&self, r: Request) {
        let _ = self.tx.send(r);
    }

    #[cfg(test)]
    pub fn pretend(&self, s: Snapshot) {
        *lock(&self.shared) = s;
    }

    pub fn snapshot(&self) -> Snapshot {
        lock(&self.shared).clone()
    }
}

impl Drop for Engine {
    /// Waits until the gimbal has been told to stand still.
    fn drop(&mut self) {
        self.send(Request::Quit);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

fn lock(m: &Mutex<Snapshot>) -> MutexGuard<'_, Snapshot> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

struct Worker {
    shared: Arc<Mutex<Snapshot>>,
    wake: Box<dyn Fn() + Send>,
    motion: Motion,
    link: Option<Link>,
    frames: FrameBuffer,
    seq: u16,
    job: Option<tokio::task::JoinHandle<()>>,
}

impl Worker {
    fn new(shared: Arc<Mutex<Snapshot>>, wake: Box<dyn Fn() + Send>) -> Self {
        Worker { shared, wake, motion: Motion::default(), link: None, frames: FrameBuffer::default(), seq: 0x0100, job: None }
    }

    async fn run(mut self, mut rx: mpsc::UnboundedReceiver<Request>) {
        let (etx, mut erx) = mpsc::unbounded_channel();
        let mut int = signal(SignalKind::interrupt()).expect("SIGINT");
        let mut term = signal(SignalKind::terminate()).expect("SIGTERM");
        let mut tick = interval(TICK);
        tick.set_missed_tick_behavior(MissedTickBehavior::Delay);
        loop {
            tokio::select! {
                biased;
                _ = int.recv() => self.exit(130).await,
                _ = term.recv() => self.exit(143).await,
                r = rx.recv() => match r {
                    None | Some(Request::Quit) => return self.hang_up().await,
                    Some(r) => self.request(r, &etx).await,
                },
                Some(e) = erx.recv() => self.event(e),
                _ = tick.tick() => self.tick().await,
                data = recv(&mut self.link) => match data {
                    Ok(d) => self.receive(&d),
                    Err(e) => self.lost(&e),
                },
            }
        }
    }

    fn update(&self, f: impl FnOnce(&mut Snapshot)) {
        f(&mut lock(&self.shared));
        (self.wake)();
    }

    fn say(&self, text: impl Into<String>, error: bool) {
        let text = text.into();
        self.update(|s| s.message = Some((text, error)));
    }

    fn publish_motion(&self) {
        let (armed, stick, target) = (self.motion.armed(), self.motion.stick(), self.motion.target());
        let limited = self.motion.limited();
        self.update(|s| (s.armed, s.stick, s.target, s.limited) = (armed, stick, target, limited));
    }

    async fn request(&mut self, r: Request, etx: &mpsc::UnboundedSender<Event>) {
        match r {
            Request::Scan if self.link.is_none() => {
                self.cancel_job();
                self.update(|s| (s.phase, s.message) = (Phase::Scanning, None));
                let etx = etx.clone();
                self.job = Some(tokio::spawn(async move {
                    let _ = etx.send(Event::Scanned(link::scan(Duration::from_secs(6)).await));
                }));
            }
            Request::Connect(f) if self.link.is_none() => {
                self.cancel_job();
                self.update(|s| (s.phase, s.message) = (Phase::Connecting(f.name.clone()), None));
                let etx = etx.clone();
                self.job = Some(tokio::spawn(async move {
                    let _ = etx.send(Event::Linked(Ble::connect(f.address, f.address_type).await.map(Link::Ble), f.name));
                }));
            }
            Request::Simulate if self.link.is_none() => {
                self.cancel_job();
                self.event(Event::Linked(Ok(Link::Sim(Box::new(Sim::new()))), "Simulator".into()));
            }
            Request::Disconnect => {
                self.cancel_job();
                self.hang_up().await;
                self.update(|s| s.message = None);
            }
            Request::Arm(on) if self.link.is_some() => {
                self.motion.arm(on);
                self.publish_motion();
            }
            Request::Velocity(v) if self.link.is_some() => self.motion.velocity(v, Instant::now()),
            Request::Rules(rules) => {
                self.motion.set_rules(rules);
                self.publish_motion();
            }
            Request::Stop if self.link.is_some() => {
                self.motion.stop();
                self.tick().await; // do not wait for the next slot
            }
            Request::Goto { pan, tilt, speed } if self.link.is_some() => {
                if let Err(e) = self.motion.goto(pan, tilt, speed, Instant::now()) {
                    self.say(e, true);
                }
                self.publish_motion();
            }
            Request::Do(cmd @ Command::Sleep(_)) if self.link.is_some() => {
                // Finish the neutral frames first: a stick frame after the command might wake it again.
                self.stand_still().await;
                self.publish_motion();
                self.transmit(cmd).await;
            }
            Request::Do(cmd) if self.link.is_some() => {
                let moves = matches!(cmd, Command::Center | Command::PushMode(_));
                // Stick and waypoint commands only ever come from `Motion`.
                if matches!(cmd, Command::Stick { .. } | Command::Waypoint { .. }) || moves && !self.motion.armed() {
                    return self.say("Bewegung ist gesperrt", true);
                }
                if moves {
                    self.motion.stop();
                    self.tick().await;
                }
                self.transmit(cmd).await;
            }
            _ => {}
        }
    }

    fn event(&mut self, e: Event) {
        match e {
            Event::Scanned(r) => {
                self.update(|s| {
                    s.phase = Phase::Idle;
                    s.scanned = true;
                    match r {
                        Ok(found) => s.found = found,
                        Err(e) => s.message = Some((format!("{e:#}"), true)),
                    }
                });
            }
            Event::Linked(Ok(link), name) => {
                let simulated = matches!(link, Link::Sim(_));
                self.link = Some(link);
                self.motion.reset(); // always starts locked
                self.frames = FrameBuffer::default();
                self.update(|s| {
                    *s = Snapshot {
                        phase: Phase::Connected(name),
                        simulated,
                        since: Some(Instant::now()),
                        found: std::mem::take(&mut s.found),
                        ..Default::default()
                    }
                });
            }
            Event::Linked(Err(e), _) => {
                self.update(|s| (s.phase, s.message) = (Phase::Idle, Some((format!("{e:#}"), true))));
            }
        }
    }

    fn cancel_job(&mut self) {
        if let Some(j) = self.job.take() {
            j.abort();
        }
    }

    async fn tick(&mut self) {
        if self.link.is_none() {
            return;
        }
        let before = (self.motion.stick(), self.motion.target(), self.motion.limited());
        let cmd = self.motion.tick(Instant::now());
        if before != (self.motion.stick(), self.motion.target(), self.motion.limited()) || cmd.is_some() {
            self.publish_motion();
        }
        if let Some(cmd) = cmd {
            self.transmit(cmd).await;
        }
    }

    async fn transmit(&mut self, cmd: Command) {
        if let Some(link) = &mut self.link
            && let Err(e) = link.send(cmd, &mut self.seq).await
        {
            self.lost(&e);
        }
    }

    fn receive(&mut self, data: &[u8]) {
        for report in self.frames.feed(data).iter().filter_map(|f| f.report()) {
            match report {
                Report::Attitude(a) => {
                    let now = Instant::now();
                    self.motion.set_attitude(a, now);
                    self.update(|s| s.attitude = Some((a, now)));
                }
                Report::Recording(on) => self.update(|s| s.recording = Some(on)),
                Report::Asleep(on) => self.update(|s| s.asleep = Some(on)),
                Report::Battery(v) => self.update(|s| s.battery = Some(v)),
                Report::Param(p, v) => self.update(|s| {
                    s.params.insert(p, v);
                }),
                Report::Reply { ok: true, .. } => {}
                Report::Reply { cset, cid, .. } => self.say(format!("Gimbal hat Befehl {cset:02x}/{cid:02x} abgelehnt"), true),
            }
        }
    }

    fn lost(&mut self, e: &anyhow::Error) {
        self.link = None;
        self.motion.reset();
        self.update(|s| {
            *s = Snapshot {
                found: std::mem::take(&mut s.found),
                message: Some((format!("Verbindung verloren: {e:#}"), true)),
                ..Default::default()
            }
        });
    }

    /// Stops the gimbal, then gives the window a moment to close before the process ends.
    async fn exit(&mut self, code: i32) {
        self.hang_up().await;
        self.update(|s| s.quit = true);
        sleep(Duration::from_secs(1)).await;
        std::process::exit(code);
    }

    /// Neutral frames first, then disconnect.
    async fn hang_up(&mut self) {
        self.cancel_job();
        self.stand_still().await;
        self.link = None;
        self.motion.reset();
        self.update(|s| *s = Snapshot { found: std::mem::take(&mut s.found), message: s.message.take(), ..Default::default() });
    }

    /// Locks movement and waits until all neutral frames are out.
    async fn stand_still(&mut self) {
        if self.motion.armed() {
            self.motion.arm(false);
            while let Some(cmd) = self.motion.tick(Instant::now()) {
                self.transmit(cmd).await;
                if self.link.is_none() {
                    break;
                }
                sleep(TICK).await;
            }
        }
    }
}

async fn recv(link: &mut Option<Link>) -> Result<Vec<u8>> {
    match link {
        Some(l) => l.recv().await,
        None => std::future::pending().await,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn until(e: &Engine, what: &str, f: impl Fn(&Snapshot) -> bool) -> Snapshot {
        let end = Instant::now() + Duration::from_secs(8);
        loop {
            let s = e.snapshot();
            if f(&s) {
                return s;
            }
            assert!(Instant::now() < end, "timeout: {what}, {s:?}");
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    fn simulator() -> Engine {
        let e = Engine::start(|| {});
        e.send(Request::Simulate);
        until(&e, "telemetry", |s| s.attitude.is_some());
        e
    }

    #[test]
    fn starts_locked_and_ignores_movement() {
        let e = simulator();
        e.send(Request::Goto { pan: 40.0, tilt: 0.0, speed: 40.0 });
        until(&e, "refusal", |s| s.message.as_ref().is_some_and(|m| m.1));
        e.send(Request::Do(Command::Center));
        e.send(Request::Velocity([0.5; 3]));
        std::thread::sleep(Duration::from_millis(1300));
        assert_eq!(e.snapshot().attitude.unwrap().0, Attitude::default());
    }

    #[test]
    fn goto_arrives_through_real_frames() {
        let e = simulator();
        e.send(Request::Arm(true));
        e.send(Request::Goto { pan: 40.0, tilt: -20.0, speed: 40.0 });
        let s = until(&e, "arrival", |s| s.attitude.is_some_and(|(a, _)| (a.pan - 40.0).abs() < 0.2));
        assert!((s.attitude.unwrap().0.tilt + 20.0).abs() < 0.2);
    }

    #[test]
    fn stop_ends_a_long_goto_within_about_a_second() {
        let e = simulator();
        e.send(Request::Arm(true));
        e.send(Request::Goto { pan: 170.0, tilt: 0.0, speed: 20.0 });
        std::thread::sleep(Duration::from_millis(1000));
        e.send(Request::Stop);
        std::thread::sleep(Duration::from_millis(2300));
        let a = e.snapshot().attitude.unwrap().0;
        assert!(a.pan > 5.0 && a.pan < 45.0, "{a:?}");
        std::thread::sleep(Duration::from_millis(1100));
        assert_eq!(e.snapshot().attitude.unwrap().0, a);
    }

    #[test]
    fn sleep_locks_movement_and_reports_back() {
        let e = simulator();
        until(&e, "status", |s| s.asleep == Some(false) && s.battery.is_some());
        e.send(Request::Arm(true));
        e.send(Request::Velocity([0.3, 0.0, 0.0]));
        until(&e, "moving", |s| s.stick[0] > 0.0);
        e.send(Request::Do(Command::Sleep(true)));
        until(&e, "asleep", |s| s.asleep == Some(true) && !s.armed && s.stick == [0.0; 3]);
        e.send(Request::Do(Command::Sleep(false)));
        until(&e, "awake", |s| s.asleep == Some(false) && !s.armed);
    }

    #[test]
    fn recording_is_reported_and_disconnect_locks() {
        let e = simulator();
        e.send(Request::Do(Command::VideoStart));
        until(&e, "recording", |s| s.recording == Some(true));
        e.send(Request::Arm(true));
        until(&e, "armed", |s| s.armed);
        e.send(Request::Disconnect);
        until(&e, "idle", |s| s.phase == Phase::Idle && !s.armed);
    }
}
