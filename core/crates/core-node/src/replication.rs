//! How current this node's copy of an agent's log is (replication-v1): where the agent runs, and
//! how many entries this node lacks behind the highest head a peer that may hold a copy announced.
//!
//! The tracker adds no frame and no timer. It records the segment heads peers already send on
//! `baken/log/1` (the inventory after hello, and `head` notices) and wakes a log's subscribers when
//! that log stores, evaluates, appends or hears a head. A subscriber reads the status itself
//! ([`crate::Node::replication`]) after each wake. Everything is in memory and starts empty.

use std::collections::BTreeMap;
use std::sync::{Mutex, PoisonError};

use core_log::wire::AgentHave;
use core_membership::{Capability, MembershipView};
use core_proto::{Epoch, NodeId};
use core_store::LogId;
use tokio::sync::watch;

/// One agent's replication status on this node.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReplicationStatus {
    /// The node that holds the agent or is receiving it; none when nobody does.
    pub holder: Option<NodeId>,
    /// `active`, `moving`, `placeless` or `superseded_unknown` (placement-v1 P-63).
    pub state: String,
    /// The canonical epoch's number in this node's copy.
    pub epoch_n: u64,
    /// The seq of this node's canonical tip.
    pub local_tip_seq: u64,
    /// How many entries the highest head a peer that may hold a copy announced, at or above the
    /// canonical epoch, is ahead of the local tip (R-4); zero when none is.
    pub behind: u64,
    /// Local recovery folders for changes discovered after sealing a move.
    pub late_write_folders: Vec<String>,
    /// Source recovery is incomplete. Repair local storage and retry the move.
    pub late_write_scan_failed: bool,
}

/// Peers' announced heads of one log: per peer, the highest seq it named in each epoch.
pub type Heads = BTreeMap<NodeId, BTreeMap<Epoch, u64>>;

#[derive(Default)]
struct State {
    closed: bool,
    local: Option<watch::Sender<u64>>,
    late_failures: std::collections::BTreeSet<LogId>,
    heads: BTreeMap<LogId, Heads>,
    wakes: BTreeMap<LogId, watch::Sender<u64>>,
}

/// The replication tracker of one node.
pub struct Replication {
    me: NodeId,
    state: Mutex<State>,
}

/// Whether `peer` may legitimately hold a copy of an agent log: an active member that may
/// replicate (R-3). Anyone else's announcements never count.
#[must_use]
pub fn may_hold_copy(view: &MembershipView, peer: &NodeId) -> bool {
    view.is_member(peer) && view.has_capability(peer, Capability::NODE_REPLICATE)
}

/// Where this node stands in one log: its own id, its canonical epoch and its canonical tip's seq.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LocalCopy {
    /// This node.
    pub me: NodeId,
    /// Its canonical epoch.
    pub canonical: Epoch,
    /// Its canonical tip's seq.
    pub tip: u64,
}

/// R-4: the entries `local`'s tip lacks behind the highest head announced at or above its
/// canonical epoch; zero when none is ahead. Only `may_hold` peers' heads count ([`may_hold_copy`]
/// on a node), and only in segments this node did not claim whose claimant `may_hold` admits too:
/// a segment holds only its claimant's entries, so nobody is ahead of this node in its own
/// segment (R-3).
#[must_use]
pub fn behind_by(heads: &Heads, may_hold: impl Fn(&NodeId) -> bool, local: LocalCopy) -> u64 {
    let counts = |epoch: &Epoch| epoch.claimant != local.me && may_hold(&epoch.claimant);
    heads
        .iter()
        .filter(|(peer, _)| may_hold(peer))
        .flat_map(|(_, epochs)| {
            epochs
                .range(local.canonical..)
                .filter(|(epoch, _)| counts(epoch))
        })
        .map(|(_, seq)| seq.saturating_sub(local.tip))
        .max()
        .unwrap_or(0)
}

/// One segment head a peer announced for a log.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AnnouncedHead {
    /// The segment's epoch.
    pub epoch: Epoch,
    /// The head's sequence number.
    pub seq: u64,
}

impl Replication {
    /// An empty tracker for node `me`, whose own heads never count.
    #[must_use]
    pub fn new(me: NodeId) -> Self {
        Self {
            me,
            state: Mutex::new(State::default()),
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub(crate) fn late_failure(&self, id: LogId) -> bool {
        self.lock().late_failures.contains(&id)
    }

    pub(crate) fn set_late_failure(&self, id: LogId, failed: bool) {
        let mut state = self.lock();
        let changed = if failed {
            state.late_failures.insert(id)
        } else {
            state.late_failures.remove(&id)
        };
        if changed {
            wake(&mut state, id);
        }
    }

    /// `peer` announced `head` of `log_id` on its own session (R-2).
    /// Only the highest seq per peer and epoch is kept; a lower one changes nothing.
    pub fn announced(&self, log_id: LogId, peer: NodeId, head: AnnouncedHead) {
        if peer == self.me {
            return;
        }
        let mut state = self.lock();
        if state.closed {
            return;
        }
        let best = state
            .heads
            .entry(log_id)
            .or_default()
            .entry(peer)
            .or_default()
            .entry(head.epoch)
            .or_insert(head.seq);
        *best = (*best).max(head.seq);
        wake(&mut state, log_id);
    }

    /// `peer`'s inventory: every segment head of every log it listed (R-2).
    pub fn inventory(&self, peer: NodeId, logs: &[AgentHave]) {
        for have in logs {
            for segment in &have.segments {
                let head = AnnouncedHead {
                    epoch: segment.epoch,
                    seq: segment.head.seq,
                };
                self.announced(have.log_id, peer, head);
            }
        }
    }

    /// Something about `log_id` changed here (entries stored or appended, a re-evaluation, a gate
    /// change): its subscribers read the status again (R-5).
    pub fn touch(&self, log_id: LogId) {
        let mut state = self.lock();
        wake(&mut state, log_id);
        Self::wake_local(&state);
    }

    /// Membership changed (e.g. a peer was revoked): wake every active subscriber so `behind` and
    /// eligibility are recomputed without waiting for another log event.
    pub fn touch_all(&self) {
        let mut state = self.lock();
        Self::wake_local(&state);
        let logs: Vec<LogId> = state.wakes.keys().copied().collect();
        for log_id in logs {
            wake(&mut state, log_id);
        }
    }

    fn wake_local(state: &State) {
        if let Some(sender) = &state.local {
            sender.send_modify(|revision| *revision = revision.wrapping_add(1));
        }
    }

    pub(crate) fn subscribe_local(&self) -> Option<watch::Receiver<u64>> {
        self.subscribe_to(None)
    }

    /// The heads peers announced for `log_id`.
    #[must_use]
    pub fn heads(&self, log_id: LogId) -> Heads {
        self.lock().heads.get(&log_id).cloned().unwrap_or_default()
    }

    /// Wake-ups of `log_id`: the receiver sees a change after each [`Self::touch`] or announcement,
    /// coalesced like a watch, and an error once the tracker closed. `None` after [`Self::close`].
    #[must_use]
    pub fn subscribe(&self, log_id: LogId) -> Option<watch::Receiver<u64>> {
        self.subscribe_to(Some(log_id))
    }

    fn subscribe_to(&self, log_id: Option<LogId>) -> Option<watch::Receiver<u64>> {
        let mut state = self.lock();
        if state.closed {
            return None;
        }
        let sender = match log_id {
            Some(log_id) => state
                .wakes
                .entry(log_id)
                .or_insert_with(|| watch::Sender::new(0)),
            None => state.local.get_or_insert_with(|| watch::Sender::new(0)),
        };
        Some(sender.subscribe())
    }

    /// Ends every subscription (the node stops, R-7): each receiver's next wait fails, and no
    /// subscription opens again.
    pub fn close(&self) {
        let mut state = self.lock();
        state.closed = true;
        state.local = None;
        state.wakes.clear();
        state.heads.clear();
    }
}

/// Wakes `log_id`'s subscribers, and forgets its sender once nobody listens.
fn wake(state: &mut State, log_id: LogId) {
    let Some(sender) = state.wakes.get(&log_id) else {
        return;
    };
    if sender.receiver_count() == 0 {
        state.wakes.remove(&log_id);
        return;
    }
    sender.send_modify(|n| *n = n.wrapping_add(1));
}

#[cfg(test)]
mod tests {
    use super::{AnnouncedHead, Heads, LocalCopy, Replication, behind_by};
    use core_proto::{Epoch, NodeId};
    use core_store::LogId;
    use core_testkit::load_value;
    use serde_json::Value;

    fn id(fixture: &Value, alias: &Value) -> NodeId {
        fixture["ids"][alias.as_str().expect("an alias")]
            .as_str()
            .expect("an id")
            .parse()
            .expect("a node id")
    }

    fn epoch(fixture: &Value, value: &Value) -> Epoch {
        Epoch {
            n: value["n"].as_u64().expect("n"),
            claimant: id(fixture, &value["claimant"]),
        }
    }

    /// Records the case's heads through the tracker, as sessions would, and computes `behind`.
    fn behind_of(fixture: &Value, case: &Value) -> u64 {
        let me = id(fixture, &case["me"]);
        let replication = Replication::new(me);
        for head in case["heads"].as_array().expect("heads") {
            let peer = id(fixture, &head["peer"]);
            let segment = epoch(fixture, &head["epoch"]);
            let head = AnnouncedHead {
                epoch: segment,
                seq: head["seq"].as_u64().expect("seq"),
            };
            replication.announced(log(), peer, head);
        }
        let may_hold: Vec<NodeId> = case["may_hold"]
            .as_array()
            .expect("may_hold")
            .iter()
            .map(|alias| id(fixture, alias))
            .collect();
        let local = LocalCopy {
            me,
            canonical: epoch(fixture, &case["canonical"]),
            tip: case["local_tip"].as_u64().expect("local_tip"),
        };
        behind_by(
            &replication.heads(log()),
            |node| may_hold.contains(node),
            local,
        )
    }

    #[test]
    fn behind_follows_the_shared_fixture_and_no_peer_inflates_it() {
        let fixture = load_value("replication/replication-v1.json").expect("fixture");
        let cases = fixture["behind"].as_array().expect("behind cases");
        assert!(cases.len() >= 5);
        for case in cases {
            let name = case["name"].as_str().expect("name");
            assert_eq!(
                behind_of(&fixture, case),
                case["expect"].as_u64().expect("expect"),
                "{name}"
            );
        }
    }

    fn log() -> LogId {
        LogId::from_bytes([7; 32])
    }

    #[test]
    fn a_wake_reaches_a_subscriber_and_close_ends_it() {
        let replication = Replication::new(NodeId::from_bytes([1; 32]));
        let mut wakes = replication.subscribe(log()).expect("open");
        replication.touch(log());
        replication.announced(
            log(),
            NodeId::from_bytes([2; 32]),
            AnnouncedHead {
                epoch: Epoch::genesis(NodeId::from_bytes([2; 32])),
                seq: 4,
            },
        );
        assert!(wakes.has_changed().expect("open"));
        wakes.mark_unchanged();
        replication.close();
        assert!(
            wakes.has_changed().is_err(),
            "closing ends the subscription"
        );
        assert!(replication.subscribe(log()).is_none());
    }

    #[test]
    fn a_dropped_subscriber_leaves_no_sender_behind() {
        let replication = Replication::new(NodeId::from_bytes([1; 32]));
        drop(replication.subscribe(log()));
        replication.touch(log());
        assert!(replication.lock().wakes.is_empty());
    }

    #[test]
    fn own_heads_and_lower_heads_change_nothing() {
        let me = NodeId::from_bytes([1; 32]);
        let peer = NodeId::from_bytes([2; 32]);
        let epoch = Epoch::genesis(peer);
        let replication = Replication::new(me);
        replication.announced(log(), me, AnnouncedHead { epoch, seq: 9 });
        assert!(replication.heads(log()).is_empty());
        replication.announced(log(), peer, AnnouncedHead { epoch, seq: 9 });
        replication.announced(log(), peer, AnnouncedHead { epoch, seq: 3 });
        assert_eq!(replication.heads(log())[&peer][&epoch], 9);
    }

    #[test]
    fn nobody_counts_without_membership() {
        let peer = NodeId::from_bytes([2; 32]);
        let epoch = Epoch::genesis(peer);
        let heads: Heads = [(peer, [(epoch, 50)].into())].into();
        let mine = |me| LocalCopy {
            me,
            canonical: epoch,
            tip: 10,
        };
        let me = NodeId::from_bytes([1; 32]);
        assert_eq!(behind_by(&heads, |_| false, mine(me)), 0);
        assert_eq!(behind_by(&heads, |_| true, mine(me)), 40);
        assert_eq!(
            behind_by(&heads, |_| true, mine(peer)),
            0,
            "nobody is ahead in my own segment"
        );
    }
}
