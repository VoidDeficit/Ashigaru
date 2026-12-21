//! The window. Shows the engine's snapshot and turns input into requests; no gimbal logic in here.

use crate::{
    camera::{self, Camera, Order, Source},
    engine::{Engine, Phase, Request, Snapshot},
    motion::{MAX_ATTITUDE_AGE, MAX_STICK, NARROWEST, Rules, SPEED_RANGE, WIDEST},
    protocol::{Attitude, Command, LEVELS, Param},
    seek::Target,
    settings::Settings,
    sony::{self, Kind, Prop},
    track::{Follow, Tracker},
    wifi,
};
use eframe::egui::{
    self, Align, Align2, Button, Color32, CornerRadius, CursorIcon, FontFamily, FontId, Frame, Key, Layout, Margin, Painter,
    Pos2, Rect, Response, RichText, Role, Sense, Shape, Slider, Stroke, StrokeKind, Ui, Vec2, WidgetInfo, pos2, vec2,
};
use std::sync::{Arc, Mutex};

// Indigo-dyed cloth, washi paper, and vermilion lacquer that is reserved for "stop" and "recording".
const INK: Color32 = Color32::from_rgb(19, 25, 37);
const CLOTH: Color32 = Color32::from_rgb(28, 37, 53);
const FOLD: Color32 = Color32::from_rgb(41, 53, 74);
const SEAM: Color32 = Color32::from_rgb(62, 78, 105);
const WASHI: Color32 = Color32::from_rgb(236, 231, 219);
const FADED: Color32 = Color32::from_rgb(157, 169, 188);
const VERMILION: Color32 = Color32::from_rgb(200, 58, 36);
const BLUSH: Color32 = Color32::from_rgb(255, 158, 138);
const BRASS: Color32 = Color32::from_rgb(233, 181, 88);

#[derive(Clone, Default)]
enum Search {
    #[default]
    Idle,
    Running,
    Done(Result<Vec<std::net::Ipv4Addr>, String>),
}

/// Width of the control column.
const SIDE: f32 = 300.0;

pub fn run(simulate: bool) -> anyhow::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("Ashigaru")
            .with_app_id("ashigaru")
            .with_inner_size([1280.0, 800.0])
            .with_min_inner_size([920.0, 660.0]),
        ..Default::default()
    };
    eframe::run_native("ashigaru", options, Box::new(move |cc| Ok(Box::new(App::new(&cc.egui_ctx, Settings::load(), simulate)))))
        .map_err(|e| anyhow::anyhow!("Fenster lässt sich nicht öffnen: {e}"))
}

pub struct App {
    engine: Engine,
    /// Sony's Bluetooth remote, started on first use.
    remote: Option<crate::remote::Remote>,
    settings: Settings,
    saved: Settings,
    aim: Option<(f32, f32)>,
    driving: bool,
    settings_open: bool,
    /// What the engine was told last.
    rules: Option<Rules>,
    /// Asked to put the motors to sleep (true) or wake them, waiting for confirmation.
    confirm_sleep: Option<bool>,
    auto_connect: bool,
    /// Only the picture and the stop bar, in full screen.
    large: bool,
    camera: Option<Camera>,
    /// The window with all camera settings.
    camera_settings: bool,
    camera_filter: String,
    /// Following a marked part of the picture.
    tracker: Option<Tracker>,
    /// The next pull on the picture marks what to follow.
    picking: bool,
    /// The frame being pulled open.
    pick: Option<Rect>,
    /// Picture the tracker saw last, and since when the target is out of sight.
    track_serial: u64,
    lost_since: Option<std::time::Instant>,
    /// Smoothed follower stick.
    follow_v: [f32; 2],
    track_note: Option<String>,
    /// Where the zoom and focus bars were pulled to, while getting there.
    precise: [Option<f32>; 2],
    /// Mouse wheel turned over the picture, not yet sent: zoom, focus.
    wheel: [f32; 2],
    /// Which picture of the camera the texture holds.
    texture: Option<(u64, egui::TextureHandle)>,
    /// None while the search is running.
    sources: Arc<Mutex<Option<Vec<Source>>>>,
    wifi: Arc<Mutex<Search>>,
    /// Adds the test picture to the camera list.
    simulate: bool,
}

impl App {
    pub fn new(ctx: &egui::Context, settings: Settings, simulate: bool) -> Self {
        style(ctx);
        let wake = ctx.clone();
        let engine = Engine::start(move || wake.request_repaint());
        engine.send(if simulate { Request::Simulate } else { Request::Scan });
        let auto_connect = settings.auto_connect && !simulate;
        let mut app = App::with(engine, settings, auto_connect);
        app.simulate = simulate;
        if !simulate {
            let wake = ctx.clone();
            let remote = crate::remote::Remote::start(move || wake.request_repaint());
            remote.watch();
            app.remote = Some(remote);
        }
        app.search(ctx);
        if app.settings.auto_camera
            && !simulate
            && let (Ok(ip), Some(id)) = (app.settings.camera_host.trim().parse::<std::net::Ipv4Addr>(), app.settings.camera_id)
        {
            app.open(ctx, Source::Wifi { address: (ip, wifi::PORT).into(), id });
        }
        app
    }

    fn with(engine: Engine, settings: Settings, auto_connect: bool) -> Self {
        App {
            engine,
            remote: None,
            saved: settings.clone(),
            settings,
            aim: None,
            driving: false,
            settings_open: false,
            rules: None,
            confirm_sleep: None,
            auto_connect,
            large: false,
            camera: None,
            camera_settings: false,
            camera_filter: String::new(),
            tracker: None,
            picking: false,
            pick: None,
            track_serial: 0,
            lost_since: None,
            follow_v: [0.0; 2],
            track_note: None,
            precise: [None; 2],
            wheel: [0.0; 2],
            texture: None,
            sources: Arc::default(),
            wifi: Arc::default(),
            simulate: false,
        }
    }

    fn connect(&mut self, f: &crate::link::Found) {
        self.auto_connect = false;
        self.settings.last_gimbal = Some(f.address.to_string());
        self.engine.send(Request::Connect(f.clone()));
    }
}

impl eframe::App for App {
    fn ui(&mut self, ui: &mut Ui, _: &mut eframe::Frame) {
        let s = self.engine.snapshot();
        if s.quit {
            ui.ctx().send_viewport_cmd(egui::ViewportCommand::Close);
        }
        let connected = matches!(s.phase, Phase::Connected(_));
        if !connected {
            self.aim = None;
            self.driving = false;
            self.confirm_sleep = None;
        }
        // Only right after the start, and only to the gimbal the user picked before.
        if self.auto_connect && s.scanned && s.phase == Phase::Idle {
            self.auto_connect = false;
            if let Some(f) = s.found.iter().find(|f| Some(f.address.to_string()) == self.settings.last_gimbal) {
                self.connect(f);
            }
        }
        if self.rules != Some(self.settings.rules) {
            self.rules = Some(self.settings.rules);
            self.engine.send(Request::Rules(self.settings.rules));
        }
        let mut v = if connected { self.keys(ui.ctx()) } else { [0.0; 3] };
        if ui.ctx().input(|i| i.key_pressed(Key::F) && !i.modifiers.any()) && !ui.ctx().text_edit_focused() {
            self.enlarge(ui.ctx(), !self.large);
        }

        let edge = |top, bottom| Frame::new().fill(INK).inner_margin(Margin { left: 16, right: 16, top, bottom });
        if !self.large {
            egui::Panel::top("head").frame(edge(8, 8)).show_separator_line(false).show(ui, |ui| self.head(ui, &s));
        }
        if connected {
            egui::Panel::bottom("actions").frame(edge(10, 14)).show_separator_line(false).show(ui, |ui| self.actions(ui, &s));
        }
        if !self.large {
            egui::Panel::right("side")
                .exact_size(SIDE + 16.0)
                .resizable(false)
                .show_separator_line(false)
                .frame(Frame::new().fill(INK).inner_margin(Margin { left: 0, right: 16, top: 0, bottom: 0 }))
                .show(ui, |ui| {
                    egui::ScrollArea::vertical()
                        .id_salt("side")
                        .auto_shrink(false)
                        .show(ui, |ui| if connected { self.controls(ui, &s, &mut v) } else { self.gimbals(ui, &s) })
                });
        }
        let frame = if self.large { Frame::new().fill(Color32::BLACK) } else { edge(0, if connected { 0 } else { 16 }) };
        egui::CentralPanel::default().frame(frame).show(ui, |ui| {
            if self.settings_open {
                self.preferences(ui, &s);
                return;
            }
            let lens = self.camera.as_ref().is_some_and(|c| !c.view().settings.is_empty());
            if lens && self.camera_settings && !self.large {
                egui::Panel::right("camera page")
                    .default_size(380.0)
                    .size_range(300.0..=620.0)
                    .frame(Frame::new().fill(INK).inner_margin(Margin { left: 12, right: 0, top: 0, bottom: 0 }))
                    .show(ui, |ui| self.camera_page(ui));
            }
            let remote = !lens && self.remote.as_ref().is_some_and(|r| r.view().connected());
            // Bottom up: the bars take the room they need, the picture takes the rest.
            ui.with_layout(Layout::bottom_up(Align::Min), |ui| {
                if !self.large {
                    ui.allocate_ui_with_layout(vec2(ui.available_width(), 40.0), Layout::left_to_right(Align::Center), |ui| {
                        self.tools(ui, &s)
                    });
                }
                if lens {
                    self.lens(ui);
                } else if remote {
                    self.remote_bar(ui);
                }
                let (rect, _) = ui.allocate_exact_size(ui.available_size(), Sense::hover());
                // The picture area and the camera list read top down again.
                let mut inner = ui.new_child(egui::UiBuilder::new().max_rect(rect).layout(Layout::top_down(Align::Min)));
                self.picture(&mut inner, rect, &s, &mut v);
            });
        });
        self.drive(ui.ctx(), &s, v);

        if self.settings != self.saved && !ui.input(|i| i.pointer.any_down()) {
            self.settings.save();
            self.saved = self.settings.clone();
        }
    }
}

impl Drop for App {
    /// A change right before closing must not get lost.
    fn drop(&mut self) {
        if self.settings != self.saved {
            self.settings.save();
        }
    }
}

impl App {
    fn stop(&mut self) {
        // Stopping also ends following.
        self.end_follow(None);
        self.engine.send(Request::Stop);
        self.aim = None;
        self.driving = false;
    }

    /// Reads the movement keys and takes them away from the widgets, so space can never press a focused button.
    fn keys(&mut self, ctx: &egui::Context) -> [f32; 3] {
        let typing = ctx.text_edit_focused();
        let (halt, focused, v) = ctx.input_mut(|i| {
            // While an address is typed, letters and arrows belong to the text field. Stopping still works.
            let halt = i.key_pressed(Key::Space) || i.key_pressed(Key::Escape);
            let axis = |plus: &[Key], minus: &[Key]| {
                let down = |k: &[Key]| f32::from(k.iter().any(|k| i.key_down(*k)));
                down(plus) - down(minus)
            };
            let v = [
                axis(&[Key::ArrowRight, Key::D], &[Key::ArrowLeft, Key::A]),
                axis(&[Key::ArrowUp, Key::W], &[Key::ArrowDown, Key::S]),
                axis(&[Key::E], &[Key::Q]),
            ];
            i.events.retain(|e| {
                typing
                    || !matches!(
                        e,
                        egui::Event::Key {
                            key: Key::Space | Key::ArrowUp | Key::ArrowDown | Key::ArrowLeft | Key::ArrowRight,
                            ..
                        }
                    )
            });
            (halt, i.focused, if typing || i.modifiers.any() { [0.0; 3] } else { v })
        });
        if halt {
            self.stop();
        }
        if halt || !focused { [0.0; 3] } else { v }
    }

    fn enlarge(&mut self, ctx: &egui::Context, on: bool) {
        self.large = on;
        if on {
            self.settings_open = false;
            self.confirm_sleep = None;
        }
        ctx.send_viewport_cmd(egui::ViewportCommand::Fullscreen(on));
    }

    /// Passes on what the hands do: keys, stick, lever or a drag on the picture.
    fn drive(&mut self, ctx: &egui::Context, s: &Snapshot, v: [f32; 3]) {
        let flip = self.flip();
        let (stick, roll) = (self.settings.stick_limit.min(MAX_STICK), self.settings.roll_limit.min(MAX_STICK));
        let v = [0, 1, 2].map(|i| v[i] * flip[i] * [stick, stick, roll][i]);
        let moving = v != [0.0; 3] && s.armed;
        if moving {
            self.engine.send(Request::Velocity(v));
            self.aim = None;
            // Keeps the deadman fed while the stick is held still.
            ctx.request_repaint_after(std::time::Duration::from_millis(50));
        } else if self.driving {
            self.engine.send(Request::Velocity([0.0; 3]));
        }
        self.driving = moving;
    }

    fn flip(&self) -> [f32; 3] {
        let sign = |on: bool| if on { -1.0 } else { 1.0 };
        [sign(self.settings.invert_pan), sign(self.settings.invert_tilt), sign(self.settings.invert_roll)]
    }

    fn head(&mut self, ui: &mut Ui, s: &Snapshot) {
        ui.horizontal(|ui| {
            ui.set_min_height(36.0);
            ui.label(RichText::new("Ashigaru").size(20.0).color(WASHI));
            ui.add_space(12.0);
            if let Phase::Connected(name) = &s.phase {
                ui.label(RichText::new(if s.simulated { "Simulator, kein echter Gimbal" } else { name }).color(FADED));
                if let Some(battery) = s.battery {
                    ui.label(RichText::new(format!("Akku {battery} %")).color(FADED));
                }
            }
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if matches!(s.phase, Phase::Connected(_)) && ui.button("Gimbal trennen").clicked() {
                    self.engine.send(Request::Disconnect);
                }
                let text = if self.settings_open { "Fertig" } else { "Einstellungen" };
                if ui.button(text).clicked() {
                    self.settings_open = !self.settings_open;
                    self.confirm_sleep = None;
                }
                if let Some((text, error)) = &s.message {
                    ui.add_space(8.0);
                    ui.add(egui::Label::new(RichText::new(text).color(if *error { BLUSH } else { FADED })).truncate());
                }
            });
        });
    }

    /// Recording, photo and stop. In reach in every view.
    fn actions(&mut self, ui: &mut Ui, s: &Snapshot) {
        const HEIGHT: f32 = 48.0;
        ui.horizontal(|ui| {
            let on = s.recording == Some(true);
            let (text, cmd) =
                if on { ("Aufnahme beenden", Command::VideoStop) } else { ("Aufnahme starten", Command::VideoStart) };
            let mut record = Button::new(text);
            if on {
                record = record.stroke(Stroke::new(2.0, VERMILION));
            }
            if ui.add_sized([164.0, HEIGHT], record).clicked() {
                self.engine.send(Request::Do(cmd));
            }
            if s.recording.is_none() && ui.add_sized([164.0, HEIGHT], Button::new("Aufnahme beenden")).clicked() {
                self.engine.send(Request::Do(Command::VideoStop)); // state unknown, so offer both
            }
            if ui.add_sized([124.0, HEIGHT], Button::new("Foto auslösen")).clicked() {
                self.engine.send(Request::Do(Command::Photo));
            }
            if self.large {
                let (text, fill, ink) =
                    if s.armed { ("Bewegung sperren", BRASS, INK) } else { ("Bewegung freigeben", FOLD, WASHI) };
                if ui.add_sized([180.0, HEIGHT], Button::new(RichText::new(text).color(ink)).fill(fill)).clicked() {
                    self.engine.send(Request::Arm(!s.armed));
                }
            }
            // Right-hand side, always in the same place; Space works anywhere.
            ui.add_space((ui.available_width() - 220.0).max(8.0));
            let label = RichText::new("Stopp  ␣").size(17.0).color(Color32::WHITE);
            let stop = ui.add_sized([212.0, HEIGHT], Button::new(label).fill(VERMILION));
            if stop.on_hover_text("Hält den Gimbal sofort an (Leertaste)").clicked() {
                self.stop();
            }
        });
    }

    /// The column while no gimbal is connected.
    fn gimbals(&mut self, ui: &mut Ui, s: &Snapshot) {
        egui::ScrollArea::vertical().id_salt("gimbals").auto_shrink(false).show(ui, |ui| {
            let title = match &s.phase {
                Phase::Scanning => "Suche Gimbal",
                Phase::Connecting(_) => "Verbinde Gimbal",
                _ if s.found.is_empty() && s.scanned => "Kein Gimbal gefunden",
                _ if s.found.is_empty() => "Gimbal verbinden",
                _ => "Welcher Gimbal?",
            };
            let idle = s.phase == Phase::Idle;
            ui.horizontal(|ui| {
                ui.label(RichText::new(title).size(20.0).color(WASHI));
                if !idle {
                    ui.spinner();
                }
            });
            for f in &s.found {
                let note = if f.tested() { "" } else { "\nModell noch nicht getestet" };
                let text = format!("{}\n{}   {} dBm{note}", f.name, f.address, f.rssi);
                if ui.add_enabled(idle, Button::new(text).min_size(vec2(SIDE - 8.0, 56.0)).fill(CLOTH)).clicked() {
                    self.connect(f);
                }
            }
            ui.horizontal(|ui| {
                if !idle {
                    if ui.button("Abbrechen").clicked() {
                        self.engine.send(Request::Disconnect);
                    }
                } else if ui.add(Button::new(RichText::new("Gimbal suchen").color(INK)).fill(WASHI)).clicked() {
                    self.engine.send(Request::Scan);
                }
                if ui.button("Simulator öffnen").clicked() {
                    self.engine.send(Request::Simulate);
                }
            });
            let help = "Für DJI RS und Ronin. Schalte den Gimbal ein und schließe die Ronin-App am Handy, denn er nimmt nur \
                eine Verbindung an.";
            ui.label(RichText::new(help).size(13.0).color(FADED));
        });
    }

    /// The column while a gimbal is connected. Fits without scrolling, so nothing slips away while steering.
    fn controls(&mut self, ui: &mut Ui, s: &Snapshot, v: &mut [f32; 3]) {
        let (text, fill, ink) = if s.armed { ("Bewegung sperren", BRASS, INK) } else { ("Bewegung freigeben", FOLD, WASHI) };
        let arm = Button::new(RichText::new(text).size(17.0).color(ink)).fill(fill);
        if ui.add_sized([SIDE, 44.0], arm).clicked() {
            self.engine.send(Request::Arm(!s.armed));
        }
        ui.add_space(4.0);

        let stale = s.attitude.is_some_and(|(_, seen)| seen.elapsed() > MAX_ATTITUDE_AGE);
        let text = match s.attitude {
            Some(_) if stale => "Lagedaten veraltet".to_owned(),
            Some((a, _)) => format!("P {}  T {}  R {}", deg(a.pan), deg(a.tilt), deg(a.roll)),
            None => "Keine Lagedaten".to_owned(),
        };
        ui.label(RichText::new(text).monospace().color(if stale { BLUSH } else { WASHI }));
        // The rest of the column has a fixed height; the map takes what is left.
        let height = (ui.available_height() - 354.0).clamp(96.0, 180.0);
        let (rect, map) = ui.allocate_exact_size(vec2(SIDE, height), Sense::click_and_drag());
        self.map(ui, rect, &map, s);

        ui.horizontal(|ui| {
            ui.set_min_height(36.0);
            ui.spacing_mut().button_padding = vec2(8.0, 6.0);
            let here = s.attitude.map_or((0.0, 0.0), |(a, _)| (a.pan.round(), a.tilt.round()));
            let (mut pan, mut tilt) = self.aim.unwrap_or(here);
            let mut changed = false;
            let limits = self.settings.rules.limits;
            for (name, value, limit) in [("P", &mut pan, limits[0]), ("T", &mut tilt, limits[1])] {
                let field =
                    egui::DragValue::new(value).range(limit.0..=limit.1).fixed_decimals(0).prefix(format!("{name} ")).suffix("°");
                changed |= ui.add_sized([72.0, 34.0], field).changed();
            }
            if changed {
                self.aim = Some((pan, tilt));
            }
            let go = RichText::new("Anfahren").color(if self.aim.is_some() { BRASS } else { WASHI });
            let ready = self.aim.is_some() && s.armed && s.attitude.is_some();
            if wide(ui, ready, SIDE - 160.0, Button::new(go)) {
                self.go(pan, tilt);
            }
        });
        ui.add_space(4.0);

        let flip = self.flip();
        ui.horizontal(|ui| {
            let ball = pad(ui, s.armed, self.settings.curve, [s.stick[0] * flip[0], s.stick[1] * flip[1]]);
            for (v, d) in v.iter_mut().zip([ball.x, ball.y]) {
                if d != 0.0 {
                    *v = d;
                }
            }
            ui.vertical(|ui| {
                let width = SIDE - PAD - 8.0;
                if wide(ui, s.armed, width, Button::new("Zentrieren")) {
                    self.aim = None;
                    self.engine.send(Request::Do(Command::Center));
                }
                let held = s.limited && s.stick != [0.0; 3] || s.limited && self.driving;
                let hint = if held && stale {
                    "Keine aktuelle Lage. Deine Grenzen halten den Stick an."
                } else if held {
                    "Grenze erreicht."
                } else if s.armed && self.camera.is_some() {
                    "Pfeile oder WASD, Rollen mit Q und E. Oder ziehe im Bild."
                } else if s.armed {
                    "Pfeile oder WASD, Rollen mit Q und E."
                } else {
                    "Der Gimbal steht still, bis du freigibst."
                };
                ui.set_max_width(width);
                ui.label(RichText::new(hint).size(13.0).color(FADED));
            });
        });
        let roll = roll_bar(ui, s.armed, s.stick[2] * flip[2]);
        if roll != 0.0 {
            v[2] = roll;
        }
        ui.add_space(2.0);
        let mut percent = self.settings.stick_limit * 100.0;
        let limit = Slider::new(&mut percent, 5.0..=MAX_STICK * 100.0).step_by(5.0).fixed_decimals(0);
        ui.add(limit.suffix(" %").text("Stick-Tempo"));
        self.settings.stick_limit = percent / 100.0;
        let speed = Slider::new(&mut self.settings.goto_speed, SPEED_RANGE).step_by(1.0).fixed_decimals(0);
        ui.add(speed.suffix(" °/s").text("Ziel-Tempo"));
    }

    /// The row below the picture: saved positions on the left, the picture on the right.
    fn tools(&mut self, ui: &mut Ui, s: &Snapshot) {
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            if ui.button("Großbild (F)").clicked() {
                self.enlarge(ui.ctx(), true);
            }
            let live = self.camera.as_ref().is_some_and(|c| c.view().image.is_some());
            if live {
                let following = self.tracker.is_some() || self.picking;
                let text = if following { "Verfolgung aus" } else { "Person verfolgen" };
                let r = ui.add(Button::new(text).selected(following));
                if r.on_hover_text("Rahmen um eine Person im Bild ziehen, der Gimbal hält sie im Bild. Leertaste stoppt.")
                    .clicked()
                {
                    if following {
                        self.end_follow(None);
                    } else {
                        self.picking = true;
                        self.track_note = None;
                    }
                }
                if let Some(note) = &self.track_note {
                    ui.label(RichText::new(note).size(13.0).color(BLUSH));
                }
            }
            if let Some(camera) = &self.camera {
                let v = camera.view();
                if ui.button("Kamera trennen").clicked() {
                    self.close(ui.ctx());
                } else if v.image.is_some() && v.error.is_none() && ui.available_width() > 420.0 {
                    ui.label(RichText::new(format!("{:.0} Bilder/s", v.fps)).size(13.0).color(FADED));
                }
            }
            if !matches!(s.phase, Phase::Connected(_)) {
                return;
            }
            ui.allocate_ui_with_layout(vec2(ui.available_width(), 36.0), Layout::left_to_right(Align::Center), |ui| {
                let here = s.attitude.map(|(a, _)| (a.pan.round(), a.tilt.round()));
                let new = self.aim.or(here).filter(|p| !self.settings.positions.contains(p));
                let all = self.settings.positions.clone();
                let can_go = s.armed && s.attitude.is_some();
                let mut remove = None;
                // Widths measured from the rendered buttons, with some room to spare.
                const MERKEN: f32 = 150.0;
                const EACH: f32 = 160.0;
                const MORE: f32 = 120.0;
                let free = ui.available_width();
                let list = |ui: &mut Ui, from: usize, remove: &mut Option<usize>, go: &mut Option<(f32, f32)>| {
                    for (i, &(pan, tilt)) in all.iter().enumerate().skip(from) {
                        ui.horizontal(|ui| {
                            let label = RichText::new(format!("{} / {}", whole(pan), whole(tilt))).monospace();
                            if ui.add_enabled(can_go, Button::new(label)).clicked() {
                                *go = Some((pan, tilt));
                                ui.close();
                            }
                            if ui.button("×").on_hover_text("Position löschen").clicked() {
                                *remove = Some(i);
                            }
                        });
                    }
                };
                let mut go = None;
                if free < MERKEN + MORE {
                    // Too narrow for anything else: one menu holds it all.
                    if free >= MORE {
                        ui.menu_button(format!("Positionen ({})", all.len()), |ui| {
                            if ui.add_enabled(new.is_some(), Button::new("Position merken")).clicked() {
                                self.settings.positions.extend(new);
                            }
                            list(ui, 0, &mut remove, &mut go);
                        });
                    }
                } else {
                    if ui.add_enabled(new.is_some(), Button::new("Position merken")).clicked() {
                        self.settings.positions.extend(new);
                    }
                    let fits_all = MERKEN + EACH * all.len() as f32 <= free;
                    let shown = if fits_all { all.len() } else { ((free - MERKEN - MORE) / EACH).floor().max(0.0) as usize };
                    for (i, &(pan, tilt)) in all.iter().enumerate().take(shown) {
                        ui.add_space(6.0);
                        ui.spacing_mut().item_spacing.x = 2.0;
                        let label = RichText::new(format!("{} / {}", whole(pan), whole(tilt))).monospace();
                        if ui.add_enabled(can_go, Button::new(label)).on_hover_text("Pan / Tilt anfahren").clicked() {
                            go = Some((pan, tilt));
                        }
                        ui.spacing_mut().button_padding.x = 7.0;
                        if ui.button("×").on_hover_text("Position löschen").clicked() {
                            remove = Some(i);
                        }
                        ui.spacing_mut().button_padding.x = 14.0;
                        ui.spacing_mut().item_spacing.x = 8.0;
                    }
                    if shown < all.len() {
                        ui.add_space(6.0);
                        ui.menu_button(format!("Weitere ({})", all.len() - shown), |ui| list(ui, shown, &mut remove, &mut go));
                    }
                }
                if let Some((pan, tilt)) = go {
                    self.go(pan, tilt);
                }
                if let Some(i) = remove {
                    self.settings.positions.remove(i);
                }
            });
        });
    }

    /// Everything the gimbal can point at, seen from the inside: pan sideways, tilt upwards.
    fn map(&mut self, ui: &Ui, rect: Rect, r: &Response, s: &Snapshot) {
        r.widget_info(|| WidgetInfo::labeled(Role::Canvas, true, "Blickfeld"));
        let p = ui.painter_at(rect);
        p.rect_filled(rect, 8, CLOTH);
        let view = rect.shrink2(vec2(12.0, 6.0));
        let [(left, right), (down, up), _] = self.settings.rules.limits;
        let top = up.max(-down).max(60.0) + 15.0;
        let at = |pan: f32, tilt: f32| {
            pos2(egui::remap(pan, -180.0..=180.0, view.x_range()), egui::remap(tilt, top..=-top, view.y_range()))
        };

        // Beyond the limits the cloth turns dark.
        let (a, b) = (at(left, up), at(right, down));
        let outside = [
            Rect::from_min_max(rect.min, pos2(rect.right(), a.y)),
            Rect::from_min_max(pos2(rect.left(), b.y), rect.max),
            Rect::from_min_max(pos2(rect.left(), a.y), pos2(if left > -180.0 { a.x } else { rect.left() }, b.y)),
            Rect::from_min_max(pos2(if right < 180.0 { b.x } else { rect.right() }, a.y), pos2(rect.right(), b.y)),
        ];
        for r in outside {
            p.rect_filled(r, 0, INK.gamma_multiply(0.55));
        }
        let small = FontId::new(11.0, FontFamily::Monospace);
        for i in -6..=6 {
            let pan = i as f32 * 30.0;
            let strong = i % 3 == 0;
            p.line_segment([at(pan, top), at(pan, 15.0 - top)], Stroke::new(1.0, if strong { SEAM } else { FOLD }));
            if strong {
                let side = [Align2::LEFT_TOP, Align2::CENTER_TOP, Align2::RIGHT_TOP][usize::from(i > -6) + usize::from(i == 6)];
                p.text(at(pan, 15.0 - top) + vec2(0.0, 1.0), side, format!("{pan:.0}°"), small.clone(), FADED);
            }
        }
        for tilt in [-60.0, -30.0, 0.0, 30.0, 60.0] {
            p.line_segment([at(-180.0, tilt), at(180.0, tilt)], Stroke::new(1.0, if tilt == 0.0 { SEAM } else { FOLD }));
        }

        if let Some(pos) = r.interact_pointer_pos().filter(|_| r.clicked() || r.dragged()) {
            let pan = egui::remap(pos.x, view.x_range(), -180.0..=180.0).round().clamp(left, right);
            let tilt = egui::remap(pos.y, view.y_range(), top..=-top).round().clamp(down, up);
            self.aim = Some((pan, tilt));
        }
        if r.hovered() {
            ui.ctx().set_cursor_icon(CursorIcon::Crosshair);
        }

        let Some((a, _)) = s.attitude else {
            // Some models never report where they point. Targets need that, the stick does not.
            let silent = s.since.is_some_and(|t| t.elapsed().as_secs() >= 5);
            let text =
                if silent { "Dieser Gimbal meldet keine Lage.\nZiele und Grenzen wirken nicht." } else { "Warte auf Lagedaten" };
            let galley = p.layout_job(egui::text::LayoutJob {
                halign: Align::Center,
                ..egui::text::LayoutJob::simple(text.into(), FontId::proportional(14.0), WASHI, f32::INFINITY)
            });
            p.galley(view.center() - vec2(0.0, galley.size().y / 2.0), galley, WASHI);
            ui.ctx().request_repaint_after(std::time::Duration::from_millis(500));
            return;
        };
        // Telemetry comes once per second; glide between the values.
        let glide = |name, v| ui.ctx().animate_value_with_time(r.id.with(name), v, 0.6);
        let shown = Attitude { pan: glide("pan", a.pan), tilt: glide("tilt", a.tilt), roll: glide("roll", a.roll) };
        let here = at(shown.pan, shown.tilt.clamp(-top, top));

        let goal = s.target.map(|t| (t.pan, t.tilt)).or(self.aim);
        if let Some((pan, tilt)) = goal {
            let to = at(pan, tilt);
            p.extend(Shape::dashed_line(&[here, to], Stroke::new(1.5, BRASS), 6.0, 5.0));
            p.circle_filled(to, 4.0, BRASS);
            p.circle_stroke(to, 9.0, Stroke::new(1.5, BRASS));
        }
        viewfinder(&p, here, shown.roll, if s.armed { BRASS } else { WASHI });

        ui.ctx().request_repaint_after(std::time::Duration::from_millis(500));
    }

    fn search(&mut self, ctx: &egui::Context) {
        // A fresh slot, so an older search cannot overwrite this one.
        self.sources = Arc::default();
        let (slot, ctx, simulate) = (self.sources.clone(), ctx.clone(), self.simulate);
        std::thread::spawn(move || {
            // The simulator stays away from real devices.
            let list = if simulate { vec![Source::Pattern] } else { camera::sources() };
            *slot.lock().unwrap() = Some(list);
            ctx.request_repaint();
        });
    }

    fn open(&mut self, ctx: &egui::Context, source: Source) {
        self.camera = None; // closes the old one first
        self.texture = None;
        let ctx = ctx.clone();
        self.camera = Some(Camera::open(source, move || ctx.request_repaint()));
    }

    fn picture(&mut self, ui: &mut Ui, rect: Rect, s: &Snapshot, v: &mut [f32; 3]) {
        ui.painter().rect_filled(
            rect,
            if self.large { 0 } else { 8 },
            if self.camera.is_some() { Color32::BLACK } else { CLOTH },
        );
        // Own layout, so nothing in here can push the sticks around.
        let ui = &mut ui.new_child(egui::UiBuilder::new().max_rect(rect));
        let Some(camera) = &self.camera else {
            ui.scope_builder(egui::UiBuilder::new().max_rect(rect.shrink2(vec2(18.0, 14.0))), |ui| self.sources(ui));
            if self.large {
                self.leave_large(ui, rect);
            }
            return;
        };
        let source = camera.source.clone();
        let view = camera.view();
        if let Some(image) = view.image.filter(|_| view.error.is_none()) {
            let size = vec2(image.width() as f32, image.height() as f32);
            if self.texture.as_ref().is_none_or(|(n, _)| *n != view.serial) {
                let image = egui::ImageData::Color(image.clone());
                match &mut self.texture {
                    Some((n, t)) => {
                        t.set(image, egui::TextureOptions::LINEAR);
                        *n = view.serial;
                    }
                    None => {
                        self.texture = Some((view.serial, ui.ctx().load_texture("camera", image, egui::TextureOptions::LINEAR)))
                    }
                }
            }
            let shown = Rect::from_center_size(rect.center(), size * (rect.width() / size.x).min(rect.height() / size.y));
            let p = ui.painter_at(rect);
            if let Some((_, t)) = &self.texture {
                p.image(t.id(), shown, Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)), Color32::WHITE);
            }
            if self.settings.grid {
                for f in [1.0 / 3.0, 2.0 / 3.0] {
                    let line = Stroke::new(1.0, WASHI.gamma_multiply(0.5));
                    p.vline(egui::lerp(shown.x_range(), f), shown.y_range(), line);
                    p.hline(shown.x_range(), egui::lerp(shown.y_range(), f), line);
                }
            }
            // Hold anywhere on the picture and pull: the further, the faster.
            let r = ui.interact(shown, ui.scope_id().with("picture"), Sense::drag());
            r.widget_info(|| WidgetInfo::labeled(Role::Image, true, "Livebild"));
            let frac = |p: Pos2| ((p.x - shown.min.x) / shown.width(), (p.y - shown.min.y) / shown.height());
            if self.picking {
                ui.ctx().set_cursor_icon(CursorIcon::Crosshair);
                badge(&p, shown.center_top() + vec2(0.0, 26.0), "Rahmen um die Person ziehen", WASHI);
                let from = ui.input(|i| i.pointer.press_origin());
                if let (Some(from), Some(to), true) = (from, r.interact_pointer_pos(), r.dragged()) {
                    self.pick = Some(Rect::from_two_pos(from, to));
                }
                if let Some(area) = self.pick {
                    p.rect_stroke(area, 2, Stroke::new(2.0, BRASS), StrokeKind::Outside);
                    if r.drag_stopped() || !r.dragged() {
                        self.pick = None;
                        let ((x0, y0), (x1, y1)) = (frac(area.min), frac(area.max));
                        self.picking = false;
                        match Tracker::new(&image, [x0, y0, x1, y1]) {
                            Some(t) => {
                                self.tracker = Some(t);
                                self.track_serial = view.serial;
                                self.lost_since = None;
                                self.track_note = None;
                            }
                            None => self.track_note = Some("Rahmen zu klein oder zu groß. Nochmal versuchen.".into()),
                        }
                    }
                }
            } else if matches!(s.phase, Phase::Connected(_)) {
                hold_cursor(ui, &r, s.armed);
                let from = ui.input(|i| i.pointer.press_origin());
                if let (true, Some(from), Some(to)) = (r.dragged(), from, r.interact_pointer_pos()) {
                    let reach = self.settings.reach;
                    if s.armed {
                        let d = (to - from) * (reach / (to - from).length().max(reach));
                        p.circle(from, reach, INK.gamma_multiply(0.35), Stroke::new(1.5, WASHI));
                        p.line_segment([from, from + d], Stroke::new(3.0, BRASS));
                        p.circle(from + d, 20.0, BRASS, Stroke::new(3.0, INK));
                        for (v, d) in v.iter_mut().zip([d.x / reach, -d.y / reach].map(|v| soften(v, self.settings.curve))) {
                            if d != 0.0 {
                                *v = d;
                            }
                        }
                    } else {
                        badge(&p, shown.center_bottom() - vec2(0.0, 34.0), "Bewegung ist gesperrt", WASHI);
                    }
                }
            }
            if r.hovered() || r.dragged() {
                wheel(ui, camera, self.remote.as_ref(), &mut self.wheel, &self.settings);
            }
            let fresh = view.seen.is_some_and(|t| t.elapsed() <= camera::MAX_AGE);
            self.follow(ui, &p, shown, &image, view.serial, fresh, s, v);
            // A frozen picture must not pass for a live one.
            if !fresh {
                p.rect_filled(shown, 0, INK.gamma_multiply(0.6));
                badge(&p, shown.center(), "Bild steht", BLUSH);
            }
            ui.ctx().request_repaint_after(std::time::Duration::from_millis(500));
            if self.large {
                self.leave_large(ui, rect);
            }
            return;
        }
        ui.scope_builder(egui::UiBuilder::new().max_rect(rect.shrink2(vec2(18.0, 16.0))), |ui| {
            ui.label(RichText::new(source.name()).size(20.0).color(WASHI));
            if let Some(e) = &view.error {
                ui.label(RichText::new(e).color(BLUSH));
                ui.horizontal(|ui| {
                    if ui.button("Erneut versuchen").clicked() {
                        self.open(ui.ctx(), source.clone());
                    }
                    if ui.button("Andere Kamera").clicked() {
                        self.close(ui.ctx());
                    }
                });
            } else {
                ui.horizontal(|ui| {
                    ui.spinner();
                    let text = if matches!(source, Source::Wifi { .. }) {
                        "Verbinde. Fragt die Kamera nach, bestätige dort mit OK."
                    } else {
                        "Warte auf das erste Bild"
                    };
                    ui.label(RichText::new(text).color(FADED));
                });
                if ui.button("Abbrechen").clicked() {
                    self.close(ui.ctx());
                }
            }
        });
    }

    /// Zoom and the settings used most, below the picture.
    fn lens(&mut self, ui: &mut Ui) {
        let Some(camera) = &self.camera else { return };
        let view = camera.view();
        let typing = ui.ctx().text_edit_focused();
        ui.allocate_ui_with_layout(vec2(ui.available_width(), 40.0), Layout::left_to_right(Align::Center), |ui| {
            let zoom_ok = view.settings.iter().find(|p| p.code == sony::ZOOM_ENABLED).is_none_or(|p| p.value == 1);
            let held = ui.input(|i| i.keys_down.clone());
            let keys = |k: &[Key]| !typing && k.iter().any(|k| held.contains(k));
            let mut zoom = 0;
            for (text, dir, k) in [("− Weit", -1, &[Key::Minus][..]), ("Tele +", 1, &[Key::Plus, Key::Equals][..])] {
                let r = ui.add_enabled(zoom_ok, Button::new(text).sense(Sense::click_and_drag()));
                let r = r.on_hover_text("Halten zum Zoomen (Tasten − und +)");
                if zoom_ok && (r.is_pointer_button_down_on() || keys(k)) {
                    zoom = dir;
                }
            }
            if zoom != 0 {
                camera.zoom(zoom * self.settings.zoom_speed as i8);
                ui.ctx().request_repaint_after(std::time::Duration::from_millis(100));
            }
            let manual = view.settings.iter().any(|p| p.code == sony::FOCUS_MODE && matches!(p.value, 1 | 0x8006));
            let tip = if manual {
                "Schärfe verschieben (Strg oder Shift + Mausrad im Bild)"
            } else {
                "Geht nur bei Fokus Manuell oder DMF"
            };
            ui.separator();
            let f = self.settings.focus_step as i16;
            for (text, step) in [("Fokus nah", -f), ("fern", f)] {
                if ui.add_enabled(manual, Button::new(text)).on_hover_text(tip).on_disabled_hover_text(tip).clicked() {
                    camera.order(Order::Focus(step));
                }
            }
            if let Some(p) = view.settings.iter().find(|p| p.code == sony::ZOOM_SCALE) {
                ui.label(RichText::new(sony::show(p.code, p.value)).monospace().color(FADED));
            }
            ui.separator();
            // With the camera area open, everything is in there.
            let quick = !self.camera_settings && ui.available_width() > 640.0;
            for p in view.settings.iter().filter(|p| quick && sony::known(p.code).is_some_and(|k| k.quick)) {
                ui.add_space(4.0);
                setting(ui, camera, p, false);
            }
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if ui.add(Button::new("Kamera-Einstellungen").selected(self.camera_settings)).clicked() {
                    self.camera_settings = !self.camera_settings;
                }
                if let Some(e) = &view.refused {
                    ui.label(RichText::new(e).color(BLUSH)).on_hover_text("Letzte Änderung");
                }
            });
        });
    }

    /// Photo, record, zoom and focus over Sony's Bluetooth remote, when there is no Wi-Fi.
    fn remote_bar(&mut self, ui: &mut Ui) {
        use crate::remote::Hold;
        let Some(remote) = &self.remote else { return };
        let view = remote.view();
        let typing = ui.ctx().text_edit_focused();
        let speed = self.settings.zoom_speed;
        ui.allocate_ui_with_layout(vec2(ui.available_width(), 40.0), Layout::left_to_right(Align::Center), |ui| {
            let held = ui.input(|i| i.keys_down.clone());
            let keys = |k: &[Key]| !typing && k.iter().any(|k| held.contains(k));
            for (text, what, k, tip) in [
                ("− Weit", Hold::Wide, &[Key::Minus][..], "Halten zum Zoomen (Taste −)"),
                ("Tele +", Hold::Tele, &[Key::Plus, Key::Equals][..], "Halten zum Zoomen (Taste +)"),
                ("Fokus ‹", Hold::FocusIn, &[][..], "Halten. Richtung noch nicht geprüft; nur bei manuellem Fokus"),
                ("Fokus ›", Hold::FocusOut, &[][..], "Halten. Richtung noch nicht geprüft; nur bei manuellem Fokus"),
            ] {
                let r = ui.add(Button::new(text).sense(Sense::click_and_drag())).on_hover_text(tip);
                if r.is_pointer_button_down_on() || keys(k) {
                    remote.hold(what, speed);
                    ui.ctx().request_repaint_after(std::time::Duration::from_millis(100));
                }
            }
            ui.add_space(8.0);
            if ui.button("Foto").clicked() {
                remote.photo();
            }
            let rec = view.recording == Some(true);
            let text = if rec { "■ Aufnahme stoppen" } else { "● Aufnahme" };
            if ui.add(Button::new(RichText::new(text).color(if rec { BLUSH } else { WASHI }))).clicked() {
                remote.record();
            }
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                ui.label(RichText::new("Bluetooth-Fernbedienung").size(12.0).color(FADED));
                if let Some(e) = &view.error {
                    ui.label(RichText::new(e).color(BLUSH));
                }
            });
        });
    }

    /// Own area next to the picture: every setting the camera reports, in groups.
    fn camera_page(&mut self, ui: &mut Ui) {
        let Some(camera) = &self.camera else { return };
        let view = camera.view();
        ui.horizontal(|ui| {
            ui.label(RichText::new("Kamera").size(20.0).color(WASHI));
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if ui.button("Schließen").clicked() {
                    self.camera_settings = false;
                }
            });
        });
        ui.add(egui::TextEdit::singleline(&mut self.camera_filter).hint_text("Einstellung suchen").desired_width(f32::INFINITY));
        ui.label(RichText::new("Grau: geht in diesem Modus nicht, oder nur an der Kamera. Mausrad im Bild zoomt, Strg oder Shift + Mausrad stellt scharf (bei Fokus Manuell/DMF).").size(12.0).color(FADED));
        if let Some(e) = &view.refused {
            ui.label(RichText::new(e).color(BLUSH));
        }
        egui::CollapsingHeader::new(RichText::new("Zoom und Fokus mit dem Mausrad").strong().color(BRASS))
            .default_open(true)
            .show(ui, |ui| {
                let fastest = view
                    .settings
                    .iter()
                    .find(|p| p.code == sony::ZOOM_SPEED)
                    .and_then(|p| p.range)
                    .map_or(1, |(_, high, _)| high.clamp(1, 8) as u8);
                let s = &mut self.settings;
                ui.add(Slider::new(&mut s.zoom_speed, 1..=8).text("Zoomtempo (Stufe)"))
                    .on_hover_text(format!("Diese Kamera kann bis Stufe {fastest}. Höher wird auf {fastest} begrenzt."));
                if s.zoom_speed > fastest {
                    ui.label(RichText::new(format!("Kamera kann höchstens Stufe {fastest}")).size(12.0).color(FADED));
                }
                ui.add(
                    Slider::new(&mut s.zoom_notch, 0.03..=1.0)
                        .step_by(0.01)
                        .fixed_decimals(2)
                        .suffix(" s")
                        .text("Zoom pro Raste"),
                );
                ui.add(Slider::new(&mut s.focus_step, 1..=7).text("Fokusschritt pro Raste"));
            });
        egui::CollapsingHeader::new(RichText::new("Präzise: Zoom und Fokus").strong().color(BRASS)).default_open(true).show(
            ui,
            |ui| {
                let value = |code| view.settings.iter().find(|p: &&Prop| p.code == code).map(|p| p.value);
                let optical = value(sony::ZOOM_SETTING).is_none_or(|v| v == 1);
                if view.seeking.is_none() {
                    self.precise = [None; 2];
                }
                // Zoom: bar position, 0 wide. Past 100 only with Clear Image or digital zoom.
                match value(sony::ZOOM_BAR).map(sony::bar) {
                    Some(at) => {
                        let top = if optical { 100.0 } else { 200.0f32 }.max(at as f32);
                        let mut v = self.precise[0].unwrap_or(at as f32);
                        let r = ui.add(
                            Slider::new(&mut v, 0.0..=top).step_by(1.0).text("Zoom").custom_formatter(|v, _| format!("{v:.0}")),
                        );
                        let r = r.on_hover_text(
                            "Ziehen und loslassen: fährt dorthin. 0 = weit. Über 100 nur mit Klarbild- oder Digitalzoom.",
                        );
                        if r.dragged() {
                            self.precise[0] = Some(v);
                        }
                        if r.drag_stopped() || (r.changed() && !r.dragged()) {
                            self.precise[0] = Some(v);
                            camera.seek(Some(Target::Zoom(v.round() as i64)));
                        }
                    }
                    None => {
                        ui.label(RichText::new("Zoomleiste: die Kamera meldet keine Zoomstellung.").size(12.0).color(FADED));
                    }
                }
                // Focus: percent towards far, from the reported position.
                let manual = value(sony::FOCUS_MODE).is_some_and(|v| matches!(v, 1 | 0x8006));
                match value(sony::FOCUS_POSITION) {
                    Some(at) => {
                        let percent = |raw: i64| (0xFFFF - raw.clamp(0, 0xFFFF)) as f32 * 100.0 / 65535.0;
                        let mut v = self.precise[1].unwrap_or(percent(at));
                        let slider = Slider::new(&mut v, 0.0..=100.0)
                            .step_by(0.1)
                            .text("Fokus")
                            .custom_formatter(|v, _| format!("{v:.1} %"));
                        let tip = if manual {
                            "Ziehen und loslassen: 0 % = ganz nah, 100 % = unendlich."
                        } else {
                            "Geht nur bei Fokus Manuell oder DMF"
                        };
                        let r = ui.add_enabled(manual, slider).on_hover_text(tip).on_disabled_hover_text(tip);
                        if r.dragged() {
                            self.precise[1] = Some(v);
                        }
                        if r.drag_stopped() || (r.changed() && !r.dragged()) {
                            self.precise[1] = Some(v);
                            let raw = 0xFFFF - (v / 100.0 * 65535.0).round() as i64;
                            camera.seek(Some(Target::Focus(raw)));
                        }
                    }
                    None => {
                        ui.label(RichText::new("Fokusleiste: die Kamera meldet keine Fokusposition.").size(12.0).color(FADED));
                    }
                }
                if let Some(t) = view.seeking {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        ui.label(match t {
                            Target::Zoom(z) => format!("Fahre Zoom auf {z}"),
                            Target::Focus(_) => "Fahre Fokus".into(),
                        });
                        if ui.button("Abbrechen").clicked() {
                            camera.seek(None);
                        }
                    });
                }
            },
        );
        let filter = self.camera_filter.trim().to_lowercase();
        let mut groups: Vec<(&str, Vec<&Prop>)> = Vec::new();
        for p in &view.settings {
            let (group, name) = sony::known(p.code).map_or(("Weitere (nur Anzeige)", ""), |k| (k.group, k.name));
            let label = if name.is_empty() { format!("{:04X}", p.code) } else { name.to_string() };
            if !filter.is_empty() && !label.to_lowercase().contains(&filter) && !group.to_lowercase().contains(&filter) {
                continue;
            }
            match groups.iter_mut().find(|(g, _)| *g == group) {
                Some((_, v)) => v.push(p),
                None => groups.push((group, vec![p])),
            }
        }
        egui::ScrollArea::vertical().id_salt("camera page").auto_shrink(false).show(ui, |ui| {
            for (group, props) in groups {
                egui::CollapsingHeader::new(RichText::new(group).strong().color(BRASS)).id_salt(group).default_open(true).show(
                    ui,
                    |ui| {
                        egui::Grid::new(group).num_columns(2).spacing([12.0, 6.0]).striped(true).show(ui, |ui| {
                            for p in props {
                                match sony::known(p.code) {
                                    Some(k) => ui.label(k.name),
                                    None => ui.label(RichText::new(format!("Code {:04X}", p.code)).monospace().color(FADED)),
                                };
                                ui.horizontal(|ui| setting(ui, camera, p, true));
                                ui.end_row();
                            }
                        });
                    },
                );
            }
        });
    }

    /// Moves the tracker on with each new picture, draws its box and steers, unless the hands are on the controls.
    #[allow(clippy::too_many_arguments)]
    fn follow(
        &mut self,
        ui: &Ui,
        p: &Painter,
        shown: Rect,
        image: &egui::ColorImage,
        serial: u64,
        fresh: bool,
        s: &Snapshot,
        v: &mut [f32; 3],
    ) {
        let f = self.settings.follow;
        let Some(t) = &mut self.tracker else { return };
        if serial != self.track_serial {
            self.track_serial = serial;
            if t.update(image, &f) {
                self.lost_since = None;
            } else {
                self.lost_since.get_or_insert_with(std::time::Instant::now);
            }
        }
        let a = t.area();
        let area = Rect::from_min_max(
            shown.min + vec2(a[0] * shown.width(), a[1] * shown.height()),
            shown.min + vec2(a[2] * shown.width(), a[3] * shown.height()),
        );
        let colour = if t.seen { BRASS } else { BLUSH };
        p.rect_stroke(area, 2, Stroke::new(2.5, colour), StrokeKind::Outside);
        let spot = shown.min + vec2(f.aim.0 * shown.width(), f.aim.1 * shown.height());
        p.circle_stroke(spot, 6.0, Stroke::new(1.5, WASHI.gamma_multiply(0.7)));
        let gone = self.lost_since.is_some_and(|t| t.elapsed().as_secs_f32() > f.patience);
        if gone {
            self.end_follow(Some("Person aus den Augen verloren. Verfolgung beendet.".into()));
            return;
        }
        let hands = *v != [0.0; 3];
        let steer = matches!(s.phase, Phase::Connected(_)) && s.armed && fresh && t.seen && !hands;
        let want = if steer { f.stick(t.centre()) } else { [0.0; 2] };
        let k = f.smoothing;
        for (o, w) in self.follow_v.iter_mut().zip(want) {
            *o = if w == 0.0 { 0.0 } else { *o * k + w * (1.0 - k) };
        }
        if steer {
            v[0] = self.follow_v[0];
            v[1] = self.follow_v[1];
        }
        let text = match (t.seen, s.armed, fresh) {
            (_, false, _) => "Verfolgt, Bewegung gesperrt",
            (_, _, false) => "Bild steht, Gimbal hält",
            (false, ..) => "Suche Person …",
            (true, ..) if hands => "Du steuerst",
            _ => "Verfolgt",
        };
        badge(p, area.center_top() - vec2(0.0, 14.0), text, colour);
        ui.ctx().request_repaint_after(std::time::Duration::from_millis(40));
    }

    fn end_follow(&mut self, note: Option<String>) {
        self.tracker = None;
        self.picking = false;
        self.lost_since = None;
        self.follow_v = [0.0; 2];
        self.track_note = note;
    }

    fn leave_large(&mut self, ui: &mut Ui, rect: Rect) {
        let corner = Rect::from_min_size(rect.right_top() + vec2(-192.0, 12.0), vec2(180.0, 36.0));
        if ui.put(corner, Button::new("Großbild beenden (F)")).clicked() {
            self.enlarge(ui.ctx(), false);
        }
    }

    fn close(&mut self, ctx: &egui::Context) {
        self.end_follow(None);
        self.camera = None;
        self.texture = None;
        self.search(ctx);
    }

    fn sources(&mut self, ui: &mut Ui) {
        let found = self.sources.lock().unwrap().clone();
        egui::ScrollArea::vertical().id_salt("cameras").auto_shrink(false).show(ui, |ui| {
            ui.set_width(ui.available_width() - 14.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("Kamera am PC").size(20.0).color(WASHI));
                if found.is_none() {
                    ui.spinner();
                } else if ui.button("Neu suchen").clicked() {
                    self.search(ui.ctx());
                }
            });
            for source in found.iter().flatten() {
                let wrong = source.wrong_mode();
                let about = if wrong { "Falscher USB-Modus, siehe unten".into() } else { source.about() };
                let text = format!("{}\n{about}", source.name());
                let size = vec2(ui.available_width().min(460.0), 54.0);
                if ui.add_enabled(!wrong, Button::new(text).min_size(size)).clicked() {
                    self.open(ui.ctx(), source.clone());
                }
            }
            if found.is_some_and(|f| f.is_empty()) {
                ui.label(RichText::new("Nichts angeschlossen.").color(FADED));
            }
            if !self.simulate {
                self.wireless(ui);
                ui.add_space(6.0);
                ui.label(RichText::new("Sony über Bluetooth").size(20.0).color(WASHI));
                ui.scope(|ui| {
                    ui.set_max_width(ui.available_width().min(560.0));
                    remote_section(&mut self.remote, ui);
                });
            }
            ui.add_space(6.0);
            for (title, steps) in [
                (
                    "Sony ZV-E10 über WLAN einrichten",
                    "Alles unter MENU > Netzwerk an der Kamera:\n\
                    1.  Smartph.Verbindung > SmartphoneVerbind.: Aus\n\
                    2.  PC-FernbedienungF.: PC-Fernbedienung Ein, PC-FernbedienungV. auf Wi-Fi-ZugrPkt-Verb.\n\
                    3.  Wi-Fi-Einstellungen: dasselbe Netz wie der PC\n\
                    4.  Nur beim ersten Mal: PC-FernbedienungF. > Kopplung, hier verbinden, an der Kamera OK drücken",
                ),
                (
                    "Sony ZV-E10 über USB einrichten",
                    "Kabel abziehen, „USB-Streaming“ an der Kamera starten, Kabel wieder einstecken, neu suchen. Alternativ die \
                    PC-Fernbedienung einschalten und als Verbindung USB wählen.",
                ),
                (
                    "Andere Kameras",
                    "Webcam-Modus oder PC-Fernsteuerung über USB, oder ein HDMI-Grabber. Der Gimbal selbst überträgt kein Bild.",
                ),
            ] {
                egui::CollapsingHeader::new(RichText::new(title).color(FADED)).show(ui, |ui| {
                    ui.label(RichText::new(steps).size(14.0).color(WASHI));
                });
            }
        });
    }

    fn wireless(&mut self, ui: &mut Ui) {
        ui.add_space(6.0);
        ui.label(RichText::new("Sony über WLAN").size(20.0).color(WASHI));
        let state = self.wifi.lock().unwrap().clone();
        let mut pick = None;
        ui.horizontal(|ui| {
            let field = egui::TextEdit::singleline(&mut self.settings.camera_host).hint_text("IP-Adresse der Kamera");
            let r = ui.add_sized([190.0, 36.0], field.align(Align2::LEFT_CENTER));
            let enter = r.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter));
            let ip = self.settings.camera_host.trim().parse::<std::net::Ipv4Addr>().ok();
            if ui.add_enabled(ip.is_some(), Button::new("Verbinden")).clicked() || enter {
                pick = ip;
            }
            if matches!(state, Search::Running) {
                ui.spinner();
            } else if ui.button("Im Netz suchen").clicked() {
                *self.wifi.lock().unwrap() = Search::Running;
                let (slot, ctx) = (self.wifi.clone(), ui.ctx().clone());
                std::thread::spawn(move || {
                    *slot.lock().unwrap() = Search::Done(wifi::search().map_err(|e| format!("{e:#}")));
                    ctx.request_repaint();
                });
            }
        });
        match state {
            Search::Done(Ok(found)) if found.is_empty() => {
                ui.label(RichText::new("Keine Kamera im Netz gefunden. Ist die PC-Fernbedienung eingeschaltet?").color(BLUSH));
            }
            Search::Done(Ok(found)) => {
                for ip in found {
                    if ui.add(Button::new(format!("Kamera unter {ip}")).min_size(vec2(280.0, 40.0))).clicked() {
                        self.settings.camera_host = ip.to_string();
                        pick = Some(ip);
                    }
                }
            }
            Search::Done(Err(e)) => {
                ui.label(RichText::new(e).color(BLUSH));
            }
            Search::Idle | Search::Running => {}
        }
        if let Some(ip) = pick {
            match self.settings.camera_id() {
                Ok(id) => self.open(ui.ctx(), Source::Wifi { address: (ip, wifi::PORT).into(), id }),
                Err(e) => *self.wifi.lock().unwrap() = Search::Done(Err(e.to_string())),
            }
        }
    }

    fn preferences(&mut self, ui: &mut Ui, s: &Snapshot) {
        egui::ScrollArea::vertical().id_salt("preferences").auto_shrink(false).show(ui, |ui| {
            ui.set_width((ui.available_width() - 14.0).min(620.0));
            ui.horizontal(|ui| {
                ui.label(RichText::new("Einstellungen").size(26.0).color(WASHI));
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    let about = "Setzt alles auf dieser Seite zurück. Gemerkte Positionen und Geräte bleiben.";
                    if ui.button("Zurücksetzen").on_hover_text(about).clicked() {
                        self.settings.reset();
                    }
                });
            });
            ui.add_space(8.0);

            heading(ui, "Gimbal");
            if matches!(s.phase, Phase::Connected(_)) {
                let battery = s.battery.map_or("Nicht gemeldet".into(), |v| format!("{v} %"));
                row(ui, "Akku", "Beim RS 4 Mini noch nicht mit der Anzeige am Gerät verglichen.", |ui| {
                    ui.label(RichText::new(battery).color(WASHI));
                });
                row(ui, "Schlafmodus", "Schaltet die Motoren ab. Die Verbindung bleibt bestehen.", |ui| match s.asleep {
                    Some(on) => {
                        if switch(ui, on, "Schlafmodus") {
                            self.confirm_sleep = Some(!on);
                        }
                    }
                    None => {
                        for (text, on) in [("Aufwecken", false), ("Schlafen", true)] {
                            if ui.button(text).clicked() {
                                self.confirm_sleep = Some(on);
                            }
                        }
                    }
                });
                if let Some(on) = self.confirm_sleep {
                    self.confirm(ui, on);
                }
                for (param, name, about, choices) in [
                    (Param::FollowSpeed, "Folgetempo", "Wie schnell der Gimbal deiner Hand folgt.", &[("Langsam", LEVELS[0]), ("Mittel", LEVELS[1]), ("Schnell", LEVELS[2])][..]),
                    (Param::Deadband, "Totzone", "Wie weit du den Griff drehen kannst, bevor der Gimbal folgt.", &[("Klein", LEVELS[0]), ("Mittel", LEVELS[1]), ("Groß", LEVELS[2])][..]),
                    (Param::Responsive, "Folgeverhalten", "Sanft gleitet nach, direkt reagiert sofort.", &[("Sanft", 0), ("Direkt", 1)][..]),
                ] {
                    row(ui, name, about, |ui| {
                        let now = s.params.get(&param).copied();
                        // The row is laid out right to left.
                        for &(text, v) in choices.iter().rev() {
                            if ui.selectable_label(now == Some(v), text).clicked() && now != Some(v) {
                                self.engine.send(Request::Do(Command::SetParam(param, v)));
                            }
                        }
                        if now.is_none() {
                            ui.label(RichText::new("Unbekannt, bis du einmal wählst").size(12.0).color(FADED));
                        } else if now.is_some_and(|v| !choices.iter().any(|c| c.1 == v)) {
                            ui.label(RichText::new("Eigener Wert (aus der Ronin-App)").size(12.0).color(FADED));
                        }
                    });
                }
                ui.label(
                    RichText::new("Folgemodus (PF, PTF, FPV) stellst du am Modusknopf des Gimbals ein. Die Ronin-App kann ihn auch nicht ändern.")
                        .size(12.0)
                        .color(FADED),
                );
                row(ui, "Von Hand ausrichten", "Die Achsen folgen deiner Hand. Geht nur bei freigegebener Bewegung.", |ui| {
                    // The gimbal does not report this mode, so there are two buttons and no switch that could lie.
                    for (text, on) in [("Aus", false), ("An", true)] {
                        if ui.add_enabled(s.armed, Button::new(text)).clicked() {
                            self.engine.send(Request::Do(Command::PushMode(on)));
                        }
                    }
                });
            } else {
                ui.label(RichText::new("Verbinde einen Gimbal, um Akku und Schlafmodus zu sehen.").color(FADED));
            }

            ui.add_space(16.0);
            heading(ui, "Steuerung");
            for (name, value) in [
                ("Pan umkehren", &mut self.settings.invert_pan),
                ("Tilt umkehren", &mut self.settings.invert_tilt),
                ("Rollen umkehren", &mut self.settings.invert_roll),
            ] {
                row(ui, name, "Gilt für Stick und Tasten, nicht für Ziele.", |ui| {
                    if switch(ui, *value, name) {
                        *value = !*value;
                    }
                });
            }

            let mut percent = [self.settings.stick_limit * 100.0, self.settings.roll_limit * 100.0];
            let c = &mut self.settings;
            let [stick, roll] = &mut percent;
            slide(
                ui,
                "Stick-Tempo",
                "Höchstes Tempo für Pan und Tilt mit Stick, Tasten und Bild.",
                stick,
                5.0..=100.0,
                5.0,
                " %",
            );
            slide(ui, "Roll-Tempo", "Unter 50 % reagiert der Gimbal eventuell nicht.", roll, 5.0..=100.0, 5.0, " %");
            slide(ui, "Ziel-Tempo", "Für Ziele und gemerkte Positionen.", &mut c.goto_speed, SPEED_RANGE, 1.0, " °/s");
            slide(
                ui,
                "Anlaufzeit",
                "Vom Stillstand bis zum vollen Tempo. Gestoppt wird immer sofort.",
                &mut c.rules.ramp,
                0.2..=3.0,
                0.1,
                " s",
            );
            slide(ui, "Feinfühligkeit", "Höher heißt: sanfter um die Mitte des Sticks.", &mut c.curve, 1.0..=3.0, 0.1, "");
            slide(
                ui,
                "Zugweg im Bild",
                "So weit ziehst du im Kamerabild bis zum vollen Tempo.",
                &mut c.reach,
                60.0..=260.0,
                10.0,
                " px",
            );
            [c.stick_limit, c.roll_limit] = percent.map(|v| v / 100.0);

            ui.add_space(16.0);
            heading(ui, "Grenzen");
            for (i, (name, about)) in [
                ("Pan", "Minus ist links, plus ist rechts."),
                ("Tilt", "Minus ist unten, plus ist oben. Über 60° ist nicht getestet."),
                ("Rollen", "Minus ist links, plus ist rechts."),
            ]
            .into_iter()
            .enumerate()
            {
                let (low, high) = &mut c.rules.limits[i];
                row(ui, name, about, |ui| {
                    ui.add_sized([72.0, 34.0], degrees(high, *low + NARROWEST..=WIDEST[i]));
                    ui.label("bis");
                    ui.add_sized([72.0, 34.0], degrees(low, -WIDEST[i]..=*high - NARROWEST));
                });
            }
            let name = "Auch beim freien Steuern";
            row(
                ui,
                name,
                "Bremst Stick, Tasten und Bild vor der Grenze. Auf wenige Grad genau, denn der Gimbal meldet seine Lage nur jede Sekunde.",
                |ui| {
                    if switch(ui, c.rules.hold_stick, name) {
                        c.rules.hold_stick = !c.rules.hold_stick;
                    }
                },
            );
            ui.label(
                RichText::new("„Zentrieren“ und „Von Hand ausrichten“ macht der Gimbal selbst, dort gelten diese Grenzen nicht.")
                    .size(13.0)
                    .color(FADED),
            );

            ui.add_space(16.0);
            heading(ui, "Personen-Verfolgung");
            ui.label(
                RichText::new(
                    "„Person verfolgen“ unter dem Bild, dann einen Rahmen um die Person ziehen. Die Verfolgung läuft hier im \
                     Programm über das Kamerabild und lenkt den Gimbal mit dem normalen Stick. Deine Grenzen gelten, \
                     Leertaste, Stopp und Trennen beenden sie, eigenes Steuern hat immer Vorrang.",
                )
                .color(FADED),
            );
            let f = &mut c.follow;
            for (name, about, value) in [
                ("Seitlich folgen (Pan)", "Dreht links und rechts mit.", &mut f.pan),
                ("Hoch und runter folgen (Tilt)", "Neigt mit, wenn die Person sich hinsetzt oder aufsteht.", &mut f.tilt),
                ("Aussehen nachlernen", "Passt sich an, wenn die Person sich dreht. Aus: bleibt beim ersten Bild.", &mut f.adapt),
            ] {
                row(ui, name, about, |ui| {
                    if switch(ui, *value, name) {
                        *value = !*value;
                    }
                });
            }
            let mut percent = [f.max * 100.0, f.deadzone * 100.0, f.aim.0 * 100.0, f.aim.1 * 100.0, f.smoothing * 100.0];
            let [max, dead, x, y, smooth] = &mut percent;
            slide(ui, "Höchsttempo", "Anteil vom Stick-Tempo, den die Verfolgung nutzen darf.", max, 5.0..=100.0, 5.0, " %");
            slide(ui, "Reaktion", "Wie kräftig der Gimbal nachzieht, wenn die Person vom Platz abweicht.", &mut f.gain, 0.2..=5.0, 0.1, "×");
            slide(ui, "Ruhezone", "So weit darf die Person wandern, bevor der Gimbal nachgeht.", dead, 0.0..=30.0, 1.0, " %");
            slide(ui, "Platz im Bild, waagrecht", "50 % ist die Mitte, 33 % bzw. 67 % die Drittellinien.", x, 10.0..=90.0, 1.0, " %");
            slide(ui, "Platz im Bild, senkrecht", "Von oben gemessen. Etwas über der Mitte wirkt meist natürlich.", y, 10.0..=90.0, 1.0, " %");
            slide(ui, "Glättung", "Höher ist ruhiger, reagiert aber später.", smooth, 0.0..=95.0, 5.0, " %");
            slide(ui, "Suchbereich", "Wie weit um die letzte Stelle gesucht wird, in Rahmengrößen. Größer findet schnelle Bewegung, kostet Rechenzeit.", &mut f.search, 0.3..=3.0, 0.1, "×");
            slide(ui, "Geduld", "So lange darf die Person verdeckt sein, dann endet die Verfolgung und der Gimbal hält.", &mut f.patience, 0.3..=10.0, 0.1, " s");
            [f.max, f.deadzone, f.aim.0, f.aim.1, f.smoothing] = [*max, *dead, *x, *y, *smooth].map(|v| v / 100.0);
            row(ui, "Verfolgung zurücksetzen", "Nur diese Werte.", |ui| {
                if ui.button("Standardwerte").clicked() {
                    *f = Follow::default();
                }
            });
            ui.label(
                RichText::new(
                    "Folgetempo, Totzone und Folgeverhalten stellst du unter Gimbal ein. Nicht möglich: den \
                     Tracking-Aufsatz starten oder abfragen. Er arbeitet nur am Gimbal und meldet über Bluetooth nichts, auch \
                     die Ronin-App kann ihn nicht schalten. Ebenso unbekannt: Folgemodus, Motorstärke, Kalibrierung.",
                )
                .size(12.0)
                .color(FADED),
            );

            ui.add_space(16.0);
            heading(ui, "Kamerabild");
            remote_section(&mut self.remote, ui);
            for (name, about, value) in [
                ("Raster", "Drittellinien über dem Bild.", &mut c.grid),
                ("WLAN-Kamera beim Start verbinden", "Nimmt die zuletzt benutzte Adresse.", &mut c.auto_camera),
            ] {
                row(ui, name, about, |ui| {
                    if switch(ui, *value, name) {
                        *value = !*value;
                    }
                });
            }

            ui.add_space(16.0);
            heading(ui, "Programm");
            let name = "Beim Start verbinden";
            row(ui, name, "Verbindet mit dem zuletzt gewählten Gimbal. Die Bewegung bleibt gesperrt.", |ui| {
                if switch(ui, self.settings.auto_connect, name) {
                    self.settings.auto_connect = !self.settings.auto_connect;
                }
            });
            ui.add_space(12.0);
            let about = concat!("Ashigaru ", env!("CARGO_PKG_VERSION"), ". Inoffiziell, nicht mit DJI verbunden. GPL-3.0.");
            ui.label(RichText::new(about).size(13.0).color(FADED));
        });
    }

    fn confirm(&mut self, ui: &mut Ui, sleep: bool) {
        let (text, action) = if sleep {
            ("Halte die Kamera fest. Ohne Motoren kann sie wegkippen.", "Jetzt schlafen")
        } else {
            ("Halte Abstand. Die Motoren richten die Kamera ruckartig auf.", "Jetzt aufwecken")
        };
        Frame::new().fill(CLOTH).stroke(Stroke::new(1.0, BRASS)).corner_radius(8).inner_margin(12).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(RichText::new(text).color(BRASS));
            ui.horizontal(|ui| {
                if ui.add(Button::new(RichText::new(action).color(INK)).fill(BRASS)).clicked() {
                    self.engine.send(Request::Do(Command::Sleep(sleep)));
                    self.aim = None;
                    self.confirm_sleep = None;
                }
                if ui.button("Abbrechen").clicked() {
                    self.confirm_sleep = None;
                }
            });
        });
    }

    fn go(&mut self, pan: f32, tilt: f32) {
        self.aim = None;
        self.engine.send(Request::Goto { pan, tilt, speed: self.settings.goto_speed });
    }
}

/// Button of a fixed width with centred text.
fn wide(ui: &mut Ui, enabled: bool, width: f32, button: Button<'_>) -> bool {
    ui.add_enabled_ui(enabled, |ui| ui.add_sized([width, 36.0], button).clicked()).inner
}

fn heading(ui: &mut Ui, text: &str) {
    ui.label(RichText::new(text).size(17.0).color(WASHI));
}

/// Name and explanation on the left, control on the right.
fn row(ui: &mut Ui, name: &str, about: &str, control: impl FnOnce(&mut Ui)) {
    ui.horizontal(|ui| {
        ui.set_min_height(46.0);
        ui.vertical(|ui| {
            ui.set_width((ui.available_width() - 220.0).max(200.0));
            ui.label(RichText::new(name).color(WASHI));
            ui.label(RichText::new(about).size(13.0).color(FADED));
        });
        ui.with_layout(Layout::right_to_left(Align::Center), control);
    });
    ui.add_space(5.0);
}

fn degrees(v: &mut f32, range: std::ops::RangeInclusive<f32>) -> egui::DragValue<'_> {
    egui::DragValue::new(v).range(range).fixed_decimals(0).suffix("°").update_while_editing(false)
}

fn slide(ui: &mut Ui, name: &str, about: &str, v: &mut f32, range: std::ops::RangeInclusive<f32>, step: f64, unit: &str) {
    row(ui, name, about, |ui| {
        let decimals = usize::from(step < 1.0);
        let r = ui.add(Slider::new(v, range).step_by(step).fixed_decimals(decimals).suffix(unit));
        r.widget_info(|| WidgetInfo::labeled(Role::Slider, true, name));
    });
}

/// Returns true when clicked. The caller decides whether the state changes.
fn switch(ui: &mut Ui, on: bool, name: &str) -> bool {
    let (rect, r) = ui.allocate_exact_size(vec2(46.0, 26.0), Sense::click());
    r.widget_info(|| WidgetInfo::selected(Role::CheckBox, ui.is_enabled(), on, name));
    let t = ui.ctx().animate_bool(r.id, on);
    let ring = if r.hovered() || r.has_focus() { WASHI } else { SEAM };
    let p = ui.painter();
    p.rect(rect, 13, if on { BRASS } else { CLOTH }, Stroke::new(1.0, ring), StrokeKind::Inside);
    let x = egui::lerp(rect.left() + 13.0..=rect.right() - 13.0, t);
    p.circle_filled(pos2(x, rect.center().y), 9.0, if on { INK } else { FADED });
    r.clicked()
}

/// Short notice on top of the picture.
fn badge(p: &Painter, center: Pos2, text: &str, color: Color32) {
    let galley = p.layout_no_wrap(text.into(), FontId::proportional(18.0), color);
    let tag = Rect::from_center_size(center, galley.size() + vec2(28.0, 16.0));
    p.rect_filled(tag, 8, INK);
    p.galley(tag.min + vec2(14.0, 8.0), galley, color);
}

/// German decimal comma, explicit sign, true minus.
fn deg(v: f32) -> String {
    let v = if v.abs() < 0.05 { 0.0 } else { v };
    format!("{v:+.1}°").replace('.', ",").replace('-', "−").replace("+0,0", " 0,0")
}

/// Whole degrees with sign.
fn whole(v: f32) -> String {
    format!("{v:+.0}°").replace('-', "−")
}

/// Camera frame corners, tilted by the roll angle.
fn viewfinder(p: &Painter, c: Pos2, roll: f32, color: Color32) {
    let rot = egui::emath::Rot2::from_angle(roll.to_radians());
    let half = vec2(19.0, 12.0);
    let to = |x: f32, y: f32| c + rot * vec2(x, y);
    for (sx, sy) in [(-1.0, -1.0), (1.0, -1.0), (1.0, 1.0), (-1.0, 1.0)] {
        let (x, y) = (sx * half.x, sy * half.y);
        p.add(Shape::line(vec![to(x - sx * 7.0, y), to(x, y), to(x, y - sy * 6.0)], Stroke::new(2.0, color)));
    }
    p.line_segment([to(-4.0, 0.0), to(4.0, 0.0)], Stroke::new(1.5, color));
    p.line_segment([to(0.0, -4.0), to(0.0, 4.0)], Stroke::new(1.5, color));
}

/// Gentle around the middle, full at the rim.
fn soften(v: f32, curve: f32) -> f32 {
    if v.abs() < 0.06 { 0.0 } else { v.signum() * v.abs().powf(curve) }
}

fn hold_cursor(ui: &Ui, r: &Response, armed: bool) {
    if r.hovered() || r.dragged() {
        ui.ctx().set_cursor_icon(match (armed, r.dragged()) {
            (false, _) => CursorIcon::NotAllowed,
            (true, true) => CursorIcon::Grabbing,
            (true, false) => CursorIcon::Grab,
        });
    }
}

/// Side length of the stick.
const PAD: f32 = 172.0;

/// Pan/tilt stick. Returns -1..=1 per axis while held.
fn pad(ui: &mut Ui, armed: bool, curve: f32, sent: [f32; 2]) -> Vec2 {
    let (rect, r) = ui.allocate_exact_size(Vec2::splat(PAD), Sense::drag());
    r.widget_info(|| WidgetInfo::labeled(Role::Canvas, armed, "Stick für Pan und Tilt"));
    hold_cursor(ui, &r, armed);
    let (c, radius) = (rect.center(), PAD / 2.0 - 2.0);
    let reach = radius - 26.0;
    let held = r.interact_pointer_pos().filter(|_| armed && r.dragged()).map(|p| {
        let d = p - c;
        d * (reach / d.length().max(reach))
    });
    let p = ui.painter();
    p.circle(c, radius, CLOTH, Stroke::new(1.0, SEAM));
    for d in [vec2(1.0, 0.0), vec2(-1.0, 0.0), vec2(0.0, 1.0), vec2(0.0, -1.0)] {
        p.line_segment([c + d * (radius - 14.0), c + d * (radius - 5.0)], Stroke::new(2.0, SEAM));
    }
    // Without a finger on it, the knob shows what the keyboard is sending.
    let knob = c + held.unwrap_or(vec2(sent[0], -sent[1]) * (reach / MAX_STICK));
    p.line_segment([c, knob], Stroke::new(3.0, if armed { BRASS } else { FOLD }));
    p.circle(knob, 23.0, if armed { BRASS } else { FOLD }, Stroke::new(3.0, INK));
    held.map_or(Vec2::ZERO, |d| vec2(soften(d.x / reach, curve), soften(-d.y / reach, curve)))
}

/// Roll lever that springs back.
fn roll_bar(ui: &mut Ui, armed: bool, sent: f32) -> f32 {
    let (track, r) = ui.allocate_exact_size(vec2(SIDE, 38.0), Sense::drag());
    r.widget_info(|| WidgetInfo::labeled(Role::Canvas, armed, "Hebel für Rollen"));
    hold_cursor(ui, &r, armed);
    let reach = track.width() / 2.0 - 19.0;
    let held =
        r.interact_pointer_pos().filter(|_| armed && r.dragged()).map(|p| ((p.x - track.center().x) / reach).clamp(-1.0, 1.0));
    let p = ui.painter();
    p.rect(track, CornerRadius::same(19), CLOTH, Stroke::new(1.0, SEAM), StrokeKind::Inside);
    p.text(track.left_center() + vec2(14.0, 0.0), Align2::LEFT_CENTER, "Rollen", FontId::proportional(14.0), FADED);
    let x = held.unwrap_or(sent / MAX_STICK) * reach;
    p.circle(track.center() + vec2(x, 0.0), 16.0, if armed { BRASS } else { FOLD }, Stroke::new(3.0, INK));
    held.map_or(0.0, |v| if v.abs() < 0.06 { 0.0 } else { v })
}

fn style(ctx: &egui::Context) {
    let mut fonts = egui::FontDefinitions::default();
    for (name, data, family) in [
        ("sans", &include_bytes!("../assets/AdwaitaSans-Regular.ttf")[..], FontFamily::Proportional),
        ("mono", &include_bytes!("../assets/AdwaitaMono-Regular.ttf")[..], FontFamily::Monospace),
    ] {
        fonts.font_data.insert(name.into(), std::sync::Arc::new(egui::FontData::from_static(data)));
        fonts.families.entry(family).or_default().insert(0, name.into());
    }
    ctx.set_fonts(fonts);
    ctx.set_theme(egui::Theme::Dark);
    ctx.all_styles_mut(|s| {
        for font in s.text_styles.values_mut() {
            font.size = font.size.max(15.0);
        }
        s.spacing.button_padding = vec2(14.0, 8.0);
        s.spacing.item_spacing = vec2(8.0, 7.0);
        s.spacing.slider_width = 120.0;
        s.interaction.selectable_labels = false;
        let v = &mut s.visuals;
        v.panel_fill = INK;
        v.extreme_bg_color = CLOTH;
        v.slider_trailing_fill = true;
        v.selection.bg_fill = SEAM;
        v.selection.stroke = Stroke::new(1.0, WASHI);
        let w = &mut v.widgets;
        for (state, fill, line) in [
            (&mut w.noninteractive, CLOTH, FOLD),
            (&mut w.inactive, FOLD, FOLD),
            (&mut w.hovered, SEAM, FADED),
            (&mut w.active, SEAM, WASHI),
            (&mut w.open, FOLD, SEAM),
        ] {
            state.bg_fill = fill;
            state.weak_bg_fill = fill;
            state.bg_stroke = Stroke::new(1.0, line);
            state.fg_stroke = Stroke::new(1.5, WASHI);
            state.corner_radius = CornerRadius::same(7);
            state.expansion = 0.0;
        }
    });
}

/// Keeps a slider's value while it is pulled, so the camera's report does not snap it back.
fn remember<T: Clone + Send + Sync + 'static>(ui: &Ui, id: egui::Id, r: &Response, v: T) {
    if r.dragged() {
        ui.data_mut(|d| d.insert_temp(id, v));
    } else {
        ui.data_mut(|d| d.remove::<T>(id));
    }
}

/// Mouse wheel over the picture: zoom, with Ctrl or Shift the focus. Up is tele and far.
/// Pairing and connecting Sony's Bluetooth remote.
fn remote_section(remote: &mut Option<crate::remote::Remote>, ui: &mut Ui) {
    use crate::remote::{Phase, Remote};
    let view = remote.as_ref().map(|r| r.view()).unwrap_or_default();
    row(
        ui,
        "Bluetooth-Fernbedienung",
        "Foto, Aufnahme, Zoom und Fokus ohne WLAN. Kein Bild: Das geht nur über WLAN oder Kabel.",
        |ui| {
            let mut want = None;
            match &view.phase {
                Phase::Connected(name) => {
                    if ui.button("Trennen").clicked()
                        && let Some(r) = remote.as_ref()
                    {
                        r.disconnect();
                    }
                    ui.label(RichText::new(name).color(WASHI));
                }
                Phase::Busy(what) => {
                    ui.spinner();
                    ui.label(what);
                }
                Phase::Off => {
                    if ui.button("Verbinden").clicked() {
                        want = Some(false);
                    }
                    if ui.button("Koppeln").on_hover_text("Nur einmal nötig").clicked() {
                        want = Some(true);
                    }
                }
            }
            if let Some(pairing) = want {
                let ctx = ui.ctx().clone();
                remote.get_or_insert_with(|| Remote::start(move || ctx.request_repaint())).connect(pairing);
            }
        },
    );
    if let Some(e) = &view.error {
        ui.label(RichText::new(e).size(12.0).color(BLUSH));
    }
    if !view.connected() {
        ui.label(
            RichText::new(
                "Koppeln: An der Kamera Menü → Netzwerk → Bluetooth-Fernbedienung auf Ein, dann unter Bluetooth \
                 „Kopplung“ starten und hier „Koppeln“ drücken. Danach genügt „Verbinden“. Die Kamera nimmt eventuell nur \
                 eine Fernbedienung zugleich: Solange Ashigaru verbunden ist, kann der Gimbal die Kamera vielleicht nicht \
                 auslösen.",
            )
            .size(12.0)
            .color(FADED),
        );
    }
}

fn wheel(ui: &Ui, camera: &Camera, remote: Option<&crate::remote::Remote>, acc: &mut [f32; 2], settings: &Settings) {
    use crate::remote::Hold;
    let (speed, length) = (settings.zoom_speed as i8, std::time::Duration::from_secs_f32(settings.zoom_notch));
    // Without Wi-Fi settings, the Bluetooth remote takes the wheel.
    let remote = remote.filter(|r| r.view().connected());
    let wifi = !camera.view().settings.is_empty();
    if !wifi && remote.is_none() {
        return;
    }
    for e in ui.input(|i| i.events.clone()) {
        if let egui::Event::MouseWheel { unit, delta, modifiers, .. } = e {
            let notches = match unit {
                egui::MouseWheelUnit::Point => 1.0 / 40.0,
                egui::MouseWheelUnit::Line => 1.0,
                egui::MouseWheelUnit::Page => 10.0,
            };
            let focus = modifiers.shift || modifiers.ctrl || modifiers.command;
            // Some systems turn Shift + wheel into sideways scrolling.
            let d = (delta.y + if focus { delta.x } else { 0.0 }) * notches;
            acc[usize::from(focus)] += d;
        }
    }
    if let (false, Some(r)) = (wifi, remote) {
        if acc[0].abs() >= 1.0 {
            let n = acc[0].trunc();
            r.hold_for(if n > 0.0 { Hold::Tele } else { Hold::Wide }, settings.zoom_speed, length.mul_f32(n.abs()));
            acc[0] -= n;
        }
        if acc[1].abs() >= 1.0 {
            let n = acc[1].trunc();
            let ms = 60 * u64::from(settings.focus_step) * n.abs() as u64;
            r.hold_for(
                if n > 0.0 { Hold::FocusOut } else { Hold::FocusIn },
                settings.focus_step,
                std::time::Duration::from_millis(ms),
            );
            acc[1] -= n;
        }
        return;
    }
    while acc[0].abs() >= 1.0 {
        camera.zoom_notch(acc[0].signum() as i8 * speed, length);
        acc[0] -= acc[0].signum();
    }
    if acc[1].abs() >= 1.0 {
        let step = acc[1].trunc();
        camera.order(Order::Focus((step * f32::from(settings.focus_step)).clamp(-7.0, 7.0) as i16));
        acc[1] -= step;
    }
}

/// One camera setting: a list to pick from, or steps for ranges and for settings the camera only lets step.
fn setting(ui: &mut Ui, camera: &Camera, p: &Prop, named: bool) {
    let Some(k) = sony::known(p.code) else { return };
    let now = sony::show(p.code, p.value);
    if !p.settable() {
        let text = if named { now } else { format!("{} {now}", k.name) };
        ui.label(RichText::new(text).color(FADED));
        return;
    }
    let hint = if named { String::new() } else { format!("{}: ", k.name) };
    ui.push_id(p.code, |ui| {
        if p.getset == 0 {
            if ui.small_button("◀").clicked() {
                camera.order(Order::Step(p.code, false));
            }
            ui.label(format!("{hint}{now}"));
            if ui.small_button("▶").clicked() {
                camera.order(Order::Step(p.code, true));
            }
        } else if let Some((low, high, step)) = p.range.filter(|_| named) {
            // A slider over the whole range; sent once let go.
            let id = ui.scope_id().with("slide");
            let mut v = ui.data(|d| d.get_temp::<i64>(id)).unwrap_or(p.value);
            let step = step.max(1);
            let r = ui
                .add(Slider::new(&mut v, low..=high).step_by(step as f64).custom_formatter(|v, _| sony::show(p.code, v as i64)));
            remember(ui, id, &r, v);
            if (r.drag_stopped() || (r.changed() && !r.dragged())) && v != p.value && p.accepts(v) {
                camera.order(Order::Set(p.code, v));
            }
        } else if let Some((low, high, step)) = p.range {
            let step = step.max(1) * if k.kind == Kind::Kelvin { 100.max(step) / step.max(1) } else { 1 };
            if ui.add_enabled(p.value > low, Button::new("−").small()).clicked() {
                camera.order(Order::Set(p.code, (p.value - step).max(low)));
            }
            ui.label(format!("{hint}{now}"));
            if ui.add_enabled(p.value < high, Button::new("+").small()).clicked() {
                camera.order(Order::Set(p.code, (p.value + step).min(high)));
            }
        } else {
            if named && k.kind.ordered() && p.choices.len() > 2 {
                // Pull through the camera's own values in order, e.g. every ISO or shutter step.
                let id = ui.scope_id().with("slide");
                let current = p.choices.iter().position(|c| *c == p.value).unwrap_or(0);
                let mut i = ui.data(|d| d.get_temp::<usize>(id)).unwrap_or(current);
                let shown = sony::show(p.code, p.choices[i.min(p.choices.len() - 1)]);
                let r = ui.add(Slider::new(&mut i, 0..=p.choices.len() - 1).show_value(false));
                ui.label(RichText::new(shown).monospace());
                remember(ui, id, &r, i);
                if (r.drag_stopped() || (r.changed() && !r.dragged())) && i != current {
                    camera.order(Order::Set(p.code, p.choices[i]));
                }
                return;
            }
            let combo = egui::ComboBox::from_id_salt("pick").selected_text(format!("{hint}{now}")).height(400.0);
            let r = combo.show_ui(ui, |ui| {
                for &c in &p.choices {
                    if ui.selectable_label(c == p.value, sony::show(p.code, c)).clicked() && c != p.value {
                        camera.order(Order::Set(p.code, c));
                    }
                }
            });
            r.response.widget_info(|| WidgetInfo::labeled(Role::ComboBox, true, format!("{} {now}", k.name)));
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use egui_kittest::{Harness, kittest::Queryable};
    use std::time::{Duration, Instant};

    fn harness(simulate: bool, size: [f32; 2]) -> Harness<'static, App> {
        Harness::builder().with_size(size).with_step_dt(0.05).wgpu().build_eframe(move |cc| {
            let mut settings = Settings::default();
            settings.positions = vec![(-90.0, 10.0), (45.0, -20.0)];
            if simulate {
                App::new(&cc.egui_ctx, settings, true)
            } else {
                // No scan: tests must not touch Bluetooth.
                style(&cc.egui_ctx);
                App::with(Engine::start(|| {}), settings, false)
            }
        })
    }

    fn until(h: &mut Harness<'static, App>, what: &str, f: impl Fn(&Snapshot) -> bool) {
        let end = Instant::now() + Duration::from_secs(8);
        while !f(&h.state().engine.snapshot()) {
            assert!(Instant::now() < end, "timeout: {what}");
            h.step();
            std::thread::sleep(Duration::from_millis(15));
        }
        h.run_steps(3);
    }

    fn wait(h: &mut Harness<'static, App>, what: &str, f: impl Fn(&Harness<'static, App>) -> bool) {
        let end = Instant::now() + Duration::from_secs(8);
        while !f(h) {
            assert!(Instant::now() < end, "timeout: {what}");
            h.step();
            std::thread::sleep(Duration::from_millis(15));
        }
    }

    /// Every control is inside the window and none covers another one or the picture.
    fn assert_layout(h: &Harness<'static, App>) {
        let window = h.ctx.content_rect();
        let mut all = Vec::new();
        for name in ["Blickfeld", "Anfahren", "Stick für Pan und Tilt", "Hebel für Rollen", "Zentrieren", "Foto auslösen"] {
            all.push((name, h.get_by_label(name).rect()));
        }
        for name in ["Stick-Tempo", "Ziel-Tempo"] {
            let union = h.get_all_by_label(name).map(|n| n.rect()).reduce(|a, b| a.union(b)).unwrap();
            all.push((name, union));
        }
        all.push(("Stopp", h.get_by_label_contains("Stopp  ␣").rect()));
        all.push(("Großbild", h.get_by_label("Großbild (F)").rect()));
        all.extend(h.query_by_label("Livebild").map(|n| ("Livebild", n.rect())));
        for (i, (name, r)) in all.iter().enumerate() {
            assert!(window.shrink(8.0).contains_rect(*r), "{name} leaves the window: {r:?}");
            for (other, o) in &all[i + 1..] {
                let both = r.intersect(*o);
                assert!(both.width() <= 0.5 || both.height() <= 0.5, "{name} {r:?} covers {other} {o:?}");
            }
        }
    }

    fn shot(h: &mut Harness<'static, App>, name: &str) {
        if let Some(dir) = std::env::var_os("ASHIGARU_SHOTS") {
            h.render().unwrap().save(std::path::Path::new(&dir).join(name)).unwrap();
        }
    }

    #[test]
    fn welcome_screen() {
        let mut h = harness(false, [1280.0, 800.0]);
        h.run_steps(3);
        h.get_by_label("Gimbal suchen");
        shot(&mut h, "welcome.png");
        h.get_by_label("Simulator öffnen").click();
        until(&mut h, "simulator", |s| s.simulated);
    }

    #[test]
    fn aim_go_and_stop() {
        let mut h = harness(true, [1280.0, 800.0]);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        shot(&mut h, "locked.png");
        let c = h.get_by_label("Blickfeld").rect().center();
        h.drag_at(c + vec2(50.0, -30.0));
        h.run_steps(2);
        h.drop_at(c + vec2(50.0, -30.0));
        h.run_steps(2);
        let (pan, tilt) = h.state().aim.expect("aim");
        assert!(pan > 30.0 && tilt > 10.0);
        h.get_by_label("Anfahren").click(); // still locked
        h.run_steps(5);
        assert!(h.state().engine.snapshot().target.is_none());
        h.get_by_label("Bewegung freigeben").click();
        until(&mut h, "armed", |s| s.armed);
        h.get_by_label("Anfahren").click();
        until(&mut h, "moving", |s| s.target.is_some());
        until(&mut h, "progress", |s| s.attitude.unwrap().0.pan > 8.0);
        assert_layout(&h);
        shot(&mut h, "moving.png");
        h.key_press(Key::Space);
        until(&mut h, "stopped", |s| s.target.is_none());
        assert!(h.state().engine.snapshot().armed);
    }

    #[test]
    fn keyboard_moves_only_while_held() {
        let mut h = harness(true, [920.0, 660.0]);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        h.key_down(Key::ArrowRight);
        h.run_steps(5);
        assert_eq!(h.state().engine.snapshot().stick, [0.0; 3]);
        h.get_by_label("Bewegung freigeben").click();
        until(&mut h, "moving", |s| s.stick[0] > 0.2);
        assert_layout(&h);
        shot(&mut h, "small.png");
        h.key_up(Key::ArrowRight);
        until(&mut h, "still", |s| s.stick == [0.0; 3]);
    }

    #[test]
    fn losing_window_focus_stops() {
        let mut h = harness(true, [1280.0, 800.0]);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        h.get_by_label("Bewegung freigeben").click();
        h.key_down(Key::D);
        until(&mut h, "moving", |s| s.stick[0] > 0.2);
        h.input_mut().focused = false;
        until(&mut h, "still", |s| s.stick == [0.0; 3]);
    }

    #[test]
    fn unknown_models_are_marked_and_work_without_telemetry() {
        let found = |name: &str, last| crate::link::Found {
            name: name.into(),
            address: bluer::Address::new([2, 0, 0, 0, 0, last]),
            address_type: bluer::AddressType::LePublic,
            rssi: -50,
        };
        let mut h = harness(false, [1280.0, 800.0]);
        let list = vec![found("DJI RS4 MINI-000000", 1), found("DJI RS3 MINI-000000", 2)];
        h.state().engine.pretend(Snapshot { found: list, scanned: true, ..Default::default() });
        h.run_steps(3);
        assert_eq!(h.get_all_by_label_contains("noch nicht getestet").count(), 1);
        shot(&mut h, "models.png");

        h.state().engine.pretend(Snapshot {
            phase: Phase::Connected("DJI RS3 MINI-000000".into()),
            since: Instant::now().checked_sub(Duration::from_secs(9)),
            armed: true,
            ..Default::default()
        });
        h.run_steps(3);
        h.get_by_label("Aufnahme starten");
        h.get_by_label("Aufnahme beenden");
        assert_layout(&h);
        shot(&mut h, "silent.png");
    }

    #[test]
    fn sleep_needs_confirmation() {
        let mut h = harness(true, [1280.0, 800.0]);
        until(&mut h, "status", |s| s.asleep == Some(false));
        h.get_by_label("Einstellungen").click();
        h.run_steps(3);
        h.get_by_role_and_label(Role::CheckBox, "Schlafmodus").click();
        h.run_steps(30);
        assert_eq!(h.state().engine.snapshot().asleep, Some(false));
        shot(&mut h, "settings.png");
        h.get_by_label("Jetzt schlafen").click();
        until(&mut h, "asleep", |s| s.asleep == Some(true));
        h.get_by_role_and_label(Role::CheckBox, "Pan umkehren").click();
        h.run_steps(3);
        assert!(h.state().settings.invert_pan);
        h.get_by_label("Zurücksetzen").click();
        h.run_steps(3);
        assert!(!h.state().settings.invert_pan && h.state().settings.positions.len() == 2);
    }

    #[test]
    fn inverted_pan_flips_keys_also_in_settings() {
        let mut h = harness(true, [920.0, 660.0]);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        h.state_mut().settings.invert_pan = true;
        h.get_by_label("Bewegung freigeben").click();
        h.key_down(Key::ArrowRight);
        until(&mut h, "moving left", |s| s.stick[0] < -0.2);
        h.get_by_label("Einstellungen").click();
        h.run_steps(3);
        shot(&mut h, "settings-small.png");
        h.key_up(Key::ArrowRight);
        until(&mut h, "still", |s| s.stick == [0.0; 3]);
    }

    #[test]
    fn camera_picture_while_steering() {
        for (size, name) in [([1280.0, 800.0], "camera.png"), ([920.0, 660.0], "camera-small.png")] {
            let mut h = harness(true, size);
            until(&mut h, "telemetry", |s| s.attitude.is_some());
            wait(&mut h, "camera list", |h| h.query_by_label_contains("Testbild").is_some());
            assert!(h.state().camera.is_none(), "no camera may start by itself");
            shot(&mut h, &format!("list-{name}"));
            h.get_by_label_contains("Testbild").click();
            wait(&mut h, "picture", |h| h.query_by_label("Livebild").is_some());
            h.get_by_label("Bewegung freigeben").click();
            h.key_down(Key::ArrowRight);
            until(&mut h, "moving", |s| s.stick[0] > 0.2);
            let r = h.get_by_label("Livebild").rect();
            assert!((r.aspect_ratio() - 16.0 / 9.0).abs() < 0.01, "{r:?}");
            assert_layout(&h);
            shot(&mut h, name);
            h.key_up(Key::ArrowRight);
            until(&mut h, "still", |s| s.stick == [0.0; 3]);
            // Pulling on the picture steers, letting go stops.
            h.drag_at(r.center());
            h.run_steps(2);
            h.hover_at(r.center() + vec2(-90.0, 0.0));
            until(&mut h, "pulled left", |s| s.stick[0] < -0.1);
            shot(&mut h, &format!("pull-{name}"));
            h.drop_at(r.center() + vec2(-90.0, 0.0));
            until(&mut h, "still again", |s| s.stick == [0.0; 3]);

            h.key_press(Key::F);
            h.run_steps(3);
            let large = h.get_by_label("Livebild").rect();
            assert!(large.width() > r.width() && h.query_by_label("Blickfeld").is_none());
            h.get_by_label_contains("Stopp  ␣");
            shot(&mut h, &format!("large-{name}"));
            h.get_by_label("Bewegung sperren");
            h.get_by_label("Großbild beenden (F)").click();
            h.run_steps(3);
            h.get_by_label("Kamera trennen").click();
            h.run_steps(3);
            assert!(h.state().camera.is_none());
        }
    }

    #[test]
    fn following_a_person_steers_and_space_ends_it() {
        let mut h = harness(true, [1280.0, 800.0]);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        wait(&mut h, "camera list", |h| h.query_by_label_contains("Testbild").is_some());
        h.get_by_label_contains("Testbild").click();
        wait(&mut h, "picture", |h| h.query_by_label("Livebild").is_some());
        h.get_by_label("Person verfolgen").click();
        h.run_steps(2);
        let r = h.get_by_label("Livebild").rect();
        let at = |x: f32, y: f32| r.min + vec2(x * r.width(), y * r.height());
        h.drag_at(at(0.15, 0.1));
        h.run_steps(2);
        h.hover_at(at(0.3, 0.4));
        h.run_steps(2);
        shot(&mut h, "follow-pick.png");
        h.drop_at(at(0.3, 0.4));
        h.run_steps(3);
        assert!(h.state().tracker.is_some(), "{:?}", h.state().track_note);
        // Locked: tracking shows, but nothing moves
        h.run_steps(5);
        assert_eq!(h.state().engine.snapshot().stick, [0.0; 3]);
        h.get_by_label("Bewegung freigeben").click();
        until(&mut h, "following to the left", |s| s.stick[0] < -0.02);
        shot(&mut h, "follow.png");
        // Own steering wins
        h.key_down(Key::ArrowRight);
        until(&mut h, "hands first", |s| s.stick[0] > 0.2);
        h.key_up(Key::ArrowRight);
        h.key_press(Key::Space);
        until(&mut h, "stopped", |s| s.stick == [0.0; 3]);
        assert!(h.state().tracker.is_none());
    }

    #[test]
    fn camera_failure_is_shown_without_gimbal() {
        let mut h = harness(false, [1280.0, 800.0]);
        let ctx = h.ctx.clone();
        h.state_mut().open(&ctx, Source::Video { path: "/dev/video-missing".into(), name: "Fehlt".into() });
        wait(&mut h, "error", |h| h.query_by_label("Erneut versuchen").is_some());
        shot(&mut h, "camera-error.png");
        h.get_by_label("Gimbal suchen");
    }

    #[test]
    fn camera_settings_and_zoom() {
        let mut h = harness(false, [1280.0, 800.0]);
        let ctx = h.ctx.clone();
        let (address, log) = wifi::tests::fake_camera(true);
        // Faster than the camera reports it can: stays at its slowest level
        h.state_mut().settings.zoom_speed = 3;
        h.state_mut().settings.focus_step = 2;
        h.state_mut().open(&ctx, Source::Wifi { address, id: [7; 16] });
        wait(&mut h, "settings", |h| h.query_by_label("Tele +").is_some());
        h.key_down(Key::Plus);
        h.run_steps(3);
        h.key_up(Key::Plus);
        std::thread::sleep(Duration::from_millis(500)); // the zoom stops by itself once nobody asks
        h.run_steps(3);
        h.get_by_label("Kamera-Einstellungen").click();
        h.run_steps(3);
        shot(&mut h, "camera-settings.png");
        h.get_all_by_label("Zoomart Nur optisch").next().unwrap().click();
        h.run_steps(3);
        h.get_by_label("Digitalzoom").click();
        h.run_steps(3);
        // Mouse wheel over the picture: zoom, with Shift the focus
        let centre = h.get_by_label("Livebild").rect().center();
        h.event(egui::Event::PointerMoved(centre));
        h.run_steps(2);
        let wheel = |ctrl| egui::Event::MouseWheel {
            unit: egui::MouseWheelUnit::Line,
            delta: vec2(0.0, 2.0),
            phase: egui::TouchPhase::Move,
            source: egui::MouseWheelSource::Unknown,
            modifiers: egui::Modifiers { ctrl, ..Default::default() },
        };
        h.event(wheel(false));
        h.event(wheel(true));
        h.run_steps(2);
        h.run_steps(3);
        std::thread::sleep(Duration::from_millis(500));
        h.state_mut().camera = None;
        let log = log.recv_timeout(Duration::from_secs(5)).unwrap();
        let writes: Vec<_> =
            log.iter().filter(|(op, ..)| matches!(op, 0x9205 | 0x9207)).map(|(op, p, d)| (*op, p[0], d.clone())).collect();
        assert_eq!(writes[..3], [(0x9207, 0xDD, vec![1]), (0x9207, 0xDD, vec![0]), (0x9205, 0x5F, vec![4])]);
        let mut rest = writes[3..].to_vec();
        rest.sort();
        assert_eq!(rest, [(0x9207, 0xD1, vec![4, 0]), (0x9207, 0xDD, vec![0]), (0x9207, 0xDD, vec![1])]);
    }

    #[test]
    fn typing_an_address_never_moves_the_gimbal() {
        let mut h = harness(false, [1280.0, 800.0]);
        h.state().engine.send(Request::Simulate);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        h.get_by_label("Bewegung freigeben").click();
        until(&mut h, "armed", |s| s.armed);
        *h.state().sources.lock().unwrap() = Some(Vec::new());
        *h.state().wifi.lock().unwrap() = Search::Done(Ok(vec!["192.168.1.23".parse().unwrap()]));
        h.run_steps(3);
        shot(&mut h, "wifi.png");
        assert!(h.query_by_label("Kamera unter 192.168.1.23").is_some());
        h.get_by_role(Role::TextInput).click();
        h.run_steps(3);
        h.key_down(Key::D);
        h.key_down(Key::ArrowRight);
        for _ in 0..10 {
            h.step();
            std::thread::sleep(Duration::from_millis(20));
            assert_eq!(h.state().engine.snapshot().stick, [0.0; 3]);
        }
        h.key_up(Key::D);
        h.key_up(Key::ArrowRight);
        h.key_press(Key::Escape); // leaves the field and stops
        h.run_steps(3);
        h.key_down(Key::D);
        until(&mut h, "moving again", |s| s.stick[0] > 0.2);
    }

    #[test]
    fn limits_are_adjustable_and_reach_the_engine() {
        let mut h = harness(true, [1280.0, 3000.0]);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        h.get_by_label("Einstellungen").click();
        h.run_steps(3);
        h.get_by_role_and_label(Role::CheckBox, "Auch beim freien Steuern").click();
        h.get_by_role_and_label(Role::CheckBox, "Raster").click();
        h.run_steps(3);
        assert!(h.state().settings.grid && !h.state().settings.rules.hold_stick);
        h.get_by_role_and_label(Role::CheckBox, "Auch beim freien Steuern").click();
        h.run_steps(3);
        h.state_mut().settings.rules.limits[0] = (-90.0, 10.0);
        h.state_mut().settings.rules.limits[1] = (-20.0, 80.0);
        h.run_steps(3);
        shot(&mut h, "limits.png");
        h.get_by_label("Bewegung freigeben").click();
        until(&mut h, "armed", |s| s.armed);
        h.key_down(Key::ArrowRight);
        until(&mut h, "held back", |s| s.limited);
        h.key_up(Key::ArrowRight);
        until(&mut h, "still", |s| s.stick == [0.0; 3]);
        h.state_mut().go(45.0, 0.0);
        until(&mut h, "target refused", |s| s.message.as_ref().is_some_and(|m| m.0.contains("Grenzen")));
        h.get_by_label("Zurücksetzen").click();
        h.run_steps(3);
        assert_eq!(h.state().settings.rules, Rules::default());
    }

    #[test]
    fn gimbal_settings_reach_the_gimbal() {
        let mut h = harness(true, [1280.0, 2600.0]);
        until(&mut h, "telemetry", |s| s.attitude.is_some());
        h.get_by_label("Einstellungen").click();
        h.run_steps(3);
        for label in ["Schnell", "Groß", "Direkt"] {
            h.get_by_label(label).click();
            h.run_steps(2);
        }
        until(&mut h, "confirmed by the gimbal", |s| s.params.len() == 3);
        let p = h.state().engine.snapshot().params;
        assert_eq!(p[&Param::FollowSpeed], LEVELS[2]);
        assert_eq!(p[&Param::Deadband], LEVELS[2]);
        assert_eq!(p[&Param::Responsive], 1);
        shot(&mut h, "gimbal-settings.png");
    }

    /// Every button stays inside the window, wide and narrow.
    #[test]
    fn nothing_is_cut_off() {
        for size in [[2324.0, 700.0], [1280.0, 720.0], [900.0, 640.0]] {
            let mut h = harness(true, size);
            h.state_mut().settings.positions = vec![(134.0, 14.0), (33.0, -2.0)];
            until(&mut h, "telemetry", |s| s.attitude.is_some());
            let ctx = h.ctx.clone();
            let (address, _log) = wifi::tests::fake_camera(true);
            h.state_mut().open(&ctx, Source::Wifi { address, id: [7; 16] });
            wait(&mut h, "settings", |h| h.query_by_label("Tele +").is_some());
            h.run_steps(3);
            shot(&mut h, &format!("layout-{}.png", size[0]));
            let screen = egui::Rect::from_min_size(egui::Pos2::ZERO, vec2(size[0], size[1]));
            let buttons: Vec<_> = h.query_all_by_role(Role::Button).map(|n| (format!("{n:?}"), n.rect())).collect();
            for (name, r) in &buttons {
                assert!(screen.expand(0.5).contains_rect(*r), "{name} cut off at {size:?}: {r:?}");
            }
            // Nothing drawn over anything else.
            for (i, (a, ra)) in buttons.iter().enumerate() {
                for (b, rb) in &buttons[i + 1..] {
                    let o = ra.intersect(*rb);
                    assert!(!o.is_positive() || o.area() < 4.0, "{a} overlaps {b} at {size:?}");
                }
            }
        }
    }

    /// The camera list reads from the top: first the cameras on the PC, then Wi-Fi.
    #[test]
    fn camera_list_reads_top_down() {
        let mut h = harness(false, [1280.0, 800.0]);
        h.run_steps(3);
        let pc = h.get_by_label_contains("Kamera am PC").rect();
        let wifi = h.get_by_label_contains("Sony über WLAN").rect();
        assert!(pc.top() < wifi.top(), "upside down: {pc:?} {wifi:?}");
        shot(&mut h, "camera-list.png");
    }

    #[test]
    fn german_numbers() {
        assert_eq!([deg(12.34), deg(-7.0), deg(-0.01)], ["+12,3°", "−7,0°", " 0,0°"]);
    }
}
