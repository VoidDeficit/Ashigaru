//! Live picture from the camera on the gimbal. The gimbal itself carries no video, so the picture comes over a second
//! connection: as a video device (webcam mode, HDMI grabber), through libgphoto2 (PC remote mode), or over Wi-Fi (Sony).
//! Pictures stay in memory; nothing here stores or sends them, and no camera is opened until the user picks it.

use crate::{
    seek::{Action, Seeker, Target},
    sony::{self, Prop},
    wifi,
};
use anyhow::{Context as _, Result, bail, ensure};
use eframe::egui::{Color32, ColorImage};
use std::{
    fs,
    net::SocketAddr,
    panic::{AssertUnwindSafe, catch_unwind},
    path::PathBuf,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};
use v4l::{
    Device, FourCC,
    buffer::Type,
    frameinterval::FrameIntervalEnum,
    framesize::FrameSizeEnum,
    io::{mmap, traits::CaptureStream},
    video::{Capture, capture::Parameters},
};
use zune_jpeg::{
    JpegDecoder,
    zune_core::{bytestream::ZCursor, colorspace::ColorSpace, options::DecoderOptions},
};

/// Without a new picture for this long, the shown one no longer counts as live.
pub const MAX_AGE: Duration = Duration::from_millis(1500);
const PATIENCE: Duration = Duration::from_secs(5);

#[derive(Debug, Clone, PartialEq)]
pub enum Source {
    Video { path: PathBuf, name: String },
    Remote { model: String, port: String },
    Wifi { address: SocketAddr, id: [u8; 16] },
    Pattern,
}

impl Source {
    pub fn name(&self) -> &str {
        match self {
            Source::Video { name, .. } => name,
            Source::Remote { model, .. } => model,
            Source::Wifi { .. } => "Sony über WLAN",
            Source::Pattern => "Testbild",
        }
    }

    pub fn about(&self) -> String {
        match self {
            Source::Video { path, .. } => format!("Videogerät {}", path.display()),
            Source::Remote { .. } => "USB-Fernsteuerung".into(),
            Source::Wifi { address, .. } => format!("WLAN, {}", address.ip()),
            Source::Pattern => "Künstliches Bild, keine Kamera".into(),
        }
    }

    /// Plugged in, but in a mode that only gives access to the memory card.
    pub fn wrong_mode(&self) -> bool {
        matches!(self, Source::Remote { model, .. } if model.contains("MTP mode"))
    }
}

/// Lists cameras without opening any of them.
pub fn sources() -> Vec<Source> {
    let mut list = Vec::new();
    let mut nodes: Vec<_> = fs::read_dir("/sys/class/video4linux").into_iter().flatten().flatten().map(|e| e.path()).collect();
    nodes.sort();
    for node in nodes {
        let read = |file| fs::read_to_string(node.join(file)).unwrap_or_default().trim().to_owned();
        // Further nodes of the same camera carry metadata, not pictures.
        if read("index") == "0"
            && let Some(file) = node.file_name()
        {
            let name = read("name").trim_end_matches(':').to_owned();
            list.push(Source::Video { path: PathBuf::from("/dev").join(file), name });
        }
    }
    match gphoto2::Context::new().and_then(|c| c.list_cameras().wait()) {
        Ok(found) => list.extend(
            found.filter(|c| c.port.starts_with("usb:")).map(|c| Source::Remote { model: c.model.clone(), port: c.port.clone() }),
        ),
        Err(e) => eprintln!("USB-Kameras nicht lesbar: {e}"),
    }
    list
}

#[derive(Clone, Default)]
pub struct View {
    pub image: Option<Arc<ColorImage>>,
    /// Counts up with every picture.
    pub serial: u64,
    pub seen: Option<Instant>,
    pub fps: f32,
    /// Set once the camera has stopped for good.
    pub error: Option<String>,
    /// Settings, for cameras that report them. Sorted like `sony::KNOWN`.
    pub settings: Vec<Prop>,
    /// The camera refused the last change.
    pub refused: Option<String>,
    /// Zoom or focus on its way to this position.
    pub seeking: Option<Target>,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Order {
    Set(u16, i64),
    Step(u16, bool),
    /// Manual focus: -7 (near) to 7 (far).
    Focus(i16),
}

/// What the window wants from the camera. The zoom only keeps running while it is asked for again and again.
#[derive(Default)]
struct Wishes {
    orders: Vec<Order>,
    /// A new target for the position bars. `Some(None)` cancels.
    seek: Option<Option<Target>>,
    /// Direction and until when.
    zoom: (i8, Option<Instant>),
}

/// The zoom stops when the window has not asked for it again within this time.
const ZOOM_DEADMAN: Duration = Duration::from_millis(300);

pub struct Camera {
    pub source: Source,
    view: Arc<Mutex<View>>,
    wishes: Arc<Mutex<Wishes>>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl Camera {
    pub fn open(source: Source, wake: impl Fn() + Send + 'static) -> Self {
        let view = Arc::new(Mutex::new(View::default()));
        let stop = Arc::new(AtomicBool::new(false));
        let wishes = Arc::new(Mutex::new(Wishes::default()));
        let mut out = Output { view: view.clone(), wishes: wishes.clone(), stop: stop.clone(), wake: Box::new(wake) };
        let from = source.clone();
        let thread = thread::spawn(move || {
            // The capture library panics when a camera vanishes at a bad moment. That must not go unnoticed.
            let result = catch_unwind(AssertUnwindSafe(|| match &from {
                Source::Video { path, .. } => video(path, &mut out),
                Source::Remote { model, port } => remote(model, port, &mut out),
                Source::Wifi { address, id } => wireless(*address, *id, &mut out),
                Source::Pattern => pattern(&mut out),
            }))
            .unwrap_or_else(|_| bail!("Verbindung zur Kamera abgebrochen."));
            if let Err(e) = result {
                out.view.lock().unwrap().error = Some(format!("{e:#}"));
            }
            (out.wake)();
        });
        Camera { source, view, wishes, stop, thread: Some(thread) }
    }

    pub fn order(&self, o: Order) {
        self.wishes.lock().unwrap().orders.push(o);
    }

    /// Call every frame while the zoom key is held: positive in, negative out, the size is the speed level.
    pub fn zoom(&self, level: i8) {
        self.wishes.lock().unwrap().zoom = (level, Some(Instant::now() + ZOOM_DEADMAN));
    }

    /// One notch of the mouse wheel: zooms a little further, notches add up (at most one second ahead).
    pub fn zoom_notch(&self, level: i8, length: Duration) {
        let now = Instant::now();
        let mut w = self.wishes.lock().unwrap();
        let from = match w.zoom {
            (d, Some(until)) if d.signum() == level.signum() && until > now => until,
            _ => now,
        };
        w.zoom = (level, Some((from + length).min(now + Duration::from_secs(1))));
    }

    /// Drives zoom or focus to a reported position. Any manual zoom or focus cancels it.
    pub fn seek(&self, target: Option<Target>) {
        self.wishes.lock().unwrap().seek = Some(target);
    }

    pub fn view(&self) -> View {
        self.view.lock().unwrap().clone()
    }
}

impl Drop for Camera {
    /// Gives the thread a moment to close the camera properly, but never blocks the window for long.
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        let end = Instant::now() + Duration::from_millis(400);
        while self.thread.as_ref().is_some_and(|t| !t.is_finished()) && Instant::now() < end {
            thread::sleep(Duration::from_millis(5));
        }
    }
}

struct Output {
    view: Arc<Mutex<View>>,
    wishes: Arc<Mutex<Wishes>>,
    stop: Arc<AtomicBool>,
    wake: Box<dyn Fn() + Send>,
}

impl Output {
    fn running(&self) -> bool {
        !self.stop.load(Ordering::Relaxed)
    }

    fn show(&mut self, image: ColorImage) {
        let mut v = self.view.lock().unwrap();
        let now = Instant::now();
        if let Some(last) = v.seen.replace(now) {
            let fps = 1.0 / (now - last).as_secs_f32().max(0.001);
            v.fps = if v.fps == 0.0 { fps } else { v.fps * 0.9 + fps * 0.1 };
        }
        v.image = Some(Arc::new(image));
        v.serial += 1;
        drop(v);
        (self.wake)();
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
struct Mode {
    code: [u8; 4],
    width: u32,
    height: u32,
    fps: f32,
}

/// Smooth first, then as large as possible up to Full HD.
fn best(modes: &[Mode]) -> Option<Mode> {
    let rank = |m: &Mode| {
        let area = i64::from(m.width) * i64::from(m.height);
        let fits = area <= 1920 * 1088;
        (m.fps >= 23.0, fits, if fits { area } else { -area }, m.fps.min(30.0) as i64)
    };
    let known = modes.iter().filter(|m| matches!(&m.code, b"MJPG" | b"JPEG" | b"YUYV" | b"NV12"));
    known.max_by_key(|m| rank(m)).copied()
}

fn modes(dev: &Device) -> Result<Vec<Mode>> {
    let mut list = Vec::new();
    for f in dev.enum_formats()? {
        for s in dev.enum_framesizes(f.fourcc).unwrap_or_default() {
            let (width, height) = match s.size {
                FrameSizeEnum::Discrete(d) => (d.width, d.height),
                FrameSizeEnum::Stepwise(s) if s.max_width >= 1920 && s.max_height >= 1080 => (1920, 1080),
                FrameSizeEnum::Stepwise(s) => (s.max_width, s.max_height),
            };
            let rates = dev.enum_frameintervals(f.fourcc, width, height).unwrap_or_default();
            let fps = rates.into_iter().map(|i| {
                let t = match i.interval {
                    FrameIntervalEnum::Discrete(t) => t,
                    FrameIntervalEnum::Stepwise(s) => s.min,
                };
                t.denominator as f32 / t.numerator.max(1) as f32
            });
            // Drivers may keep quiet about the rate; assume a usual one then.
            let fps = fps.reduce(f32::max).unwrap_or(30.0);
            list.push(Mode { code: f.fourcc.repr, width, height, fps });
        }
    }
    Ok(list)
}

fn video(path: &PathBuf, out: &mut Output) -> Result<()> {
    let dev = Device::with_path(path).context("Kamera lässt sich nicht öffnen")?;
    let mut format = dev.format().context("Das Gerät liefert kein Bild")?;
    if let Some(m) = best(&modes(&dev)?) {
        (format.width, format.height, format.fourcc) = (m.width, m.height, FourCC::new(&m.code));
        format = dev.set_format(&format).context("Die Kamera wird schon von einem anderen Programm benutzt")?;
        // Not every driver lets us choose the rate. The picture works anyway.
        dev.set_params(&Parameters::with_fps(m.fps.clamp(1.0, 30.0).round() as u32)).ok();
    }
    let mut stream = mmap::Stream::with_buffers(&dev, Type::VideoCapture, 3)
        .context("Die Kamera wird schon von einem anderen Programm benutzt")?;
    stream.set_timeout(PATIENCE);
    let (w, h, stride) = (format.width as usize, format.height as usize, format.stride as usize);
    let mut good = Instant::now();
    while out.running() {
        let (data, meta) = stream.next().context("Die Kamera liefert kein Bild mehr")?;
        let data = &data[..(meta.bytesused as usize).min(data.len())];
        let image = match &format.fourcc.repr {
            b"MJPG" | b"JPEG" => jpeg(data),
            b"YUYV" => yuyv(data, w, h, stride),
            b"NV12" => nv12(data, w, h, stride),
            _ => bail!("Bildformat {} wird nicht unterstützt.", format.fourcc),
        };
        // Single damaged pictures are normal right after the start.
        if let Some(image) = image {
            good = Instant::now();
            out.show(image);
        } else if good.elapsed() > PATIENCE {
            bail!("Die Kamera liefert nur beschädigte Bilder.");
        }
    }
    Ok(())
}

/// Only asks for preview pictures. Never changes settings and never triggers the shutter.
fn remote(model: &str, port: &str, out: &mut Output) -> Result<()> {
    let context = gphoto2::Context::new()?;
    let found = context.list_cameras().wait()?.find(|c| c.model == model && c.port == port);
    let camera = context
        .get_camera(&found.context("Die Kamera ist nicht mehr angeschlossen")?)
        .wait()
        .context("Kamera lässt sich nicht öffnen. Vielleicht benutzt sie gerade der Dateimanager")?;
    let mut good = Instant::now();
    while out.running() {
        let picture = camera.capture_preview().wait().and_then(|f| f.get_data(&context).wait());
        let error = match picture.map(|data| jpeg(&data)) {
            Ok(Some(image)) => {
                good = Instant::now();
                out.show(image);
                continue;
            }
            Ok(None) => "unlesbares Bild".to_owned(),
            Err(e) => e.to_string(),
        };
        // Sony cameras need a moment before the first preview.
        if good.elapsed() > PATIENCE {
            bail!("Die Kamera liefert kein Livebild ({error}).");
        }
        thread::sleep(Duration::from_millis(50));
    }
    Ok(())
}

fn wireless(address: SocketAddr, id: [u8; 16], out: &mut Output) -> Result<()> {
    let stop = out.stop.clone();
    let running = || !stop.load(Ordering::Relaxed);
    let mut session = wifi::Session::open(address, id, &running)?;
    let mut good = Instant::now();
    let (mut zooming, mut asked) = (0i8, Instant::now() - Duration::from_secs(9));
    let mut seeker: Option<Seeker> = None;
    // The seeker's own zoom pulse: level and until when.
    let mut pulse: Option<(i8, Instant)> = None;
    let result = (|| {
        while running() {
            // Settings: all at first, then whatever changed, once a second or right after a change.
            let every = if seeker.is_some() { Duration::from_millis(150) } else { Duration::from_secs(1) };
            if asked.elapsed() > every {
                asked = Instant::now();
                let changed = session.settings()?;
                let mut v = out.view.lock().unwrap();
                for p in changed {
                    match v.settings.iter_mut().find(|q| q.code == p.code) {
                        Some(q) => *q = p,
                        None => v.settings.push(p),
                    }
                }
                // Known ones in our order, the rest after them by code. Unknown ones are only shown.
                v.settings.sort_by_key(|p| (sony::KNOWN.iter().position(|k| k.code == p.code).unwrap_or(usize::MAX), p.code));
            }
            let (orders, mut zoom, seek) = {
                let mut w = out.wishes.lock().unwrap();
                let fresh = w.zoom.1.is_some_and(|until| until > Instant::now());
                (std::mem::take(&mut w.orders), if fresh { w.zoom.0 } else { 0 }, w.seek.take())
            };
            // Hands on the zoom or focus take over from the bar.
            let manual = zoom != 0 || orders.iter().any(|o| matches!(o, Order::Focus(_)));
            if let Some(target) = seek {
                seeker = target.map(Seeker::new);
                pulse = None;
            } else if manual && seeker.is_some() {
                seeker = None;
                pulse = None;
            }
            if let Some(s) = &mut seeker {
                let reading = {
                    let v = out.view.lock().unwrap();
                    let value = |code| v.settings.iter().find(|p| p.code == code).map(|p| p.value);
                    match s.target {
                        Target::Zoom(_) => value(sony::ZOOM_BAR).map(sony::bar),
                        Target::Focus(_) => value(sony::FOCUS_POSITION),
                    }
                };
                match s.next(reading, Instant::now()) {
                    Action::Wait => {}
                    Action::Zoom(level, length) => pulse = Some((level, Instant::now() + length)),
                    Action::Focus(step) => {
                        out.view.lock().unwrap().refused = session.focus(step).err().map(|e| format!("{e:#}"));
                    }
                    Action::Done(problem) => {
                        seeker = None;
                        out.view.lock().unwrap().refused = problem;
                    }
                }
            }
            out.view.lock().unwrap().seeking = seeker.as_ref().map(|s| s.target);
            if let Some((level, until)) = pulse {
                if Instant::now() < until && zoom == 0 {
                    zoom = level;
                } else {
                    pulse = None;
                }
            }
            for order in orders {
                if let Order::Focus(step) = order {
                    out.view.lock().unwrap().refused = session.focus(step).err().map(|e| format!("{e:#}"));
                    continue;
                }
                let prop = out
                    .view
                    .lock()
                    .unwrap()
                    .settings
                    .iter()
                    .find(|p| {
                        p.code
                            == match order {
                                Order::Set(c, _) | Order::Step(c, _) => c,
                                Order::Focus(_) => 0,
                            }
                    })
                    .cloned();
                let result = match (order, prop) {
                    (Order::Set(_, v), Some(p)) => session.set(&p, v),
                    (Order::Step(_, up), Some(p)) => session.step(&p, up),
                    (Order::Focus(_), _) => unreachable!("handled above"),
                    (_, None) => Err(anyhow::anyhow!("Die Kamera kennt diese Einstellung nicht")),
                };
                out.view.lock().unwrap().refused = result.err().map(|e| format!("{e:#}"));
                asked = Instant::now() - Duration::from_secs(9);
            }
            // Never faster than the camera says it can. Without a report only the slowest level.
            let fastest = {
                let v = out.view.lock().unwrap();
                v.settings
                    .iter()
                    .find(|p| p.code == sony::ZOOM_SPEED)
                    .and_then(|p| p.range)
                    .map_or(1, |(_, high, _)| high.clamp(1, 8))
            };
            let zoom = zoom.signum() * zoom.unsigned_abs().min(fastest as u8) as i8;
            if zoom != zooming {
                session.zoom(zoom)?;
                zooming = zoom;
            }
            if let Some(image) = session.picture()?.and_then(|data| jpeg(&data)) {
                good = Instant::now();
                out.show(image);
            } else {
                ensure!(good.elapsed() < PATIENCE, "Die Kamera liefert kein Livebild.");
                thread::sleep(Duration::from_millis(20));
            }
        }
        Ok(())
    })();
    // Never leave the zoom running.
    if zooming != 0 {
        session.zoom(0).ok();
    }
    result
}

/// Moving colour bars for the simulator and the tests.
fn pattern(out: &mut Output) -> Result<()> {
    const BARS: [[u8; 3]; 6] = [[200, 190, 170], [190, 170, 60], [60, 160, 170], [70, 150, 80], [160, 70, 130], [60, 80, 160]];
    let mut n = 0;
    while out.running() {
        let pixel = |i: usize| {
            let (x, y) = (i % 640, i / 640);
            let [r, g, b] = if y > 300 { [(x * 255 / 640) as u8; 3] } else { BARS[(x + n) / 107 % 6] };
            Color32::from_rgb(r, g, b)
        };
        out.show(ColorImage::new([640, 360], (0..640 * 360).map(pixel).collect()));
        n += 4;
        thread::sleep(Duration::from_millis(33));
    }
    Ok(())
}

fn jpeg(data: &[u8]) -> Option<ColorImage> {
    let options = DecoderOptions::default().jpeg_set_out_colorspace(ColorSpace::RGBA);
    let mut decoder = JpegDecoder::new_with_options(ZCursor::new(data), options);
    let pixels = decoder.decode().ok()?;
    let (w, h) = decoder.dimensions()?;
    (pixels.len() == w * h * 4).then(|| ColorImage::from_rgba_unmultiplied([w, h], &pixels))
}

/// BT.601, limited range.
fn rgb(y: u8, u: u8, v: u8) -> Color32 {
    let (y, u, v) = (298 * (i32::from(y) - 16), i32::from(u) - 128, i32::from(v) - 128);
    let c = |v: i32| ((v + 128) >> 8).clamp(0, 255) as u8;
    Color32::from_rgb(c(y + 409 * v), c(y - 100 * u - 208 * v), c(y + 516 * u))
}

fn yuyv(data: &[u8], w: usize, h: usize, stride: usize) -> Option<ColorImage> {
    let stride = stride.max(w * 2);
    if w == 0 || h == 0 || !w.is_multiple_of(2) || data.len() < stride * (h - 1) + w * 2 {
        return None;
    }
    let mut pixels = Vec::with_capacity(w * h);
    for line in data.chunks(stride).take(h) {
        pixels.extend(line[..w * 2].as_chunks::<4>().0.iter().flat_map(|p| [rgb(p[0], p[1], p[3]), rgb(p[2], p[1], p[3])]));
    }
    Some(ColorImage::new([w, h], pixels))
}

fn nv12(data: &[u8], w: usize, h: usize, stride: usize) -> Option<ColorImage> {
    let stride = stride.max(w);
    if w == 0 || h == 0 || !w.is_multiple_of(2) || !h.is_multiple_of(2) || data.len() < stride * h + stride * (h / 2 - 1) + w {
        return None;
    }
    let (luma, chroma) = data.split_at(stride * h);
    let mut pixels = Vec::with_capacity(w * h);
    for row in 0..h {
        let (y, uv) = (&luma[row * stride..][..w], &chroma[row / 2 * stride..][..w]);
        pixels.extend((0..w).map(|x| rgb(y[x], uv[x & !1], uv[x | 1])));
    }
    Some(ColorImage::new([w, h], pixels))
}

#[cfg(test)]
mod tests {
    use super::*;

    const RED: [u8; 3] = [81, 90, 240]; // Y, U, V

    fn is_red(c: Color32) -> bool {
        c.r() > 245 && c.g() < 10 && c.b() < 10
    }

    #[test]
    fn raw_formats_with_padding() {
        let [y, u, v] = RED;
        let line = [y, u, y, v, y, u, y, v, 0, 0]; // 4 pixels, 2 bytes padding
        let image = yuyv(&line.repeat(2), 4, 2, 10).unwrap();
        assert!(image.resolution() == [4, 2] && image.pixels().iter().all(|c| is_red(*c)));

        let data = [[y, y, y, y, 0], [y, y, y, y, 0], [u, v, u, v, 0]].concat();
        let image = nv12(&data, 4, 2, 5).unwrap();
        assert!(image.resolution() == [4, 2] && image.pixels().iter().all(|c| is_red(*c)));
    }

    #[test]
    fn damaged_pictures_are_skipped() {
        assert!(yuyv(&[0; 15], 4, 2, 8).is_none());
        assert!(nv12(&[0; 11], 4, 2, 4).is_none());
        assert!(yuyv(&[], 0, 0, 0).is_none());
        assert!(jpeg(b"\xff\xd8 no picture").is_none());
        assert!(jpeg(&[]).is_none());
    }

    #[test]
    fn decodes_jpeg() {
        let image = jpeg(include_bytes!("../assets/test.jpg")).unwrap();
        assert_eq!(image.resolution(), [32, 16]);
        assert!(image.pixels()[0].r() > 230 && image.pixels()[0].g() < 30);
    }

    #[test]
    fn prefers_smooth_then_large() {
        let m = |code: &[u8; 4], width, height, fps| Mode { code: *code, width, height, fps };
        let hd = m(b"MJPG", 1280, 720, 30.0);
        assert_eq!(best(&[m(b"YUYV", 640, 480, 30.0), m(b"YUYV", 1280, 720, 10.0), hd, m(b"H264", 1920, 1080, 30.0)]), Some(hd));
        let full = m(b"NV12", 1920, 1080, 60.0);
        assert_eq!(best(&[m(b"MJPG", 3840, 2160, 30.0), hd, full]), Some(full));
        assert_eq!(best(&[m(b"H264", 1920, 1080, 30.0)]), None);
    }

    #[test]
    fn storage_mode_is_recognised() {
        let sony = |model: &str| Source::Remote { model: model.into(), port: "usb:001,002".into() };
        assert!(sony("Sony ZV-E10 (MTP mode)").wrong_mode());
        assert!(!sony("Sony ZV-E10 (Control)").wrong_mode());
    }

    #[test]
    fn zoom_stops_when_the_window_stops_asking() {
        let (address, log) = wifi::tests::fake_camera(true);
        let cam = Camera::open(Source::Wifi { address, id: [7; 16] }, || {});
        let end = Instant::now() + Duration::from_secs(5);
        while cam.view().settings.is_empty() {
            assert!(Instant::now() < end);
            thread::sleep(Duration::from_millis(5));
        }
        cam.order(Order::Set(sony::ZOOM_SETTING, 4));
        cam.order(Order::Set(0xD25A, 1)); // not ours to change
        for _ in 0..10 {
            cam.zoom(1);
            thread::sleep(Duration::from_millis(30));
        }
        thread::sleep(Duration::from_millis(600)); // no more asking
        assert!(cam.view().refused.is_some());
        drop(cam);
        let log = log.recv_timeout(Duration::from_secs(5)).unwrap();
        let writes: Vec<_> =
            log.iter().filter(|(op, ..)| matches!(op, 0x9205 | 0x9207)).map(|(op, p, d)| (*op, p[0], d.clone())).collect();
        assert_eq!(writes, [(0x9205, 0x5F, vec![4]), (0x9207, 0xDD, vec![1]), (0x9207, 0xDD, vec![0])]);
    }

    #[test]
    fn shows_wifi_pictures() {
        let (address, log) = wifi::tests::fake_camera(true);
        let cam = Camera::open(Source::Wifi { address, id: [7; 16] }, || {});
        let end = Instant::now() + Duration::from_secs(5);
        while cam.view().serial < 3 {
            assert!(Instant::now() < end, "{:?}", cam.view().error);
            thread::sleep(Duration::from_millis(5));
        }
        assert_eq!(cam.view().image.unwrap().resolution(), [32, 16]);
        drop(cam);
        assert_eq!(log.recv_timeout(Duration::from_secs(5)).unwrap().last().unwrap().0, 0x1003);
    }

    #[test]
    fn missing_device_reports_an_error() {
        let cam = Camera::open(Source::Video { path: "/dev/video-missing".into(), name: "x".into() }, || {});
        let end = Instant::now() + Duration::from_secs(3);
        while cam.view().error.is_none() {
            assert!(Instant::now() < end);
            thread::sleep(Duration::from_millis(5));
        }
        assert!(cam.view().image.is_none());
    }
}
