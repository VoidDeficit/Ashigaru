//! Remembered between starts, in the user's config folder only.

use crate::{motion::Rules, track::Follow};
use serde::{Deserialize, Serialize};
use std::{fs, path::PathBuf};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub rules: Rules,
    pub stick_limit: f32,
    pub roll_limit: f32,
    /// Exponent of the stick curve. 1 is even, more is gentler around the middle.
    pub curve: f32,
    /// Pixels to pull on the picture for full speed.
    pub reach: f32,
    pub grid: bool,
    /// Following a marked person in the picture.
    pub follow: Follow,
    /// Zoom speed level asked of the camera (it caps it at what it supports).
    pub zoom_speed: u8,
    /// How long one wheel notch zooms, in seconds.
    pub zoom_notch: f32,
    /// Focus step per wheel notch, 1 to 7.
    pub focus_step: u8,
    /// Connect to the Wi-Fi camera right after the start.
    pub auto_camera: bool,
    pub goto_speed: f32,
    pub positions: Vec<(f32, f32)>,
    pub invert_pan: bool,
    pub invert_tilt: bool,
    pub invert_roll: bool,
    pub auto_connect: bool,
    /// Bluetooth address of the gimbal the user picked last.
    pub last_gimbal: Option<String>,
    /// Address of the camera used over Wi-Fi last.
    pub camera_host: String,
    /// Random name the camera remembers after pairing.
    pub camera_id: Option<[u8; 16]>,
    #[serde(skip)]
    path: Option<PathBuf>,
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            rules: Rules::default(),
            stick_limit: 0.25,
            roll_limit: 0.5, // the gimbal may ignore less
            curve: 2.0,
            reach: 110.0,
            grid: false,
            follow: Follow::default(),
            zoom_speed: 1,
            zoom_notch: 0.15,
            focus_step: 1,
            auto_camera: false,
            goto_speed: 15.0,
            positions: Vec::new(),
            invert_pan: false,
            invert_tilt: false,
            invert_roll: false,
            auto_connect: false,
            last_gimbal: None,
            camera_host: String::new(),
            camera_id: None,
            path: None,
        }
    }
}

impl Settings {
    pub fn load() -> Self {
        let base =
            std::env::var_os("XDG_CONFIG_HOME").map(PathBuf::from).or_else(|| std::env::home_dir().map(|h| h.join(".config")));
        let path = base.map(|b| b.join("ashigaru/settings.json"));
        let mut s: Settings =
            path.as_ref().and_then(|p| fs::read(p).ok()).and_then(|d| serde_json::from_slice(&d).ok()).unwrap_or_default();
        s.path = path;
        s.rules = s.rules.checked();
        let sane = |v: f32, low: f32, high: f32, default: f32| if v.is_finite() { v.clamp(low, high) } else { default };
        s.stick_limit = sane(s.stick_limit, 0.05, 1.0, 0.25);
        s.roll_limit = sane(s.roll_limit, 0.05, 1.0, 0.5);
        s.curve = sane(s.curve, 1.0, 3.0, 2.0);
        s.reach = sane(s.reach, 60.0, 260.0, 110.0);
        s.follow = s.follow.checked();
        s.zoom_notch = sane(s.zoom_notch, 0.03, 1.0, 0.15);
        s.zoom_speed = s.zoom_speed.clamp(1, 8);
        s.focus_step = s.focus_step.clamp(1, 7);
        s
    }

    /// Back to the defaults, but keeps saved positions, the known gimbal and the paired camera.
    pub fn reset(&mut self) {
        *self = Settings {
            positions: std::mem::take(&mut self.positions),
            last_gimbal: self.last_gimbal.take(),
            camera_host: std::mem::take(&mut self.camera_host),
            camera_id: self.camera_id,
            path: self.path.take(),
            ..Settings::default()
        };
    }

    /// Created once, because a new one means pairing again.
    pub fn camera_id(&mut self) -> std::io::Result<[u8; 16]> {
        if let Some(id) = self.camera_id {
            return Ok(id);
        }
        let mut id = [0; 16];
        std::io::Read::read_exact(&mut fs::File::open("/dev/urandom")?, &mut id)?;
        self.camera_id = Some(id);
        Ok(id)
    }

    pub fn save(&self) {
        let Some(path) = &self.path else { return };
        let write = || -> anyhow::Result<()> {
            fs::create_dir_all(path.parent().unwrap_or(path))?;
            fs::write(path, serde_json::to_vec_pretty(self)?)?;
            Ok(())
        };
        if let Err(e) = write() {
            eprintln!("Einstellungen nicht gespeichert: {e:#}");
        }
    }
}
