//! Decides what is sent and when. No I/O and no clock of its own, so every safety rule can be tested.

use crate::protocol::{Attitude, Command, WAYPOINT_S};
use serde::{Deserialize, Serialize};
use std::time::{Duration, Instant};

pub const TICK: Duration = Duration::from_millis(66);
/// A stick value expires after this time unless the UI refreshes it.
pub const DEADMAN: Duration = Duration::from_millis(300);
/// Telemetry arrives about once per second. Older than this counts as lost.
pub const MAX_ATTITUDE_AGE: Duration = Duration::from_millis(3000);
pub const MAX_STICK: f32 = 1.0;
/// Widest limits (pan, tilt, roll) the user may set, in degrees both ways.
pub const WIDEST: [f32; 3] = [180.0, 90.0, 90.0];
/// Smallest distance between a lower and an upper limit.
pub const NARROWEST: f32 = 10.0;
pub const SPEED_RANGE: std::ops::RangeInclusive<f32> = 5.0..=90.0;

/// Seconds of travel to keep free before a limit, for the radio delay and the motors.
const BRAKING: f32 = 0.35;
/// Degrees per second at full stick: the maximum DJI states, used until it has been measured, and the least to assume.
const FIRST_SPEED: f32 = 360.0;
const MIN_SPEED: f32 = 40.0;
const NEUTRAL_TAIL: u8 = 5;
const WAYPOINT_EVERY: Duration = Duration::from_millis(500);

/// What the user may tune. Deadman, stop and the lock after connecting are not in here on purpose.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Rules {
    /// Lower and upper limit for pan, tilt and roll. Targets always obey them (roll has no targets).
    pub limits: [(f32, f32); 3],
    /// Obey the limits with the stick, too.
    pub hold_stick: bool,
    /// Seconds from standstill to full stick.
    pub ramp: f32,
}

impl Default for Rules {
    fn default() -> Self {
        Rules { limits: [(-180.0, 180.0), (-60.0, 60.0), (-30.0, 30.0)], hold_stick: true, ramp: 0.7 }
    }
}

impl Rules {
    /// The settings file can be edited by hand, so nothing in it is trusted.
    pub fn checked(mut self) -> Self {
        let default = Rules::default();
        for ((l, widest), default) in self.limits.iter_mut().zip(WIDEST).zip(default.limits) {
            let ok = l.0.is_finite() && l.1.is_finite() && l.0 >= -widest && l.1 <= widest && l.1 - l.0 >= NARROWEST;
            if !ok {
                *l = default;
            }
        }
        self.ramp = if self.ramp.is_finite() { self.ramp.clamp(0.2, 3.0) } else { default.ramp };
        self
    }
}

struct Plan {
    from: Attitude,
    to: Attitude,
    start: Instant,
    seconds: f32,
    next: Instant,
}

impl Plan {
    fn at(&self, now: Instant, ahead: f32) -> (Attitude, bool) {
        let f = ((now - self.start).as_secs_f32() + ahead) / self.seconds;
        let mix = |a: f32, b: f32| a + (b - a) * f.min(1.0);
        let (a, b) = (self.from, self.to);
        (Attitude { pan: mix(a.pan, b.pan), tilt: mix(a.tilt, b.tilt), roll: a.roll }, f >= 1.0)
    }
}

pub struct Motion {
    armed: bool,
    want: [f32; 3], // pan, tilt, roll
    now: [f32; 3],
    fresh: Option<Instant>,
    tail: u8,
    plan: Option<Plan>,
    attitude: Option<(Attitude, Instant)>,
    /// Stick times seconds since the last report.
    pushed: [f32; 3],
    /// First push since the last report.
    since: [Option<Instant>; 3],
    /// Measured degrees per second at full stick.
    speed: [f32; 3],
    rules: Rules,
    limited: bool,
}

impl Default for Motion {
    fn default() -> Self {
        Motion {
            armed: false,
            want: [0.0; 3],
            now: [0.0; 3],
            fresh: None,
            tail: 0,
            plan: None,
            attitude: None,
            pushed: [0.0; 3],
            since: [None; 3],
            speed: [FIRST_SPEED; 3],
            rules: Rules::default(),
            limited: false,
        }
    }
}

impl Motion {
    pub fn armed(&self) -> bool {
        self.armed
    }

    pub fn target(&self) -> Option<Attitude> {
        self.plan.as_ref().map(|p| p.to)
    }

    pub fn stick(&self) -> [f32; 3] {
        self.now
    }

    /// The stick is being held back by a limit right now.
    pub fn limited(&self) -> bool {
        self.limited
    }

    pub fn set_rules(&mut self, rules: Rules) {
        self.rules = rules.checked();
        // A running move may lead somewhere that is no longer allowed.
        if self.plan.as_ref().is_some_and(|p| !self.allows(p.to.pan, p.to.tilt)) {
            self.stop();
        }
    }

    /// Everything back to the start, except what the user has tuned.
    pub fn reset(&mut self) {
        *self = Motion { rules: self.rules, ..Motion::default() };
    }

    fn allows(&self, pan: f32, tilt: f32) -> bool {
        let [p, t, _] = self.rules.limits;
        (p.0..=p.1).contains(&pan) && (t.0..=t.1).contains(&tilt)
    }

    pub fn set_attitude(&mut self, a: Attitude, now: Instant) {
        if let Some((b, t)) = self.attitude
            && (0.2..3.0).contains(&(now - t).as_secs_f32())
        {
            // Pan jumps from 180 to -180.
            let pan = (a.pan - b.pan + 540.0).rem_euclid(360.0) - 180.0;
            for (i, way) in [pan, a.tilt - b.tilt, a.roll - b.roll].into_iter().enumerate() {
                // Learn how fast this gimbal really is. Believe "faster" at once and "slower" step by step.
                if self.pushed[i].abs() > 0.02 && way.abs() > 0.5 && way * self.pushed[i] > 0.0 {
                    let speed = (way / self.pushed[i] * 1.25).clamp(MIN_SPEED, 400.0);
                    // A push right before the report has not had its effect yet and would look too slow.
                    let settled = self.since[i].is_some_and(|s| now - s > Duration::from_millis(400));
                    self.speed[i] = if speed > self.speed[i] {
                        speed
                    } else if !settled {
                        self.speed[i]
                    } else {
                        self.speed[i] * 0.4 + speed * 0.6
                    };
                }
            }
        }
        self.pushed = [0.0; 3];
        self.since = [None; 3];
        self.attitude = Some((a, now));
    }

    /// Slows the stick down before a limit and lets it only move back beyond it. Reports come once per second, so
    /// in between the position is estimated from what the stick has done since.
    fn within_limits(&self, want: [f32; 3], now: Instant) -> [f32; 3] {
        // Models that never report a position cannot be limited. The interface says so.
        let Some((a, seen)) = self.attitude.filter(|_| self.rules.hold_stick) else { return want };
        if now - seen > MAX_ATTITUDE_AGE {
            return [0.0; 3];
        }
        let at = [a.pan, a.tilt, a.roll];
        [0, 1, 2].map(|i| {
            let (low, high) = self.rules.limits[i];
            if i == 0 && high - low >= 360.0 {
                return want[i]; // all the way round
            }
            let guess = at[i] + self.pushed[i] * self.speed[i];
            let room = |pos: f32| if want[i] > 0.0 { high - pos } else { pos - low };
            let most = (room(at[i]).min(room(guess)) / (self.speed[i] * BRAKING)).max(0.0);
            if most < 0.01 { 0.0 } else { want[i].clamp(-most, most) }
        })
    }

    pub fn arm(&mut self, on: bool) {
        if !on {
            self.stop();
        }
        self.armed = on;
    }

    /// Drops all movement at once and queues neutral frames. Works whether armed or not.
    pub fn stop(&mut self) {
        self.want = [0.0; 3];
        self.now = [0.0; 3];
        self.fresh = None;
        self.plan = None;
        self.tail = NEUTRAL_TAIL;
    }

    pub fn velocity(&mut self, v: [f32; 3], now: Instant) {
        if !self.armed {
            return;
        }
        self.want = v.map(|x| if x.is_finite() { x.clamp(-MAX_STICK, MAX_STICK) } else { 0.0 });
        self.fresh = Some(now);
        if self.want != [0.0; 3] {
            self.plan = None; // the hand on the stick always wins
        }
    }

    pub fn goto(&mut self, pan: f32, tilt: f32, speed: f32, now: Instant) -> Result<(), &'static str> {
        if !self.armed {
            return Err("Bewegung ist gesperrt");
        }
        if !(self.allows(pan, tilt) && speed.is_finite()) {
            return Err("Ziel liegt außerhalb deiner Grenzen");
        }
        let from = match self.attitude {
            Some((a, t)) if now - t < MAX_ATTITUDE_AGE => a,
            _ => return Err("Keine aktuelle Lage vom Gimbal"),
        };
        let speed = speed.clamp(*SPEED_RANGE.start(), *SPEED_RANGE.end());
        let way = (pan - from.pan).abs().max((tilt - from.tilt).abs());
        self.stop();
        self.tail = 0;
        self.plan = Some(Plan {
            from,
            to: Attitude { pan, tilt, roll: from.roll },
            start: now,
            seconds: (way / speed).max(WAYPOINT_S),
            next: now,
        });
        Ok(())
    }

    /// Call once per [`TICK`]. Returns the command to send now, if any.
    pub fn tick(&mut self, now: Instant) -> Option<Command> {
        if let Some(plan) = &mut self.plan {
            if self.attitude.is_none_or(|(_, t)| now - t > MAX_ATTITUDE_AGE) {
                self.stop();
            } else if now >= plan.next {
                // Aim one waypoint ahead. If the link dies, the gimbal has at most WAYPOINT_S of travel left.
                let (p, last) = plan.at(now, WAYPOINT_S);
                plan.next = now + WAYPOINT_EVERY;
                if last {
                    self.plan = None;
                }
                return Some(Command::Waypoint { pan: p.pan, tilt: p.tilt, roll: p.roll });
            } else {
                return None;
            }
        }
        if self.fresh.is_none_or(|t| now - t > DEADMAN) {
            self.want = [0.0; 3];
        }
        let allowed = self.within_limits(self.want, now);
        self.limited = allowed != self.want;
        let ramp = TICK.as_secs_f32() / self.rules.ramp;
        for (cur, want) in self.now.iter_mut().zip(allowed) {
            // Speeding up is ramped, slowing down is immediate.
            *cur = if want.abs() < cur.abs() || want * *cur < 0.0 { want } else { *cur + (want - *cur).clamp(-ramp, ramp) };
        }
        for i in 0..3 {
            self.pushed[i] += self.now[i] * TICK.as_secs_f32();
            if self.now[i] != 0.0 {
                self.since[i].get_or_insert(now);
            }
        }
        if self.now != [0.0; 3] {
            self.tail = NEUTRAL_TAIL;
        } else if self.tail > 0 {
            self.tail -= 1;
        } else {
            return None;
        }
        let [pan, tilt, roll] = self.now;
        Some(Command::Stick { pan, tilt, roll })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const HOME: Attitude = Attitude { pan: 0.0, tilt: 0.0, roll: 0.0 };
    const NEUTRAL: Command = Command::Stick { pan: 0.0, tilt: 0.0, roll: 0.0 };

    fn armed(t: Instant) -> Motion {
        let mut m = Motion::default();
        m.arm(true);
        m.set_attitude(HOME, t);
        m
    }

    #[test]
    fn silent_until_told_to_move() {
        let t = Instant::now();
        let mut m = Motion::default();
        m.velocity([0.5; 3], t);
        assert!(m.goto(10.0, 0.0, 20.0, t).is_err());
        assert!((0..50).all(|i| m.tick(t + TICK * i).is_none()));
    }

    #[test]
    fn ramps_up_and_respects_the_cap() {
        let t = Instant::now();
        let mut m = armed(t);
        let mut last = 0.0;
        for i in 0..20 {
            m.velocity([9.0, f32::NAN, 0.0], t + TICK * i);
            let Some(Command::Stick { pan, tilt, .. }) = m.tick(t + TICK * i) else { panic!() };
            assert!(pan <= MAX_STICK && pan - last <= 0.066 / 0.7 + 1e-6 && tilt == 0.0);
            last = pan;
        }
        assert_eq!(last, MAX_STICK);
    }

    #[test]
    fn deadman_stops_when_the_ui_goes_quiet() {
        let t = Instant::now();
        let mut m = armed(t);
        m.velocity([0.3, 0.0, 0.0], t);
        let sent: Vec<_> = (0..40).filter_map(|i| m.tick(t + TICK * i).map(|c| (i, c))).collect();
        let moving = sent.iter().rfind(|(_, c)| *c != NEUTRAL).unwrap().0;
        assert!(TICK * moving <= DEADMAN);
        assert_eq!(sent.iter().filter(|(_, c)| *c == NEUTRAL).count(), 5);
    }

    #[test]
    fn stop_and_disarm_send_neutral_at_once() {
        for disarm in [false, true] {
            let t = Instant::now();
            let mut m = armed(t);
            m.velocity([0.5, 0.5, 0.5], t);
            m.tick(t);
            if disarm {
                m.arm(false)
            } else {
                m.stop()
            }
            assert_eq!(m.tick(t + TICK), Some(NEUTRAL));
        }
    }

    #[test]
    fn goto_is_split_into_short_steps() {
        let t = Instant::now();
        let mut m = armed(t);
        m.goto(90.0, -30.0, 30.0, t).unwrap();
        let (mut last, mut n) = (0.0, 0);
        for i in 0..100 {
            let now = t + TICK * i;
            m.set_attitude(HOME, now);
            if let Some(Command::Waypoint { pan, .. }) = m.tick(now) {
                // never further ahead than one second of travel
                assert!(pan <= (now - t).as_secs_f32() * 30.0 + 30.0 + 0.01);
                (last, n) = (pan, n + 1);
            }
        }
        assert_eq!(last, 90.0);
        assert!(n >= 4 && m.target().is_none());
    }

    #[test]
    fn stop_or_lost_telemetry_ends_a_goto() {
        let t = Instant::now();
        let mut m = armed(t);
        m.goto(180.0, 0.0, 5.0, t).unwrap();
        m.tick(t);
        m.stop();
        assert!((1..60).all(|i| !matches!(m.tick(t + TICK * i), Some(Command::Waypoint { .. }))));

        m.goto(180.0, 0.0, 5.0, t).unwrap();
        let late = t + MAX_ATTITUDE_AGE + TICK;
        assert_eq!(m.tick(late), Some(NEUTRAL));
        assert!(m.target().is_none());
        assert!(m.goto(10.0, 0.0, 5.0, late).is_err());
    }

    #[test]
    fn goto_rejects_bad_targets() {
        let t = Instant::now();
        let mut m = armed(t);
        for (p, y) in [(181.0, 0.0), (0.0, 61.0), (f32::NAN, 0.0), (0.0, f32::INFINITY)] {
            assert!(m.goto(p, y, 20.0, t).is_err());
        }
    }

    fn stick_at(m: &mut Motion, v: [f32; 3], t: Instant) -> [f32; 3] {
        for i in 0..30 {
            // A standing gimbal that keeps reporting the same position
            m.velocity(v, t + TICK * i);
            m.tick(t + TICK * i);
        }
        m.stick()
    }

    #[test]
    fn stick_only_moves_back_beyond_a_limit() {
        let t = Instant::now();
        for beyond in [30.0, 47.0] {
            let mut m = armed(t);
            m.set_attitude(Attitude { roll: beyond, ..HOME }, t);
            assert_eq!(stick_at(&mut m, [0.0, 0.0, 0.5], t)[2], 0.0);
            assert!(m.limited());
            for i in 0..10 {
                m.set_attitude(Attitude { roll: beyond, ..HOME }, t + TICK * i);
                m.velocity([0.0, 0.0, -0.3], t + TICK * i);
                m.tick(t + TICK * i);
            }
            assert_eq!(m.stick()[2], -0.3);
        }
        // Pan has the full circle by default, so it is never held back.
        assert_eq!(stick_at(&mut armed(t), [1.0, 0.0, 0.0], t)[0], 1.0);
    }

    /// Full stick into a narrow range, with gimbals of very different speed that report once per second and lag behind.
    #[test]
    fn full_speed_stays_inside_the_limits() {
        for speed in [30.0, 90.0, 180.0, 300.0] {
            let t = Instant::now();
            let mut m = armed(t);
            let mut rules = Rules { ramp: 0.2, ..Rules::default() };
            rules.limits[1] = (-5.0, 17.0);
            m.set_rules(rules);
            let (mut tilt, mut lag) = (0.0f32, [0.0f32; 2]);
            let (mut low, mut high) = (0.0f32, 0.0f32);
            for i in 0..300u32 {
                let now = t + TICK * i;
                if i % 15 == 0 {
                    m.set_attitude(Attitude { tilt, ..HOME }, now);
                }
                let up = if i / 100 % 2 == 0 { 1.0 } else { -1.0 };
                m.velocity([0.0, up, 0.0], now);
                m.tick(now);
                tilt += lag[0] * speed * TICK.as_secs_f32();
                lag = [lag[1], m.stick()[1]];
                (low, high) = (low.min(tilt), high.max(tilt));
            }
            println!("{speed} deg/s: {low:.1}..{high:.1}");
            assert!(high > 14.0 && low < -2.0, "{speed}: does not use the range, {low}..{high}");
            assert!(high < 22.0 && low > -10.0, "{speed}: overshoots, {low}..{high}");
        }
    }

    #[test]
    fn limits_need_a_position() {
        let t = Instant::now();
        let mut m = Motion::default();
        m.arm(true);
        assert_eq!(stick_at(&mut m, [0.5; 3], t), [0.5; 3]); // never reported one
        m.set_attitude(HOME, t);
        assert_eq!(stick_at(&mut m, [0.5; 3], t + MAX_ATTITUDE_AGE + TICK), [0.0; 3]); // lost it
    }

    #[test]
    fn targets_follow_changed_limits() {
        let t = Instant::now();
        let mut m = armed(t);
        assert!(m.goto(0.0, 80.0, 20.0, t).is_err());
        let mut rules = Rules::default();
        rules.limits[1] = (-90.0, 90.0);
        m.set_rules(rules);
        m.goto(0.0, 80.0, 20.0, t).unwrap();
        m.set_rules(Rules::default());
        assert!(m.target().is_none());
        assert_eq!(m.tick(t), Some(NEUTRAL));
        m.reset();
        assert!(!m.armed());
    }

    #[test]
    fn nonsense_in_the_settings_file_is_replaced() {
        let bad = Rules { limits: [(-500.0, 10.0), (20.0, 10.0), (f32::NAN, 5.0)], hold_stick: true, ramp: 0.0 }.checked();
        assert_eq!(bad.limits, Rules::default().limits);
        assert!(bad.ramp >= 0.2 && bad.hold_stick);
    }

    #[test]
    fn stick_overrides_goto() {
        let t = Instant::now();
        let mut m = armed(t);
        m.goto(90.0, 0.0, 10.0, t).unwrap();
        m.velocity([0.0, 0.2, 0.0], t);
        assert!(m.target().is_none());
        assert!(matches!(m.tick(t), Some(Command::Stick { .. })));
    }
}
