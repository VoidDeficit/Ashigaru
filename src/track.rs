//! Follows a marked part of the camera picture (a person, a face, anything) by template matching, and turns
//! where it is into stick values. Runs entirely here: no model, no download, nothing sent to the gimbal but the
//! known stick command.

use eframe::egui::ColorImage;
use serde::{Deserialize, Serialize};

/// Width of the small grey picture the search runs on.
const WORK_WIDTH: usize = 192;
/// Below this match quality the target counts as not seen.
const SEEN: f32 = 0.5;
/// Above this the template slowly takes on the target's new look.
const ADAPT: f32 = 0.75;

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Follow {
    /// Stick per picture width off target.
    pub gain: f32,
    /// Most stick the follower uses, 0..1 of the stick speed.
    pub max: f32,
    /// No movement while the target is this close to its spot, share of the picture.
    pub deadzone: f32,
    /// Where in the picture the target is kept, 0..1 from the left and from the top.
    pub aim: (f32, f32),
    pub pan: bool,
    pub tilt: bool,
    /// 0 reacts at once, near 1 very calm.
    pub smoothing: f32,
    /// Seconds without seeing the target before following stops.
    pub patience: f32,
    /// Let the template follow changes in the target's look.
    pub adapt: bool,
    /// How far around the last spot to search, in target sizes.
    pub search: f32,
}

impl Default for Follow {
    fn default() -> Self {
        Follow {
            gain: 1.5,
            max: 0.5,
            deadzone: 0.04,
            aim: (0.5, 0.45),
            pan: true,
            tilt: true,
            smoothing: 0.5,
            patience: 1.5,
            adapt: true,
            search: 1.0,
        }
    }
}

impl Follow {
    pub fn checked(mut self) -> Self {
        let d = Follow::default();
        let sane = |v: f32, low: f32, high: f32, default: f32| if v.is_finite() { v.clamp(low, high) } else { default };
        self.gain = sane(self.gain, 0.2, 5.0, d.gain);
        self.max = sane(self.max, 0.05, 1.0, d.max);
        self.deadzone = sane(self.deadzone, 0.0, 0.3, d.deadzone);
        self.aim = (sane(self.aim.0, 0.1, 0.9, 0.5), sane(self.aim.1, 0.1, 0.9, 0.45));
        self.smoothing = sane(self.smoothing, 0.0, 0.95, d.smoothing);
        self.patience = sane(self.patience, 0.3, 10.0, d.patience);
        self.search = sane(self.search, 0.3, 3.0, d.search);
        self
    }

    /// Pan and tilt stick for a target centre (0..1 of the picture). Up in the picture is tilt up.
    pub fn stick(&self, centre: (f32, f32)) -> [f32; 2] {
        let axis = |off: f32| {
            let beyond = (off.abs() - self.deadzone).max(0.0) * off.signum();
            (beyond * self.gain).clamp(-self.max, self.max)
        };
        [if self.pan { axis(centre.0 - self.aim.0) } else { 0.0 }, if self.tilt { -axis(centre.1 - self.aim.1) } else { 0.0 }]
    }
}

struct Gray {
    data: Vec<f32>,
    w: usize,
    h: usize,
}

fn gray(img: &ColorImage) -> (Gray, f32) {
    let [iw, ih] = img.resolution();
    let f = iw.div_ceil(WORK_WIDTH).max(1);
    let (w, h) = (iw / f, ih / f);
    let mut data = vec![0.0; w * h];
    let px = img.pixels();
    for y in 0..h {
        for x in 0..w {
            let mut sum = 0u32;
            for dy in 0..f {
                let row = (y * f + dy) * iw + x * f;
                for p in &px[row..row + f] {
                    sum += 77 * p.r() as u32 + 150 * p.g() as u32 + 29 * p.b() as u32;
                }
            }
            data[y * w + x] = sum as f32 / (256 * f * f) as f32;
        }
    }
    (Gray { data, w, h }, 1.0 / f as f32)
}

pub struct Tracker {
    template: Vec<f32>,
    tw: usize,
    th: usize,
    /// Top left in the small picture.
    x: usize,
    y: usize,
    w: usize,
    h: usize,
    /// Match quality of the last picture, -1..1.
    pub score: f32,
    pub seen: bool,
}

impl Tracker {
    /// Starts on a box given as fractions of the picture: left, top, right, bottom.
    pub fn new(img: &ColorImage, area: [f32; 4]) -> Option<Self> {
        let (g, _) = gray(img);
        let px = |v: f32, n: usize| ((v.clamp(0.0, 1.0) * n as f32) as usize).min(n);
        let (x0, x1) = (px(area[0].min(area[2]), g.w), px(area[0].max(area[2]), g.w));
        let (y0, y1) = (px(area[1].min(area[3]), g.h), px(area[1].max(area[3]), g.h));
        let (tw, th) = (x1 - x0, y1 - y0);
        if tw < 6 || th < 6 || tw > g.w * 3 / 4 || th > g.h * 3 / 4 {
            return None;
        }
        let template = cut(&g, x0, y0, tw, th);
        Some(Tracker { template, tw, th, x: x0, y: y0, w: g.w, h: g.h, score: 1.0, seen: true })
    }

    /// Looks for the target in a new picture. Returns whether it was found.
    pub fn update(&mut self, img: &ColorImage, follow: &Follow) -> bool {
        let (g, _) = gray(img);
        if g.w != self.w || g.h != self.h {
            self.seen = false;
            return false;
        }
        let r = ((self.tw.max(self.th) as f32 * follow.search) as usize).max(4);
        let (x0, x1) = (self.x.saturating_sub(r), (self.x + r).min(g.w - self.tw));
        let (y0, y1) = (self.y.saturating_sub(r), (self.y + r).min(g.h - self.th));
        let (tmean, tnorm) = stats(&self.template);
        let mut best = (-2.0f32, self.x, self.y);
        for y in y0..=y1 {
            for x in x0..=x1 {
                let s = ncc(&g, x, y, self.tw, self.th, &self.template, tmean, tnorm);
                if s > best.0 {
                    best = (s, x, y);
                }
            }
        }
        self.score = best.0;
        self.seen = best.0 >= SEEN;
        if self.seen {
            (self.x, self.y) = (best.1, best.2);
            if follow.adapt && best.0 >= ADAPT {
                let now = cut(&g, self.x, self.y, self.tw, self.th);
                for (t, n) in self.template.iter_mut().zip(now) {
                    *t = 0.92 * *t + 0.08 * n;
                }
            }
        }
        self.seen
    }

    /// Left, top, right, bottom as fractions of the picture.
    pub fn area(&self) -> [f32; 4] {
        let (w, h) = (self.w as f32, self.h as f32);
        [self.x as f32 / w, self.y as f32 / h, (self.x + self.tw) as f32 / w, (self.y + self.th) as f32 / h]
    }

    pub fn centre(&self) -> (f32, f32) {
        let a = self.area();
        ((a[0] + a[2]) / 2.0, (a[1] + a[3]) / 2.0)
    }
}

fn cut(g: &Gray, x: usize, y: usize, w: usize, h: usize) -> Vec<f32> {
    (0..h).flat_map(|dy| g.data[(y + dy) * g.w + x..][..w].iter().copied()).collect()
}

fn stats(v: &[f32]) -> (f32, f32) {
    let mean = v.iter().sum::<f32>() / v.len() as f32;
    let norm = v.iter().map(|a| (a - mean) * (a - mean)).sum::<f32>().sqrt();
    (mean, norm)
}

/// Normalised cross correlation: 1 is the same picture, whatever the brightness.
#[allow(clippy::too_many_arguments)]
fn ncc(g: &Gray, x: usize, y: usize, w: usize, h: usize, t: &[f32], tmean: f32, tnorm: f32) -> f32 {
    let (mut sum, mut sq, mut cross) = (0.0f32, 0.0f32, 0.0f32);
    for dy in 0..h {
        let row = &g.data[(y + dy) * g.w + x..][..w];
        for (a, b) in row.iter().zip(&t[dy * w..][..w]) {
            sum += a;
            sq += a * a;
            cross += a * (b - tmean);
        }
    }
    let n = (w * h) as f32;
    let var = (sq - sum * sum / n).max(0.0);
    if var < 1e-3 || tnorm < 1e-3 { 0.0 } else { cross / (var.sqrt() * tnorm) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use eframe::egui::Color32;

    /// Grey noise with a bright figure at (fx, fy).
    fn scene(fx: usize, fy: usize) -> ColorImage {
        let (w, h): (usize, usize) = (384, 216);
        let mut seed = 7u32;
        let pixels = (0..w * h)
            .map(|i| {
                let (x, y) = (i % w, i / w);
                seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12345);
                let noise = (seed >> 24) as u8 / 4 + 60;
                let figure = x.abs_diff(fx) < 14 && y.abs_diff(fy) < 30;
                let head = x.abs_diff(fx) < 7 && y.abs_diff(fy - 30) < 7;
                let v = if head {
                    230
                } else if figure {
                    180 + (y % 8) as u8 * 6
                } else {
                    noise
                };
                Color32::from_gray(v)
            })
            .collect();
        ColorImage::new([w, h], pixels)
    }

    #[test]
    fn follows_a_walking_figure() {
        let first = scene(100, 120);
        let mut t = Tracker::new(&first, [80.0 / 384.0, 75.0 / 216.0, 120.0 / 384.0, 155.0 / 216.0]).unwrap();
        let follow = Follow::default();
        for step in 1..=20 {
            let x = 100 + step * 6;
            assert!(t.update(&scene(x, 120), &follow), "lost at step {step}");
            let (cx, _) = t.centre();
            assert!((cx * 384.0 - x as f32).abs() < 8.0, "step {step}: {} vs {x}", cx * 384.0);
        }
    }

    #[test]
    fn notices_when_the_target_is_gone() {
        let mut t = Tracker::new(&scene(100, 120), [80.0 / 384.0, 75.0 / 216.0, 120.0 / 384.0, 155.0 / 216.0]).unwrap();
        let empty = scene(9999, 9999);
        assert!(!t.update(&empty, &Follow::default()));
    }

    #[test]
    fn tiny_or_huge_boxes_are_refused() {
        let img = scene(100, 120);
        assert!(Tracker::new(&img, [0.5, 0.5, 0.51, 0.51]).is_none());
        assert!(Tracker::new(&img, [0.0, 0.0, 1.0, 1.0]).is_none());
    }

    #[test]
    fn stick_points_at_the_target_and_rests_inside_the_deadzone() {
        let f = Follow::default();
        assert_eq!(f.stick((0.5, 0.45)), [0.0, 0.0]);
        let [pan, tilt] = f.stick((0.9, 0.1));
        assert!(pan > 0.0 && tilt > 0.0, "right and up");
        assert!(pan <= f.max && tilt <= f.max);
        let off = Follow { pan: false, ..f }.stick((0.9, 0.45));
        assert_eq!(off, [0.0, 0.0]);
        let nonsense = Follow { gain: f32::NAN, max: 7.0, ..f }.checked();
        assert_eq!((nonsense.gain, nonsense.max), (f.gain, 1.0));
    }
}
