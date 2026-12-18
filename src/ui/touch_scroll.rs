//! Choose one direction when an Android drag starts over a horizontal shelf.

use egui::{Context, Event, Id, LayerId, Pos2, Rect, TouchDeviceId, TouchId, TouchPhase, Ui};

const SLOP: f32 = 5.0;
const COAST_DECAY: f32 = 0.32;
const MAX_FLING_SPEED: f32 = 6000.0;
const COAST_MIN_SPEED: f32 = 15.0;
const RELEASE_WINDOW: f64 = 0.08;
pub(super) const PULL_THRESHOLD: f32 = 58.0;
const PULL_MAX: f32 = 96.0;
const PULL_DAMPING: f32 = 0.48;
const PULL_SPIN_SECS: f64 = 0.85;
type Finger = (TouchDeviceId, TouchId);

#[derive(Clone)]
struct Shelf {
    id: Id,
    bounds: Rect,
    layer: LayerId,
}

#[derive(Clone, Copy)]
enum Axis {
    Horizontal,
    Vertical,
}

#[derive(Clone)]
struct Swipe {
    finger: Finger,
    shelf: Id,
    start: Pos2,
    pointer: Pos2,
    axis: Option<Axis>,
    interrupted: bool,
    last_movement: f64,
    velocity: f32,
}

#[derive(Clone, Copy)]
struct Coast {
    shelf: Id,
    velocity: f32,
    time: f64,
}

#[derive(Clone, Copy)]
struct PullTarget {
    pass: u64,
    bounds: Rect,
    layer: LayerId,
    at_top: bool,
}

#[derive(Clone, Copy)]
struct PullGesture {
    finger: Finger,
    start: Pos2,
    pull: f32,
    active: bool,
    canceled: bool,
}

#[derive(Clone, Default)]
struct Shelves {
    pass: u64,
    regions: Vec<Shelf>,
    fingers: Vec<Finger>,
    swipe: Option<Swipe>,
    delta: Option<(Id, f32)>,
    coast: Option<Coast>,
    pull_target: Option<PullTarget>,
    pull: Option<PullGesture>,
    pull_triggered: bool,
    pull_spin_until: f64,
}

impl Shelves {
    fn touch_at(&mut self, finger: Finger, phase: TouchPhase, pos: Pos2, shelf: Option<Id>, pull_allowed: bool, time: f64) -> Option<Pos2> {
        match phase {
            TouchPhase::Start => {
                self.coast = None;
                self.delta = None;
                if !self.fingers.contains(&finger) {
                    self.fingers.push(finger);
                }
                if self.fingers.as_slice() == [finger] {
                    self.swipe = shelf.map(|shelf| Swipe {
                        finger,
                        shelf,
                        start: pos,
                        pointer: pos,
                        axis: None,
                        interrupted: false,
                        last_movement: time,
                        velocity: 0.0,
                    });
                    self.pull = pull_allowed.then_some(PullGesture {
                        finger,
                        start: pos,
                        pull: 0.0,
                        active: false,
                        canceled: false,
                    });
                } else {
                    if let Some(swipe) = &mut self.swipe {
                        swipe.interrupted = true;
                    }
                    if let Some(pull) = &mut self.pull {
                        pull.canceled = true;
                        pull.pull = 0.0;
                    }
                }
                None
            }
            TouchPhase::Move => {
                let mut horiz = false;
                let projected = if let Some(swipe) = self.swipe.as_mut().filter(|swipe| swipe.finger == finger) {
                    if swipe.interrupted {
                        Some(swipe.pointer)
                    } else {
                        if swipe.axis.is_none() {
                            let movement = pos - swipe.start;
                            if movement.x.abs().max(movement.y.abs()) < SLOP {
                                return Some(swipe.start);
                            }
                            swipe.axis = Some(if movement.x.abs() > movement.y.abs() {
                                Axis::Horizontal
                            } else {
                                Axis::Vertical
                            });
                        }
                        match swipe.axis.expect("drag direction chosen") {
                            Axis::Horizontal => {
                                horiz = true;
                                let dx = pos.x - swipe.pointer.x;
                                if dx != 0.0 {
                                    self.delta.get_or_insert((swipe.shelf, 0.0)).1 += dx;
                                    let elapsed = time - swipe.last_movement;
                                    let speed = (dx / elapsed.clamp(1.0 / 120.0, RELEASE_WINDOW) as f32)
                                        .clamp(-MAX_FLING_SPEED, MAX_FLING_SPEED);
                                    swipe.velocity = if elapsed > RELEASE_WINDOW || swipe.velocity == 0.0 {
                                        speed
                                    } else {
                                        0.55 * swipe.velocity + 0.45 * speed
                                    };
                                    swipe.last_movement = time;
                                }
                                swipe.pointer.x = pos.x;
                            }
                            Axis::Vertical => swipe.pointer.y = pos.y,
                        }
                        Some(swipe.pointer)
                    }
                } else {
                    None
                };
                if let Some(pull) = &mut self.pull
                    && pull.finger == finger
                {
                    if horiz || pull.canceled {
                        pull.canceled = true;
                        pull.pull = 0.0;
                    } else {
                        let delta = pos - pull.start;
                        if !pull.active && delta.x.abs().max(delta.y.abs()) >= SLOP {
                            if delta.y > 0.0 && delta.y >= delta.x.abs() {
                                pull.active = true;
                            } else {
                                pull.canceled = true;
                            }
                        }
                        if pull.active {
                            pull.pull = if delta.y > 0.0 {
                                (delta.y * PULL_DAMPING).min(PULL_MAX)
                            } else {
                                0.0
                            };
                        }
                    }
                }
                projected
            }
            TouchPhase::End | TouchPhase::Cancel => {
                if self.swipe.as_ref().is_some_and(|swipe| swipe.finger == finger) {
                    let swipe = self.swipe.take().expect("active finger owns swipe");
                    if phase == TouchPhase::End && !swipe.interrupted
                        && matches!(swipe.axis, Some(Axis::Horizontal))
                        && time - swipe.last_movement <= RELEASE_WINDOW
                        && swipe.velocity.abs() >= COAST_MIN_SPEED
                    {
                        self.coast = Some(Coast { shelf: swipe.shelf, velocity: swipe.velocity, time });
                    }
                }
                if self.pull.as_ref().is_some_and(|pull| pull.finger == finger) {
                    let pull = self.pull.take().expect("active finger owns pull");
                    if phase == TouchPhase::End && !pull.canceled && pull.active && pull.pull >= PULL_THRESHOLD {
                        self.pull_triggered = true;
                        self.pull_spin_until = time + PULL_SPIN_SECS;
                    }
                }
                self.fingers.retain(|active| *active != finger);
                None
            }
        }
    }

    fn tick(&mut self, time: f64) -> bool {
        let Some(coast) = &mut self.coast else { return false };
        let elapsed = (time - coast.time).max(0.0) as f32;
        let next_velocity = coast.velocity * (-elapsed / COAST_DECAY).exp();
        let distance = (coast.velocity - next_velocity) * COAST_DECAY;
        if distance != 0.0 {
            self.delta.get_or_insert((coast.shelf, 0.0)).1 += distance;
        }
        coast.velocity = next_velocity;
        coast.time = time;
        if next_velocity.abs() < COAST_MIN_SPEED {
            self.coast = None;
        }
        self.coast.is_some()
    }
}

fn state_id() -> Id {
    Id::unique("android-shelf-swipes")
}

/// Record clipped shelves from the latest painted pass.
pub(super) fn register(ui: &Ui, id: Id, rect: Rect) {
    let pass = ui.ctx().cumulative_pass_nr();
    let clipped = rect.intersect(ui.clip_rect());
    if !clipped.is_positive() {
        return;
    }
    ui.ctx().data_mut(|data| {
        let state = data.get_temp_mut_or_default::<Shelves>(state_id());
        if state.pass != pass {
            state.pass = pass;
            state.regions.clear();
        }
        state.regions.push(Shelf { id, bounds: clipped, layer: ui.layer_id() });
    });
}

/// Record the main page's pull-to-refresh region when scrolled to the top.
pub(super) fn register_pull(ui: &Ui, rect: Rect, at_top: bool) {
    let pass = ui.ctx().cumulative_pass_nr();
    let clipped = rect.intersect(ui.clip_rect());
    if !clipped.is_positive() {
        return;
    }
    ui.ctx().data_mut(|data| {
        let state = data.get_temp_mut_or_default::<Shelves>(state_id());
        state.pull_target = Some(PullTarget { pass, bounds: clipped, layer: ui.layer_id(), at_top });
    });
}

/// Current visual pull distance (in points) and whether a recent refresh spinner is running.
pub(super) fn pull_state(ctx: &Context, now: f64) -> (f32, bool) {
    ctx.data(|data| {
        let Some(state) = data.get_temp::<Shelves>(state_id()) else { return (0.0, false) };
        let pull = state.pull.filter(|p| p.active && !p.canceled).map_or(0.0, |p| p.pull);
        let spinning = now < state.pull_spin_until;
        (pull, spinning)
    })
}

/// Returns true once when a pull-to-refresh gesture crossed the threshold and was released.
pub(super) fn take_pull_triggered(ctx: &Context) -> bool {
    ctx.data_mut(|data| {
        let state = data.get_temp_mut_or_default::<Shelves>(state_id());
        std::mem::take(&mut state.pull_triggered)
    })
}

pub(super) fn input(ctx: &Context, events: &mut [Event], time: f64) {
    let pass = ctx.cumulative_pass_nr();
    ctx.data_mut(|data| data.get_temp_mut_or_default::<Shelves>(state_id()).delta = None);
    let mut projected = None;
    for event in events {
        // egui-winit pairs each primary Touch::Move with a PointerMoved event.
        // The latter drives the parent ScrollArea and must see the same axis.
        let pointer = projected.take();
        match event {
            Event::Touch { device_id, id, phase, pos, .. } => {
                let layer = (*phase == TouchPhase::Start).then(|| ctx.layer_id_at(*pos)).flatten();
                projected = ctx.data_mut(|data| {
                    let state = data.get_temp_mut_or_default::<Shelves>(state_id());
                    let shelf = if *phase == TouchPhase::Start && pass.saturating_sub(state.pass) <= 2 {
                        state.regions.iter().rev()
                            .find(|shelf| Some(shelf.layer) == layer && shelf.bounds.contains(*pos))
                            .map(|shelf| shelf.id)
                    } else {
                        None
                    };
                    let pull_allowed = *phase == TouchPhase::Start
                        && state.pull_target.is_some_and(|target| {
                            pass.saturating_sub(target.pass) <= 2
                                && target.at_top
                                && Some(target.layer) == layer
                                && target.bounds.contains(*pos)
                        });
                    state.touch_at((*device_id, *id), *phase, *pos, shelf, pull_allowed, time)
                });
            }
            Event::PointerMoved(pos) => {
                if let Some(pointer) = pointer {
                    *pos = pointer;
                }
            }
            _ => {}
        }
    }
    if ctx.data_mut(|data| data.get_temp_mut_or_default::<Shelves>(state_id()).tick(time)) {
        ctx.request_repaint();
    }
}

pub(super) fn take_delta(ctx: &Context, id: Id) -> Option<f32> {
    ctx.data_mut(|data| {
        let state = data.get_temp_mut_or_default::<Shelves>(state_id());
        if state.delta.is_some_and(|(owner, _)| owner == id) {
            state.delta.take().map(|(_, delta)| delta)
        } else {
            None
        }
    })
}

pub(super) fn stop_coast(ctx: &Context, id: Id) {
    ctx.data_mut(|data| {
        let state = data.get_temp_mut_or_default::<Shelves>(state_id());
        if state.coast.is_some_and(|coast| coast.shelf == id) {
            state.coast = None;
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use egui::pos2;

    const FINGER: Finger = (TouchDeviceId(1), TouchId(2));

    impl Shelves {
        fn touch(&mut self, finger: Finger, phase: TouchPhase, pos: Pos2, shelf: Option<Id>) -> Option<Pos2> {
            self.touch_at(finger, phase, pos, shelf, false, 0.0)
        }
    }

    #[test]
    fn horizontal_drag_stays_with_its_shelf_and_coasts_after_release() {
        let mut scroll = Shelves::default();
        let shelf = Id::new("original");
        scroll.touch(FINGER, TouchPhase::Start, pos2(110.0, 260.0), Some(shelf));
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(108.0, 258.0), None), Some(pos2(110.0, 260.0)));
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(80.0, 254.0), None), Some(pos2(80.0, 260.0)));
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(60.0, 96.0), Some(Id::new("other"))), Some(pos2(60.0, 260.0)));
        assert_eq!(scroll.delta.take(), Some((shelf, -50.0)));
        scroll.touch(FINGER, TouchPhase::End, pos2(60.0, 96.0), None);
        assert!(scroll.swipe.is_none() && scroll.delta.is_none());
        assert!(scroll.tick(0.03));
        let first = scroll.delta.take().unwrap();
        assert_eq!(first.0, shelf);
        assert!(first.1 < 0.0);
        assert!(scroll.tick(0.06));
        assert!(scroll.delta.take().unwrap().1.abs() < first.1.abs());
        // A fast fling keeps moving for a little longer, then settles.
        assert!(!scroll.tick(2.0));
    }

    #[test]
    fn held_or_cancelled_swipe_does_not_coast() {
        let shelf = Id::new("shelf");
        for (phase, time) in [(TouchPhase::End, 0.25), (TouchPhase::Cancel, 0.04)] {
            let mut scroll = Shelves::default();
            scroll.touch_at(FINGER, TouchPhase::Start, Pos2::ZERO, Some(shelf), false, 0.0);
            scroll.touch_at(FINGER, TouchPhase::Move, pos2(30.0, 0.0), None, false, 0.02);
            scroll.touch_at(FINGER, phase, pos2(30.0, 0.0), None, false, time);
            assert!(scroll.coast.is_none());
        }
    }

    #[test]
    fn vertical_drag_over_shelf_does_not_switch_axes() {
        let mut scroll = Shelves::default();
        let shelf = Id::new("original");
        scroll.touch(FINGER, TouchPhase::Start, Pos2::ZERO, Some(shelf));
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(8.0, 12.0), None), Some(pos2(0.0, 12.0)));
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(130.0, 24.0), None), Some(pos2(0.0, 24.0)));
        assert!(scroll.delta.is_none());
        scroll.touch(FINGER, TouchPhase::Cancel, pos2(130.0, 24.0), None);
        scroll.touch(FINGER, TouchPhase::Start, Pos2::ZERO, Some(shelf));
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(30.0, 4.0), None), Some(pos2(30.0, 0.0)));
        assert_eq!(scroll.delta, Some((shelf, 30.0)));
    }

    #[test]
    fn tapping_and_multitouch_do_not_scroll_a_shelf() {
        let mut scroll = Shelves::default();
        let other = (TouchDeviceId(1), TouchId(3));
        let shelf = Id::new("shelf");
        scroll.touch(FINGER, TouchPhase::Start, Pos2::ZERO, Some(shelf));
        scroll.touch(FINGER, TouchPhase::End, Pos2::ZERO, None);
        assert!(scroll.delta.is_none());
        scroll.touch(FINGER, TouchPhase::Start, Pos2::ZERO, Some(shelf));
        scroll.touch(other, TouchPhase::Start, pos2(30.0, 20.0), Some(shelf));
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(60.0, 80.0), None), Some(Pos2::ZERO));
        scroll.touch(other, TouchPhase::Cancel, pos2(30.0, 20.0), None);
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(80.0, 96.0), None), Some(Pos2::ZERO));
        assert!(scroll.delta.is_none());
    }

    #[test]
    fn dragging_outside_shelves_preserves_pointer_input() {
        let mut scroll = Shelves::default();
        scroll.touch(FINGER, TouchPhase::Start, Pos2::ZERO, None);
        assert_eq!(scroll.touch(FINGER, TouchPhase::Move, pos2(18.0, 30.0), None), None);
        assert!(scroll.delta.is_none());
    }

    #[test]
    fn pull_to_refresh_triggers_only_on_downward_drag_past_threshold() {
        let mut scroll = Shelves::default();
        // Dragging downward past threshold triggers on release.
        scroll.touch_at(FINGER, TouchPhase::Start, pos2(100.0, 120.0), None, true, 1.0);
        scroll.touch_at(FINGER, TouchPhase::Move, pos2(102.0, 260.0), None, false, 1.1);
        assert!(scroll.pull.unwrap().pull >= PULL_THRESHOLD);
        scroll.touch_at(FINGER, TouchPhase::End, pos2(102.0, 260.0), None, false, 1.15);
        assert!(scroll.pull_triggered);
        scroll.pull_triggered = false;

        // Horizontal swipe over a shelf cancels pull-to-refresh.
        let shelf = Id::new("shelf");
        scroll.touch_at(FINGER, TouchPhase::Start, pos2(200.0, 200.0), Some(shelf), true, 2.0);
        scroll.touch_at(FINGER, TouchPhase::Move, pos2(140.0, 205.0), None, false, 2.05);
        scroll.touch_at(FINGER, TouchPhase::Move, pos2(140.0, 380.0), None, false, 2.1);
        scroll.touch_at(FINGER, TouchPhase::End, pos2(140.0, 380.0), None, false, 2.15);
        assert!(!scroll.pull_triggered);

        // Scrolling upward first cancels pull-to-refresh even if dragged back down.
        scroll.touch_at(FINGER, TouchPhase::Start, pos2(100.0, 300.0), None, true, 3.0);
        scroll.touch_at(FINGER, TouchPhase::Move, pos2(100.0, 260.0), None, false, 3.05);
        scroll.touch_at(FINGER, TouchPhase::Move, pos2(100.0, 500.0), None, false, 3.1);
        scroll.touch_at(FINGER, TouchPhase::End, pos2(100.0, 500.0), None, false, 3.15);
        assert!(!scroll.pull_triggered);
    }
}
