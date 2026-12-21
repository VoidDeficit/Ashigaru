//! Drives zoom or focus to a position the camera reports, in small steps. Sony bodies have no command to set
//! either directly, only "zoom this way" and "focus a step", and they report the new position late.

use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Target {
    /// Zoom bar position (low byte of 0xD25D), 0 at full wide.
    Zoom(i64),
    /// Focus position (0xE043), 0 at the far end, 0xFFFF at the near end.
    Focus(i64),
}

#[derive(Debug, PartialEq)]
pub enum Action {
    Wait,
    /// Zoom with this level for this long, then stop.
    Zoom(i8, Duration),
    /// Near/far step, -7 to 7, positive is far.
    Focus(i16),
    Done(Option<String>),
}

pub const ZOOM_TOLERANCE: i64 = 1;
pub const FOCUS_TOLERANCE: i64 = 250;
/// The zoom report follows about a second late (measured on a ZV-1 by ZVZoom).
const ZOOM_SETTLE: Duration = Duration::from_millis(1300);
const FOCUS_SETTLE: Duration = Duration::from_millis(450);
const ZOOM_TRIES: u32 = 8;
const FOCUS_TRIES: u32 = 80;

pub struct Seeker {
    pub target: Target,
    wait_until: Option<Instant>,
    tries: u32,
    /// Reading and pulse length of the last move, to learn how far a millisecond goes.
    last: Option<(i64, f64)>,
    ms_per_unit: f64,
    unmoved: u32,
}

impl Seeker {
    pub fn new(target: Target) -> Self {
        Seeker { target, wait_until: None, tries: 0, last: None, ms_per_unit: 7.5, unmoved: 0 }
    }

    pub fn next(&mut self, reading: Option<i64>, now: Instant) -> Action {
        if self.wait_until.is_some_and(|t| now < t) {
            return Action::Wait;
        }
        let Some(at) = reading else {
            return Action::Done(Some(match self.target {
                Target::Zoom(_) => "Die Kamera meldet keine Zoomstellung.".into(),
                Target::Focus(_) => "Die Kamera meldet keine Fokusposition.".into(),
            }));
        };
        match self.target {
            Target::Zoom(goal) => {
                let off = goal - at;
                if off.abs() <= ZOOM_TOLERANCE {
                    return Action::Done(None);
                }
                if let Some((before, ms)) = self.last {
                    let moved = (at - before).abs();
                    if moved > 0 {
                        // Learn, but never wildly.
                        self.ms_per_unit = (0.5 * self.ms_per_unit + 0.5 * ms / moved as f64).clamp(2.0, 60.0);
                    }
                }
                if self.tries >= ZOOM_TRIES {
                    return Action::Done(Some(format!("Zoom bleibt bei {at} statt {goal} stehen.")));
                }
                self.tries += 1;
                let ms = (off.abs() as f64 * self.ms_per_unit).clamp(40.0, 1000.0);
                self.last = Some((at, ms));
                let length = Duration::from_millis(ms as u64);
                self.wait_until = Some(now + length + ZOOM_SETTLE);
                Action::Zoom(off.signum() as i8, length)
            }
            Target::Focus(goal) => {
                let off = goal - at;
                if off.abs() <= FOCUS_TOLERANCE {
                    return Action::Done(None);
                }
                if let Some((before, _)) = self.last {
                    self.unmoved = if before == at { self.unmoved + 1 } else { 0 };
                }
                if self.unmoved >= 3 {
                    return Action::Done(Some("Die Fokusposition ändert sich nicht. Steht die Kamera auf Fokus Manuell?".into()));
                }
                if self.tries >= FOCUS_TRIES {
                    return Action::Done(Some("Fokus erreicht das Ziel nicht genau.".into()));
                }
                self.tries += 1;
                self.last = Some((at, 0.0));
                self.wait_until = Some(now + FOCUS_SETTLE);
                let size = match off.abs() {
                    d if d > 8000 => 7,
                    d if d > 1500 => 3,
                    _ => 1,
                };
                // A bigger number is nearer, a positive step goes far.
                Action::Focus(-(off.signum() as i16) * size)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn zoom_gets_there_and_learns() {
        let mut s = Seeker::new(Target::Zoom(60));
        let mut t = Instant::now();
        let mut at = 10i64;
        for _ in 0..8 {
            match s.next(Some(at), t) {
                Action::Zoom(dir, length) => at += dir as i64 * (length.as_millis() as i64 / 12), // slower lens
                Action::Done(e) => {
                    assert_eq!(e, None);
                    assert!((at - 60).abs() <= ZOOM_TOLERANCE);
                    return;
                }
                Action::Wait => unreachable!(),
                Action::Focus(_) => unreachable!(),
            }
            assert_eq!(s.next(Some(at), t), Action::Wait, "waits for the late report");
            t += Duration::from_secs(3);
        }
        panic!("never arrived, at {at}");
    }

    #[test]
    fn focus_steps_toward_and_gives_up_when_nothing_moves() {
        let mut s = Seeker::new(Target::Focus(1000));
        let t = Instant::now();
        assert_eq!(s.next(Some(20_000), t), Action::Focus(7), "far is positive");
        let mut s = Seeker::new(Target::Focus(1000));
        let mut t = Instant::now();
        let mut last = Action::Wait;
        for _ in 0..5 {
            last = s.next(Some(500), t);
            t += Duration::from_secs(1);
        }
        assert!(matches!(last, Action::Done(Some(_))));
        assert_eq!(Seeker::new(Target::Focus(1000)).next(Some(1100), t), Action::Done(None));
        assert!(matches!(Seeker::new(Target::Zoom(5)).next(None, t), Action::Done(Some(_))));
    }
}
