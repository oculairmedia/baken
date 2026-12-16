//! Startup readiness is independent of ordinary traffic and heartbeat timestamps.
//! An authenticated session may already be carrying the epoch that fences this writer.

use std::collections::BTreeMap;
use std::sync::Mutex;

use core_log::Pos;
use core_log::wire::AgentHave;
use core_membership::MembershipView;
use core_placement::PlacementRecord;
use core_proto::{Epoch, NodeId};
use core_store::LogId;

use super::lock;

/// Only retain summaries for logs that are still deciding whether to resume.
#[derive(Default)]
pub(crate) struct Startup(Mutex<Book>);

#[derive(Default)]
struct Book {
    opening: BTreeMap<NodeId, usize>,
    answers: BTreeMap<NodeId, u64>,
    logs: BTreeMap<LogId, Watch>,
    revision: u64,
}

struct Watch {
    since: u64,
    targets: BTreeMap<NodeId, Target>,
}

#[derive(Clone, Copy)]
pub(crate) struct Target {
    max_n: u64,
    epoch: Option<Epoch>,
    tip: Option<Pos>,
}

impl Target {
    fn observe(&mut self, next: Self) {
        // A concurrent exchange with an older snapshot must not erase an outstanding fence.
        self.max_n = self.max_n.max(next.max_n);
        if (next.epoch, next.tip) > (self.epoch, self.tip) {
            self.epoch = next.epoch;
            self.tip = next.tip;
        }
    }

    /// The peer only supplies a bound. Only the local verified log can establish placement.
    pub(crate) fn covered(
        self,
        local: &PlacementRecord,
        contains: impl FnOnce(Pos) -> bool,
    ) -> bool {
        if local.max_n_seen < self.max_n {
            return false;
        }
        let Some(epoch) = self.epoch else {
            return true;
        };
        if local.epoch != epoch {
            return local.epoch > epoch;
        }
        self.tip
            .is_none_or(|tip| local.tip == tip || (local.tip.seq >= tip.seq && contains(tip)))
    }
}

pub(crate) struct Evidence {
    pub(crate) revision: u64,
    pub(crate) answers: BTreeMap<NodeId, u64>,
    pub(crate) targets: Vec<Target>,
}

impl Startup {
    /// Register before posting Resume. The actor can be dequeued after a fast inventory.
    pub(crate) fn watch(&self, log: LogId, now_ms: u64) -> u64 {
        lock(&self.0)
            .logs
            .entry(log)
            .or_insert_with(|| Watch {
                since: now_ms,
                targets: BTreeMap::new(),
            })
            .since
    }

    /// A new exchange may have overtaken the store reads. Re-evaluate on the next tick.
    pub(crate) fn finish(&self, log: LogId, revision: u64) -> bool {
        let mut book = lock(&self.0);
        book.revision == revision && book.logs.remove(&log).is_some()
    }

    pub(crate) fn done(&self, log: LogId) {
        lock(&self.0).logs.remove(&log);
    }

    pub(super) fn open(&self, peer: NodeId) -> Opening<'_> {
        let mut book = lock(&self.0);
        book.revision = book.revision.wrapping_add(1);
        *book.opening.entry(peer).or_default() += 1;
        Opening {
            startup: self,
            peer,
            pending: true,
        }
    }

    /// Do not convert a slow inventory into a negative answer when the clock expires.
    pub(crate) fn evidence(
        &self,
        log: LogId,
        view: &MembershipView,
        started_ms: u64,
    ) -> Option<Evidence> {
        let book = lock(&self.0);
        let targets = &book.logs.get(&log)?.targets;
        let eligible = |peer: &NodeId| {
            view.has_capability(peer, core_membership::Capability::NODE_REPLICATE)
                && (view.has_capability(peer, core_membership::Capability::STORE)
                    || view
                        .policy()
                        .quorum
                        .as_ref()
                        .is_some_and(|q| q.voters.contains(peer)))
        };
        if book.opening.keys().any(eligible) {
            return None;
        }
        Some(Evidence {
            revision: book.revision,
            answers: book
                .answers
                .iter()
                .filter(|(peer, time)| **time >= started_ms && eligible(peer))
                .map(|(&peer, &time)| (peer, time))
                .collect(),
            targets: targets
                .iter()
                .filter(|(peer, _)| eligible(peer))
                .map(|(_, &target)| target)
                .collect(),
        })
    }
}

/// Dropping a cancelled stream removes only its own in-flight count. A completed inventory
/// remains relevant after disconnect until the probe sees its signed entries or a later epoch.
pub(super) struct Opening<'a> {
    startup: &'a Startup,
    peer: NodeId,
    pending: bool,
}

impl Opening<'_> {
    pub(super) fn answer(&mut self, peer: NodeId, inventory: &[AgentHave], now_ms: u64) {
        if peer != self.peer || !self.pending {
            return;
        }
        let mut book = lock(&self.startup.0);
        book.revision = book.revision.wrapping_add(1);
        book.answers.insert(peer, now_ms);
        for have in inventory {
            if let Some(watch) = book.logs.get_mut(&have.log_id) {
                let next = Target {
                    max_n: have.max_n_seen,
                    epoch: have.hwm,
                    tip: have.tip,
                };
                watch
                    .targets
                    .entry(peer)
                    .and_modify(|t| t.observe(next))
                    .or_insert(next);
            }
        }
        book.release(peer);
        self.pending = false;
    }
}

impl Book {
    fn release(&mut self, peer: NodeId) {
        if let Some(count) = self.opening.get_mut(&peer) {
            *count -= 1;
            if *count == 0 {
                self.opening.remove(&peer);
            }
        }
    }
}

impl Drop for Opening<'_> {
    fn drop(&mut self) {
        if self.pending {
            lock(&self.startup.0).release(self.peer);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{LogId, NodeId, Startup, lock};

    #[test]
    fn queued_resume_keeps_early_answers_and_rechecks_concurrent_inventory() {
        let peers = Startup::default();
        let log = LogId::from_bytes([3; 32]);
        let b = NodeId::from_bytes([2; 32]);
        assert_eq!(peers.watch(log, 1), 1);
        peers.open(b).answer(b, &[], 2);
        assert_eq!(peers.watch(log, 3), 1);
        let observed = lock(&peers.0).revision;
        let mut other = peers.open(b);
        assert!(!peers.finish(log, observed));
        let opening = lock(&peers.0).revision;
        other.answer(b, &[], 4);
        assert!(!peers.finish(log, opening));
        let latest = lock(&peers.0).revision;
        assert!(peers.finish(log, latest));
    }
}
