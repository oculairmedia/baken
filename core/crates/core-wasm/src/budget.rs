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
    oversized: Cell<bool>,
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

    pub(crate) async fn ready(&self) -> bool {
        loop {
            let changed = self.process.changed.listen();
            if self.closed.get() {
                return false;
            }
            let (used, max) = self.pool();
            if !self.alone.get()
                && self.count.get() < 128
                && self.bytes() < self.limit
                && (used.get() < max || self.count.get() == 0 && !self.process.oversized.get())
            {
                return true;
            }
            changed.await;
        }
    }

    pub(crate) async fn reserve(self: &Rc<Self>, bytes: usize) -> Option<Credit> {
        loop {
            let changed = self.process.changed.listen();
            if self.closed.get() {
                return None;
            }
            if let Some(credit) = self.try_reserve(bytes) {
                return Some(credit);
            }
            changed.await;
        }
    }

    fn try_reserve(self: &Rc<Self>, bytes: usize) -> Option<Credit> {
        let (used, max) = self.pool();
        let ordinary = self.bytes() + bytes <= self.limit && used.get() + bytes <= max;
        if self.alone.get() || self.count.get() == 128 {
            return None;
        }
        if ordinary {
            used.set(used.get() + bytes);
        } else if self.count.get() == 0 && !self.process.oversized.get() {
            self.process.oversized.set(true);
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
            lane.process.oversized.set(false);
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
        assert!(!process.oversized.get());
        let mut closed = std::pin::pin!(push.reserve(1));
        assert!(matches!(closed.as_mut().poll(&mut cx), Poll::Ready(None)));
    }
}
