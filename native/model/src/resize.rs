//! configure serialは不透明なu32。送信順のticketとroot contentでack/画像commitを区別する。
use crate::{
    ids::{CommandSeq, ContentSeq},
    limits,
    window::{BufferSizePx, LogicalSize},
};
use serde::{Deserialize, Serialize};
use std::{collections::VecDeque, time::Duration};

pub fn logical_size(width: u32, height: u32) -> Result<LogicalSize, &'static str> {
    if !(320..=crate::limits::WINDOW_DIMENSION).contains(&width)
        || !(200..=crate::limits::WINDOW_DIMENSION).contains(&height)
    {
        return Err("INVALID_ARGUMENT");
    }
    LogicalSize::new(width, height).map_err(|_| "INVALID_ARGUMENT")
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct PhysicalSize {
    pub width_m: f32,
    pub height_m: f32,
}
impl Default for PhysicalSize {
    fn default() -> Self {
        Self {
            width_m: 1.2,
            height_m: 0.9,
        }
    }
}
impl PhysicalSize {
    pub const MAX_METERS: f32 = 9.;

    pub fn valid(self) -> bool {
        [self.width_m, self.height_m]
            .into_iter()
            .all(|v| v.is_finite() && (0.25..=Self::MAX_METERS).contains(&v))
    }
}
/// 窓横の固定操作。軸ごとのclampをせず、範囲外なら比率ごと拒否する。
#[derive(Clone, Copy, Debug, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum PhysicalStep {
    Larger,
    Smaller,
}
impl PhysicalStep {
    pub fn apply(self, size: PhysicalSize) -> Result<PhysicalSize, &'static str> {
        if !size.valid() {
            return Err("INVALID_ARGUMENT");
        }
        let factor = match self {
            Self::Larger => 1.1,
            Self::Smaller => 1. / 1.1,
        };
        let next = PhysicalSize {
            width_m: size.width_m * factor,
            height_m: size.height_m * factor,
        };
        next.valid().then_some(next).ok_or("INVALID_ARGUMENT")
    }
}
#[derive(Clone, Debug, Default, Serialize)]
pub struct Sizing {
    pub physical_size_m: PhysicalSize,
    pub applied_physical_size_m: Option<PhysicalSize>,
    pub size_command: Option<CommandSeq>,
    pub producer_size_px: Option<BufferSizePx>,
}
impl Sizing {
    pub fn step(
        &mut self,
        request: CommandSeq,
        expected_command: Option<CommandSeq>,
        expected: PhysicalSize,
        step: PhysicalStep,
    ) -> Result<(), &'static str> {
        if self.size_command != expected_command || self.physical_size_m != expected {
            return Err("STALE");
        }
        self.request(request, step.apply(expected)?)
    }
    pub fn request(&mut self, request: CommandSeq, size: PhysicalSize) -> Result<(), &'static str> {
        if !size.valid() {
            return Err("INVALID_ARGUMENT");
        }
        self.physical_size_m = size;
        self.size_command = Some(request);
        self.applied_physical_size_m = None;
        Ok(())
    }
    pub fn applied(
        &mut self,
        command: Option<CommandSeq>,
        size: PhysicalSize,
    ) -> Result<(), &'static str> {
        if self.size_command != command || self.physical_size_m != size {
            return Err("STALE");
        }
        self.applied_physical_size_m = Some(size);
        Ok(())
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Phase {
    #[default]
    Idle,
    Queued,
    AwaitingAck,
    AwaitingCommit,
    Applied,
    Adjusted,
    TimedOut,
}
#[derive(Clone, Debug, Default, Serialize)]
pub struct Report {
    pub request: Option<ResizeRequest>,
    pub request_commit: Option<ResizeCommit>,
    pub requested_logical_size: Option<LogicalSize>,
    pub configured_serial: Option<u32>,
    pub configured_logical_size: Option<LogicalSize>,
    pub acknowledged_serial: Option<u32>,
    pub committed_serial: Option<u32>,
    pub committed_size: Option<LogicalSize>,
    pub phase: Phase,
    pub error: Option<&'static str>,
    #[serde(skip)]
    pub restore_on_timeout: bool,
}
/// 通常commandの受付と、その対象世代。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct ResizeRequest {
    pub request_id: CommandSeq,
    pub target: crate::surface::TargetKey,
}
/// 現在の所有付き要求を完了した ACK 済みの画像。通常の再描画では更新しない。
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct ResizeCommit {
    pub serial: u32,
    pub size: LogicalSize,
}
#[derive(Clone, Copy)]
struct Ticket {
    serial: u32,
    generation: u64,
    request: Option<ResizeRequest>,
    size: LogicalSize,
    baseline: Option<ContentSeq>,
    restore_on_timeout: bool,
    restoring: bool,
}
struct Flight {
    ticket: Ticket,
    since: Duration,
    acked: bool,
}
#[derive(Default)]
pub struct ResizeState {
    report: Report,
    generation: u64,
    applied: u64,
    timed_out: Option<u64>,
    flight: Option<Flight>,
    tickets: VecDeque<Ticket>,
    committed_content: Option<ContentSeq>,
    restore_size: Option<LogicalSize>,
}
impl ResizeState {
    pub const TIMEOUT: Duration = Duration::from_secs(5);
    const LARGE_FRAME_TIMEOUT: Duration = Duration::from_secs(20);
    const TICKETS: usize = 64;

    fn timeout(size: LogicalSize) -> Duration {
        if u64::from(size.width) * u64::from(size.height) > 2048 * 2048 {
            Self::LARGE_FRAME_TIMEOUT
        } else {
            Self::TIMEOUT
        }
    }

    pub fn report(&self) -> Report {
        self.report.clone()
    }
    pub fn request(&mut self, size: LogicalSize) -> Result<(), &'static str> {
        self.request_inner(size, false)?;
        self.report.request = None;
        self.report.request_commit = None;
        Ok(())
    }
    pub fn request_owned(
        &mut self,
        request_id: CommandSeq,
        target: crate::surface::TargetKey,
        size: LogicalSize,
        restore_on_timeout: bool,
    ) -> Result<(), &'static str> {
        self.request_inner(size, restore_on_timeout)?;
        self.report.request_commit = None;
        self.report.request = Some(ResizeRequest { request_id, target });
        Ok(())
    }
    fn request_inner(
        &mut self,
        size: LogicalSize,
        restore_on_timeout: bool,
    ) -> Result<(), &'static str> {
        logical_size(size.width, size.height)?;
        if self.tickets.len() >= Self::TICKETS {
            return Err("RESOURCE_LIMIT");
        }
        if self.report.requested_logical_size == Some(size)
            && !matches!(self.report.phase, Phase::TimedOut | Phase::Adjusted)
        {
            return Ok(());
        }
        self.generation = self.generation.checked_add(1).ok_or("ID_EXHAUSTED")?;
        self.restore_size = None;
        self.report.restore_on_timeout = restore_on_timeout;
        self.report.requested_logical_size = Some(size);
        self.report.error = None;
        if self.flight.is_none() && self.report.committed_size == Some(size) {
            self.applied = self.generation;
        }
        self.update_phase();
        Ok(())
    }
    pub fn next_size(&self) -> Option<LogicalSize> {
        if self.tickets.len() >= Self::TICKETS || self.flight.is_some() {
            return None;
        }
        self.restore_size.or_else(|| {
            if self.applied != self.generation && self.timed_out != Some(self.generation) {
                self.report.requested_logical_size
            } else {
                None
            }
        })
    }
    pub fn sent(
        &mut self,
        serial: u32,
        content: Option<ContentSeq>,
        now: Duration,
    ) -> Result<(), &'static str> {
        let size = self.next_size().ok_or("NOT_READY")?;
        let restoring = self.restore_size.is_some();
        let ticket = Ticket {
            serial,
            generation: self.generation,
            request: self.report.request,
            size,
            baseline: content,
            restore_on_timeout: self.report.restore_on_timeout && !restoring,
            restoring,
        };
        self.push(ticket)?;
        self.restore_size = None;
        self.flight = Some(Flight {
            ticket,
            since: now,
            acked: false,
        });
        if !restoring {
            self.report.configured_serial = Some(serial);
            self.report.configured_logical_size = Some(size);
            self.report.error = None;
        }
        self.report.acknowledged_serial = None;
        self.update_phase();
        Ok(())
    }
    /// Activated等のconfigureも同じsize要求を含む。clientがそのserialだけackしてもよい。
    pub fn alias(&mut self, serial: u32, size: LogicalSize) -> Result<(), &'static str> {
        let ticket = self
            .flight
            .as_ref()
            .map(|f| f.ticket)
            .or_else(|| self.tickets.back().copied());
        if let Some(ticket) = ticket
            && ticket.size == size
            && ticket.generation > self.applied
        {
            self.push(Ticket { serial, ..ticket })?;
        }
        Ok(())
    }
    fn push(&mut self, ticket: Ticket) -> Result<(), &'static str> {
        if self.tickets.len() >= Self::TICKETS
            || self.tickets.iter().any(|t| t.serial == ticket.serial)
        {
            return Err("RESOURCE_LIMIT");
        }
        self.tickets.push_back(ticket);
        Ok(())
    }
    pub fn acknowledge(&mut self, serial: u32) {
        if let Some(index) = self.tickets.iter().position(|t| t.serial == serial) {
            let ticket = self.tickets[index];
            self.report.acknowledged_serial = Some(serial);
            if let Some(flight) = &mut self.flight
                && flight.ticket.generation == ticket.generation
            {
                flight.acked = true;
            }
            self.tickets.drain(..index);
            self.update_phase();
        }
    }
    /// falseなら旧owned snapshotを維持する。ackだけ/空commit/別serialの画像では完了しない。
    pub fn commit(
        &mut self,
        serial: Option<u32>,
        content: Option<ContentSeq>,
        size: LogicalSize,
    ) -> bool {
        if content.is_none() {
            return false;
        }
        let ticket = self
            .tickets
            .iter()
            .position(|t| Some(t.serial) == serial)
            .map(|i| (i, self.tickets[i]));
        if let Some((index, ticket)) = ticket
            && self.report.acknowledged_serial == serial
            && content.is_some()
            && content > ticket.baseline
        {
            if ticket.restoring && ticket.size != size {
                return false;
            }
            self.report.committed_size = Some(size);
            self.report.committed_serial = serial;
            self.committed_content = content;
            self.applied = self.applied.max(ticket.generation);
            if self
                .flight
                .as_ref()
                .is_some_and(|f| f.ticket.generation == ticket.generation)
            {
                self.flight = None;
            }
            self.tickets.drain(..index);
            if self.applied == self.generation && !ticket.restoring {
                self.report.error = None;
                self.timed_out = None;
                if ticket.generation == self.generation
                    && ticket.request.is_some()
                    && ticket.request == self.report.request
                {
                    self.report.request_commit = Some(ResizeCommit {
                        serial: ticket.serial,
                        size,
                    });
                }
            }
            self.update_phase();
            return true;
        }
        let pending = self.flight.is_some() || self.applied != self.generation;
        if !pending || self.report.committed_size == Some(size) {
            self.report.committed_size = Some(size);
            if content != self.committed_content {
                self.report.committed_serial = serial;
                self.committed_content = content;
            }
            self.update_phase();
            return true;
        }
        false
    }
    pub fn tick(&mut self, now: Duration) {
        if let Some(flight) = &self.flight
            && now.saturating_sub(flight.since) >= Self::timeout(flight.ticket.size)
        {
            let expired = flight.ticket;
            self.timed_out = Some(expired.generation);
            if expired.restore_on_timeout {
                // A delayed image must not complete a gesture whose physical preview was cancelled.
                self.tickets
                    .retain(|ticket| ticket.generation > expired.generation);
                if expired.generation == self.generation {
                    self.restore_size = self.report.committed_size;
                }
            }
            self.flight = None;
            self.report.error = Some("RESIZE_TIMEOUT");
            self.update_phase();
        }
    }
    pub fn unmap(&mut self) {
        *self = Self::default();
    }
    fn update_phase(&mut self) {
        self.report.phase = if self.timed_out == Some(self.generation) {
            Phase::TimedOut
        } else if let Some(flight) = &self.flight {
            if flight.ticket.generation != self.generation {
                Phase::Queued
            } else if flight.acked {
                Phase::AwaitingCommit
            } else {
                Phase::AwaitingAck
            }
        } else if self.applied != self.generation {
            Phase::Queued
        } else if self.report.requested_logical_size.is_some() {
            if self.report.requested_logical_size == self.report.committed_size {
                Phase::Applied
            } else {
                Phase::Adjusted
            }
        } else {
            Phase::Idle
        };
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn physical_step_preserves_ratio_and_rejects_bounds_without_clamping() {
        let size = super::PhysicalSize::default();
        let larger = super::PhysicalStep::Larger.apply(size).unwrap();
        assert!((size.width_m / size.height_m - larger.width_m / larger.height_m).abs() < 0.00001);
        let original = super::PhysicalStep::Smaller.apply(larger).unwrap();
        assert!((original.width_m - size.width_m).abs() < 0.00001);
        assert!(
            super::PhysicalStep::Larger
                .apply(super::PhysicalSize {
                    width_m: super::PhysicalSize::MAX_METERS,
                    height_m: 1.
                })
                .is_err()
        );
        assert!(
            super::PhysicalStep::Smaller
                .apply(super::PhysicalSize {
                    width_m: 1.,
                    height_m: 0.25
                })
                .is_err()
        );
        assert!(
            super::PhysicalStep::Larger
                .apply(super::PhysicalSize {
                    width_m: f32::NAN,
                    height_m: 1.
                })
                .is_err()
        );
    }
    #[test]
    fn physical_step_requires_exact_size_stamp_and_does_not_touch_producer_pixels() {
        let producer = Some(crate::window::BufferSizePx::new(1024, 768).unwrap());
        let mut sizing = super::Sizing {
            producer_size_px: producer,
            applied_physical_size_m: Some(super::PhysicalSize::default()),
            ..Default::default()
        };
        let initial = sizing.physical_size_m;
        let request = crate::ids::CommandSeq::new(20).unwrap();
        let other = crate::ids::CommandSeq::new(19).unwrap();
        assert_eq!(
            sizing.step(request, Some(other), initial, super::PhysicalStep::Larger),
            Err("STALE")
        );
        assert_eq!(sizing.size_command, None);
        sizing
            .step(request, None, initial, super::PhysicalStep::Larger)
            .unwrap();
        let applied = sizing.physical_size_m;
        assert_eq!(
            sizing.step(other, None, initial, super::PhysicalStep::Smaller),
            Err("STALE")
        );
        assert_eq!(sizing.physical_size_m, applied);
        assert!(sizing.applied_physical_size_m.is_none());
        assert_eq!(sizing.producer_size_px, producer);
        assert_eq!(sizing.applied(Some(other), applied), Err("STALE"));
        sizing.applied(Some(request), applied).unwrap();
    }
    use super::*;
    fn owned_target(generation: i64) -> crate::surface::TargetKey {
        crate::surface::TargetKey {
            session: crate::ids::SessionId::new(1).unwrap(),
            window: crate::ids::WindowId::new(2).unwrap(),
            scene: crate::ids::SceneEpoch::new(3).unwrap(),
            generation: crate::ids::SurfaceGeneration::new(generation).unwrap(),
        }
    }
    #[test]
    fn owned_resize_receipt_keeps_request_and_old_target_through_alias_serial_commit() {
        let mut state = ResizeState::default();
        let request = crate::ids::CommandSeq::new(7).unwrap();
        let target = owned_target(4);
        state
            .request_owned(request, target, size(800, 500), false)
            .unwrap();
        state.sent(11, content(1), Duration::ZERO).unwrap();
        state.alias(12, size(800, 500)).unwrap();
        state.acknowledge(12);
        assert!(state.commit(Some(12), content(2), size(800, 500)));
        let report = state.report();
        assert_eq!(
            report.request,
            Some(ResizeRequest {
                request_id: request,
                target
            })
        );
        assert_eq!(report.phase, Phase::Applied);
        assert_eq!(report.configured_serial, Some(11));
        assert_eq!(report.acknowledged_serial, Some(12));
        assert_eq!(report.committed_serial, Some(12));
        assert_eq!(report.requested_logical_size, Some(size(800, 500)));
        assert_eq!(report.committed_size, Some(size(800, 500)));
        assert_eq!(
            report.request_commit,
            Some(ResizeCommit {
                serial: 12,
                size: size(800, 500)
            })
        );
        // A subsequent non-resize configure can repaint before Android reads the report.
        state.acknowledge(13);
        assert!(state.commit(Some(13), content(3), size(800, 500)));
        assert_eq!(state.report().committed_serial, Some(13));
        assert_eq!(state.report().request_commit, report.request_commit);
    }
    #[test]
    fn replacement_request_and_unowned_restore_cannot_keep_old_resize_receipt() {
        let mut state = ResizeState::default();
        let first = crate::ids::CommandSeq::new(7).unwrap();
        let second = crate::ids::CommandSeq::new(8).unwrap();
        let target = owned_target(4);
        state
            .request_owned(first, target, size(800, 500), false)
            .unwrap();
        state.sent(11, content(1), Duration::ZERO).unwrap();
        state
            .request_owned(second, target, size(640, 360), false)
            .unwrap();
        state.acknowledge(11);
        assert!(state.commit(Some(11), content(2), size(800, 500)));
        assert_ne!(state.report().phase, Phase::Applied);
        assert_eq!(state.report().request_commit, None);
        assert_eq!(state.report().request.unwrap().request_id, second);
        state.sent(12, content(2), Duration::ZERO).unwrap();
        state.acknowledge(12);
        assert!(state.commit(Some(12), content(3), size(640, 360)));
        assert_eq!(state.report().phase, Phase::Applied);
        assert_eq!(state.report().request.unwrap().request_id, second);
        state.request(size(640, 360)).unwrap();
        assert!(state.report().request.is_none());
        assert_eq!(state.report().request_commit, None);
        // The existing repaint policy may display later content once no configure is pending.
        // It must not revive either owned request or claim the requested 640x360 was applied.
        assert!(state.commit(Some(11), content(4), size(800, 500)));
        assert!(state.report().request.is_none());
        assert_eq!(state.report().phase, Phase::Adjusted);
    }
    #[test]
    fn invalid_owned_resize_does_not_replace_receipt() {
        let mut state = ResizeState::default();
        let request = crate::ids::CommandSeq::new(7).unwrap();
        let target = owned_target(4);
        state
            .request_owned(request, target, size(800, 500), false)
            .unwrap();
        let before = state.report().request;
        assert!(
            state
                .request_owned(
                    crate::ids::CommandSeq::new(8).unwrap(),
                    owned_target(5),
                    size(100, 100),
                    false,
                )
                .is_err()
        );
        assert_eq!(state.report().request, before);
    }
    fn size(w: u32, h: u32) -> LogicalSize {
        LogicalSize::new(w, h).unwrap()
    }
    fn content(n: i64) -> Option<ContentSeq> {
        Some(ContentSeq::new(n).unwrap())
    }
    #[test]
    fn ack_empty_commit_and_wrong_image_keep_previous_size() {
        let mut state = ResizeState::default();
        assert!(state.commit(Some(10), content(1), size(640, 480)));
        state.request(size(800, 600)).unwrap();
        state.sent(11, content(1), Duration::ZERO).unwrap();
        assert!(!state.commit(Some(10), content(2), size(800, 600)));
        state.acknowledge(11);
        assert_eq!(state.report().phase, Phase::AwaitingCommit);
        assert!(state.commit(Some(11), content(1), size(640, 480)));
        assert_eq!(state.report().committed_serial, Some(10));
        assert_eq!(state.report().phase, Phase::AwaitingCommit);
        assert!(!state.commit(Some(11), content(1), size(800, 600)));
        assert!(state.commit(Some(11), content(2), size(799, 600)));
        assert_eq!(state.report().phase, Phase::Adjusted);
        assert_eq!(state.report().requested_logical_size, Some(size(800, 600)));
        assert_eq!(state.report().committed_size, Some(size(799, 600)));
        assert!(state.commit(Some(11), content(3), size(800, 600)));
        assert_eq!(state.report().phase, Phase::Applied);
    }
    #[test]
    fn coalescing_wrap_focus_alias_and_late_old_ack_never_complete_new_request() {
        let mut state = ResizeState::default();
        state.commit(None, content(1), size(640, 480));
        state.request(size(800, 600)).unwrap();
        state.sent(u32::MAX, content(1), Duration::ZERO).unwrap();
        state.request(size(900, 700)).unwrap();
        state.request(size(1000, 800)).unwrap();
        assert_eq!(state.next_size(), None);
        state.acknowledge(u32::MAX);
        assert!(state.commit(Some(u32::MAX), content(2), size(800, 600)));
        assert_eq!(state.next_size(), Some(size(1000, 800)));
        state.sent(0, content(2), Duration::from_secs(1)).unwrap();
        state.acknowledge(u32::MAX);
        assert!(state.commit(Some(u32::MAX), content(3), size(1000, 800)));
        assert_eq!(state.report().phase, Phase::AwaitingAck);
        state.alias(1, size(1000, 800)).unwrap();
        state.acknowledge(1);
        assert!(state.commit(Some(1), content(3), size(1000, 800)));
        assert_eq!(state.report().committed_serial, Some(1));
        assert_eq!(state.report().phase, Phase::Applied);
    }
    #[test]
    fn timeout_retains_image_and_accepts_late_matching_commit_or_new_request() {
        let mut state = ResizeState::default();
        state.commit(None, content(1), size(640, 480));
        state.request(size(800, 600)).unwrap();
        state.sent(9, content(1), Duration::ZERO).unwrap();
        state.tick(Duration::from_secs(5));
        assert_eq!(state.report().phase, Phase::TimedOut);
        assert_eq!(state.report().committed_size, Some(size(640, 480)));
        assert_eq!(state.next_size(), None);
        state.request(size(900, 700)).unwrap();
        state.sent(10, content(1), Duration::from_secs(6)).unwrap();
        state.acknowledge(9);
        assert!(state.commit(Some(9), content(2), size(800, 600)));
        assert_eq!(state.report().phase, Phase::AwaitingAck);
        state.acknowledge(10);
        assert!(state.commit(Some(10), content(3), size(900, 700)));
        assert_eq!(state.report().phase, Phase::Applied);
        assert_eq!(state.report().error, None);
        state.unmap();
        assert_eq!(state.report().committed_size, None);
        assert_eq!(state.next_size(), None);
        assert!(!state.tickets.iter().any(|t| t.serial == 9));
    }
    #[test]
    fn gesture_timeout_restores_previous_dimensions_once_and_rejects_the_late_resize() {
        let mut state = ResizeState::default();
        let old = size(640, 480);
        let enlarged = size(800, 600);
        let target = crate::surface::TargetKey::from_raw(1, 2, 3, 4).unwrap();
        let request = crate::ids::CommandSeq::new(7).unwrap();
        assert!(state.commit(None, content(1), old));
        state
            .request_owned(request, target, enlarged, true)
            .unwrap();
        state.sent(21, content(1), Duration::ZERO).unwrap();
        state.alias(22, enlarged).unwrap();
        state.tick(Duration::from_secs(5));
        assert_eq!(state.report().phase, Phase::TimedOut);
        assert_eq!(state.next_size(), Some(old));
        state.sent(23, content(1), Duration::from_secs(5)).unwrap();
        state.acknowledge(22);
        assert!(!state.commit(Some(22), content(2), enlarged));
        assert_eq!(state.report().committed_size, Some(old));
        state.alias(24, old).unwrap();
        state.tick(Duration::from_secs(10));
        assert_eq!(state.next_size(), None);
        state.acknowledge(24);
        assert!(!state.commit(Some(24), content(3), enlarged));
        assert!(state.commit(Some(24), content(4), old));
        let failed = state.report();
        assert_eq!(failed.request.unwrap().request_id, request);
        assert_eq!(failed.configured_serial, Some(21));
        assert_eq!(failed.committed_size, Some(old));
        assert_eq!(failed.phase, Phase::TimedOut);
        assert_eq!(failed.error, Some("RESIZE_TIMEOUT"));

        state.request(enlarged).unwrap();
        state.sent(25, content(4), Duration::from_secs(11)).unwrap();
        state.acknowledge(25);
        assert!(state.commit(Some(25), content(5), enlarged));
        assert_eq!(state.report().phase, Phase::Applied);
    }

    #[test]
    fn queued_resize_supersedes_timed_out_gesture_without_sending_restoration() {
        let mut state = ResizeState::default();
        let old = size(640, 480);
        let first = size(800, 600);
        let latest = size(840, 640);
        let target = crate::surface::TargetKey::from_raw(1, 2, 3, 4).unwrap();
        assert!(state.commit(None, content(1), old));
        state
            .request_owned(crate::ids::CommandSeq::new(7).unwrap(), target, first, true)
            .unwrap();
        state.sent(21, content(1), Duration::ZERO).unwrap();
        state.request(latest).unwrap();
        state.tick(Duration::from_secs(5));
        assert_eq!(state.next_size(), Some(latest));
        state.acknowledge(21);
        assert!(!state.commit(Some(21), content(2), first));
        state.sent(22, content(2), Duration::from_secs(5)).unwrap();
        state.acknowledge(22);
        assert!(state.commit(Some(22), content(3), latest));
        assert_eq!(state.report().phase, Phase::Applied);
    }
    #[test]
    fn bounds_and_unresponsive_client_history_are_bounded() {
        for (w, h) in [(319, 200), (320, 199), (6145, 200), (320, 6145)] {
            assert!(logical_size(w, h).is_err());
        }
        assert!(logical_size(320, 200).is_ok());
        assert!(logical_size(6144, 6144).is_ok());
        let mut state = ResizeState::default();
        state.request(size(800, 600)).unwrap();
        state.sent(1, None, Duration::ZERO).unwrap();
        for n in 2..=64 {
            state.alias(n, size(800, 600)).unwrap();
        }
        assert_eq!(state.alias(65, size(800, 600)), Err("RESOURCE_LIMIT"));
        assert_eq!(state.request(size(900, 700)), Err("RESOURCE_LIMIT"));
    }

    #[test]
    fn large_frames_have_time_to_arrive_but_still_expire() {
        let mut state = ResizeState::default();
        let large = size(6144, 6144);
        state.request(large).unwrap();
        state.sent(31, content(1), Duration::ZERO).unwrap();
        state.acknowledge(31);
        state.tick(Duration::from_secs(8));
        assert_eq!(state.report().phase, Phase::AwaitingCommit);
        assert!(state.commit(Some(31), content(2), large));
        assert_eq!(state.report().phase, Phase::Applied);

        state.request(size(6000, 6000)).unwrap();
        state.sent(32, content(2), Duration::ZERO).unwrap();
        state.tick(Duration::from_secs(20));
        assert_eq!(state.report().phase, Phase::TimedOut);
    }
    #[test]
    fn physical_meters_and_observed_producer_pixels_are_independent_and_ack_is_fenced() {
        let mut sizing = Sizing {
            producer_size_px: Some(BufferSizePx::new(1024, 768).unwrap()),
            ..Default::default()
        };
        let size = PhysicalSize {
            width_m: 1.6,
            height_m: 1.0,
        };
        let id = CommandSeq::new(1).unwrap();
        sizing.request(id, size).unwrap();
        assert_eq!(
            sizing.producer_size_px,
            Some(BufferSizePx::new(1024, 768).unwrap())
        );
        assert_eq!(sizing.applied(None, size), Err("STALE"));
        assert_eq!(
            sizing.applied(Some(id), PhysicalSize::default()),
            Err("STALE")
        );
        sizing.applied(Some(id), size).unwrap();
        for v in [0., 0.249, 9.001, f32::NAN, f32::INFINITY] {
            assert_eq!(
                sizing.request(
                    id,
                    PhysicalSize {
                        width_m: v,
                        height_m: 1.
                    }
                ),
                Err("INVALID_ARGUMENT")
            );
        }
    }
}
