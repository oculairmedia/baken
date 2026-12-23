use std::{cell::Cell, rc::Rc};

use event_listener::Event;

pub(crate) const MIB: usize = 1024 * 1024;
const CONTROL_POOL: usize = 3 * MIB;
const BULK_POOL: usize = 5 * MIB;

// One accounting record per WASM instance, shared by all links and side streams.
#[derive(Default)]
pub(crate) struct Process {
    control: Cell<usize>,
    bulk: Cell<usize>,
    // Queued payload ceiling: 8 MiB ordinary + two 32 MiB slots = 75,497,472 bytes.
    // Allowing for Vec growth up to 64 MiB per oversized frame, the queued string
    // capacity bound is 142,606,336 bytes; this excludes metadata and in-flight decoding.
    oversized_control: Cell<bool>,
    oversized_bulk: Cell<bool>,
    changed: Event,
}

pub(crate) struct Lane {
    process: Rc<Process>,
    bytes: Cell<usize>,
    count: Cell<usize>,
    closed: Cell<bool>,
    alone: Cell<bool>,
    control: bool,
    limit: usize,
}

impl Lane {
    pub(crate) fn new(process: Rc<Process>, control: bool, limit: usize) -> Rc<Self> {
        Rc::new(Self {
            process,
            bytes: Cell::new(0),
            count: Cell::new(0),
            closed: Cell::new(false),
            alone: Cell::new(false),
            control,
            limit,
        })
    }

    fn pool(&self) -> (&Cell<usize>, usize) {
        if self.control {
            (&self.process.control, CONTROL_POOL)
        } else {
            (&self.process.bulk, BULK_POOL)
        }
    }

    pub(crate) fn bytes(&self) -> usize {
        self.bytes.get()
    }

    pub(crate) fn close(&self) {
        self.closed.set(true);
        self.process.changed.notify(usize::MAX);
    }

    /// Waits until `attempt` succeeds, or returns `None` once the lane is closed.
    async fn wait_for<T>(&self, attempt: impl Fn() -> Option<T>) -> Option<T> {
        loop {
            // Listen before checking, so a change in between is not missed.
            let changed = self.process.changed.listen();
            if self.closed.get() {
                return None;
            }
            if let Some(value) = attempt() {
                return Some(value);
            }
            changed.await;
        }
    }

    pub(crate) async fn ready(&self) -> bool {
        self.wait_for(|| self.can_read().then_some(()))
            .await
            .is_some()
    }

    pub(crate) async fn reserve(self: &Rc<Self>, bytes: usize) -> Option<Credit> {
        self.wait_for(|| self.try_reserve(bytes)).await
    }

    fn oversized_slot(&self) -> &Cell<bool> {
        if self.control {
            &self.process.oversized_control
        } else {
            &self.process.oversized_bulk
        }
    }

    fn has_queue_room(&self) -> bool {
        !self.alone.get() && self.count.get() < 128
    }

    fn can_take_oversized(&self) -> bool {
        self.count.get() == 0 && !self.oversized_slot().get()
    }

    fn can_read(&self) -> bool {
        let (used, max) = self.pool();
        let has_credit = used.get() < max || self.can_take_oversized();
        let has_lane_room = self.has_queue_room() && self.bytes() < self.limit;
        has_lane_room && has_credit
    }

    fn try_reserve(self: &Rc<Self>, bytes: usize) -> Option<Credit> {
        let (used, max) = self.pool();
        let ordinary = self.bytes() + bytes <= self.limit && used.get() + bytes <= max;
        if !self.has_queue_room() {
            return None;
        }
        if ordinary {
            used.set(used.get() + bytes);
        } else if self.can_take_oversized() {
            self.oversized_slot().set(true);
            self.alone.set(true);
        } else {
            return None;
        }
        self.bytes.set(self.bytes() + bytes);
        self.count.set(self.count.get() + 1);
        Some(Credit {
            lane: Rc::clone(self),
            bytes,
            ordinary,
        })
    }
}

pub(crate) struct Credit {
    lane: Rc<Lane>,
    bytes: usize,
    ordinary: bool,
}

impl Drop for Credit {
    fn drop(&mut self) {
        let lane = &self.lane;
        lane.bytes.set(lane.bytes() - self.bytes);
        lane.count.set(lane.count.get() - 1);
        if self.ordinary {
            let (used, _) = lane.pool();
            used.set(used.get() - self.bytes);
        } else {
            lane.oversized_slot().set(false);
            lane.alone.set(false);
        }
        lane.process.changed.notify(usize::MAX);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        future::Future,
        task::{Context, Poll, Waker},
    };

    #[test]
    fn oversized_control_can_pass_while_push_holds_its_slot() {
        let process = Rc::new(Process::default());
        let push = Lane::new(Rc::clone(&process), false, 2 * MIB);
        let control = Lane::new(Rc::clone(&process), true, MIB);
        let bulk = push.try_reserve(3 * MIB).unwrap();
        let mut reserve = std::pin::pin!(control.reserve(MIB + 1));
        let mut cx = Context::from_waker(Waker::noop());
        let Poll::Ready(Some(reply)) = reserve.as_mut().poll(&mut cx) else {
            panic!("bulk must not block oversized control");
        };
        assert_eq!(push.bytes(), 3_145_728);
        assert_eq!(control.bytes(), 1_048_577);
        drop(bulk);
        assert!(process.oversized_control.get());
        drop(reply);
        assert!(!process.oversized_control.get());
    }

    #[test]
    fn stalled_lane_releases_exact_credit_and_oversized_is_alone() {
        let process = Rc::new(Process::default());
        let push = Lane::new(Rc::clone(&process), false, 2 * MIB);
        let control = Lane::new(Rc::clone(&process), true, MIB);
        let mut queued: Vec<_> = (0..32).map(|_| push.try_reserve(65536).unwrap()).collect();
        assert_eq!(push.bytes(), 2_097_152);
        let mut ready = std::pin::pin!(push.ready());
        let mut cx = Context::from_waker(Waker::noop());
        assert_eq!(ready.as_mut().poll(&mut cx), Poll::Pending);
        assert!(control.try_reserve(MIB).is_some());
        queued.pop();
        assert_eq!(push.bytes(), 2_031_616);
        assert_eq!(ready.as_mut().poll(&mut cx), Poll::Ready(true));
        assert!(push.try_reserve(3 * MIB).is_none());
        queued.clear();
        let oversized = push.try_reserve(3 * MIB).unwrap();
        assert_eq!(push.bytes(), 3_145_728);
        assert!(push.try_reserve(1).is_none());
        assert!(control.try_reserve(MIB).is_some());
        push.close();
        drop(oversized);
        assert_eq!(push.bytes(), 0);
        assert_eq!(process.bulk.get(), 0);
        assert!(!process.oversized_bulk.get());
        let mut closed = std::pin::pin!(push.reserve(1));
        assert!(matches!(closed.as_mut().poll(&mut cx), Poll::Ready(None)));
    }
}
