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
    live: BTreeMap<NodeId, usize>,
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

fn eligible_peer(view: &MembershipView, peer: &NodeId) -> bool {
    view.has_capability(peer, core_membership::Capability::NODE_REPLICATE)
        && (view.has_capability(peer, core_membership::Capability::STORE)
            || view
                .policy()
                .quorum
                .as_ref()
                .is_some_and(|q| q.voters.contains(peer)))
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

    /// Validate a snapshot without removing its watch. A peer can still announce a
    /// successor while the runtime is starting or detaching after a failure.
    pub(crate) fn current(&self, log: LogId, revision: u64) -> bool {
        let book = lock(&self.0);
        book.revision == revision && book.logs.contains_key(&log)
    }

    pub(super) fn with_pending<T>(&self, read: impl FnOnce(&dyn Fn(&LogId) -> bool) -> T) -> T {
        let book = lock(&self.0);
        read(&|log| book.logs.contains_key(log))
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
        retry: bool,
    ) -> Option<Evidence> {
        let book = lock(&self.0);
        let targets = &book.logs.get(&log)?.targets;
        let eligible = |peer: &NodeId| eligible_peer(view, peer);
        if book.opening.keys().any(eligible) {
            return None;
        }
        Some(Evidence {
            revision: book.revision,
            answers: book
                .answers
                .iter()
                .filter(|&(peer, &time)| {
                    // A live move can already have its answering session before the
                    // install starts. The same session does not repeat its inventory.
                    let live = book.live.contains_key(peer);
                    (time >= started_ms || (retry && live))
                        && (view.policy().quorum.is_none() || live)
                        && eligible(peer)
                })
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
        if peer != self.peer {
            return;
        }
        if !self.pending && inventory.is_empty() {
            return;
        }
        let mut book = lock(&self.startup.0);
        // A matching Hello may be followed by Have if the other side learned a
        // successor during the handshake. Record both bounds but only one live stream.
        if self.pending {
            *book.live.entry(peer).or_default() += 1;
            release(&mut book.opening, peer);
            self.pending = false;
        }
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
    }
}

fn release(streams: &mut BTreeMap<NodeId, usize>, peer: NodeId) {
    if let Some(count) = streams.get_mut(&peer) {
        *count -= 1;
        if *count == 0 {
            streams.remove(&peer);
        }
    }
}

impl Drop for Opening<'_> {
    fn drop(&mut self) {
        let mut book = lock(&self.startup.0);
        if self.pending {
            release(&mut book.opening, self.peer);
        } else {
            release(&mut book.live, self.peer);
            book.revision = book.revision.wrapping_add(1);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{LogId, NodeId, Startup, lock};

    #[test]
    fn wrong_peer_and_repeated_empty_answers_do_not_change_revision() {
        let peers = Startup::default();
        let peer = NodeId::from_bytes([2; 32]);
        let mut opening = peers.open(peer);
        let revision = || super::lock(&peers.0).revision;
        let before = revision();
        opening.answer(NodeId::from_bytes([3; 32]), &[], 1);
        assert_eq!(revision(), before);
        opening.answer(peer, &[], 2);
        let answered = revision();
        assert_ne!(answered, before);
        opening.answer(peer, &[], 3);
        assert_eq!(revision(), answered);
    }

    #[test]
    fn inventory_after_a_matching_hello_invalidates_the_probe_without_counting_another_stream() {
        use super::{AgentHave, Epoch};

        let peers = Startup::default();
        let log = LogId::from_bytes([3; 32]);
        let peer = NodeId::from_bytes([2; 32]);
        peers.watch(log, 1);
        let another = peers.open(peer);
        let mut stream = peers.open(peer);
        stream.answer(peer, &[], 2);
        let before = lock(&peers.0).revision;
        let successor = Epoch {
            n: 3,
            claimant: peer,
        };
        let mut have = AgentHave {
            log_id: log,
            agent_id: None,
            hwm: Some(successor),
            max_n_seen: 3,
            tip: None,
            complete_seq: None,
            segments: vec![],
        };
        stream.answer(peer, std::slice::from_ref(&have), 3);
        assert!(!peers.current(log, before));
        have.max_n_seen = 2;
        have.hwm = Some(Epoch {
            n: 2,
            claimant: peer,
        });
        stream.answer(peer, &[have], 4);
        assert_eq!(lock(&peers.0).live.get(&peer), Some(&1));
        assert_eq!(lock(&peers.0).opening.get(&peer), Some(&1));
        drop(stream);
        drop(another);
        let book = lock(&peers.0);
        assert!(!book.live.contains_key(&peer));
        assert!(!book.opening.contains_key(&peer));
        let target = book.logs[&log].targets[&peer];
        assert_eq!(target.epoch, Some(successor));
        assert_eq!(target.max_n, 3);
    }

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
        assert!(!peers.current(log, observed));
        let opening = lock(&peers.0).revision;
        other.answer(b, &[], 4);
        assert!(!peers.current(log, opening));
        let latest = lock(&peers.0).revision;
        assert!(peers.current(log, latest));
        assert_eq!(peers.watch(log, 5), 1);
        drop(other);
        assert!(!peers.current(log, latest));
        peers.done(log);
        assert_eq!(peers.watch(log, 6), 6);
    }
}
