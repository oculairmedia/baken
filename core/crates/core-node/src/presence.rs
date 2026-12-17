//! Which peers this node is in contact with now (presence-v1): a peer is online while at least
//! one `baken/log/1` session with it runs, and its last-seen time is when that last changed.
//!
//! Presence reads the lifetime of sessions the node already keeps; it adds no frame and no timer.
//! It is in-memory and starts empty on every start (PR-3).

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, PoisonError};

use core_proto::NodeId;
use tokio::sync::watch;

/// One peer as this node sees it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PeerPresence {
    /// The peer.
    pub node: NodeId,
    /// Whether at least one log session with it runs now (PR-1).
    pub online: bool,
    /// Wall-clock ms of its last online/offline transition (PR-2).
    pub last_seen_ms: u64,
}

/// The presence view: every peer this node had a session with since it started, ordered by id.
pub type PresenceView = Vec<PeerPresence>;

#[derive(Default)]
struct Entry {
    sessions: usize,
    last_seen_ms: u64,
}

/// The presence tracker of one node.
pub struct Presence {
    me: NodeId,
    peers: Mutex<BTreeMap<NodeId, Entry>>,
    view: watch::Sender<Arc<PresenceView>>,
}

impl Presence {
    /// An empty tracker for node `me`, which it never lists (PR-4).
    #[must_use]
    pub fn new(me: NodeId) -> Self {
        Self {
            me,
            peers: Mutex::new(BTreeMap::new()),
            view: watch::Sender::new(Arc::new(Vec::new())),
        }
    }

    /// The view now.
    #[must_use]
    pub fn view(&self) -> Arc<PresenceView> {
        Arc::clone(&self.view.borrow())
    }

    /// Changes of the view (PR-5). A watch: a receiver sees the latest view, and transitions made
    /// before it reads are coalesced into that one snapshot.
    #[must_use]
    pub fn subscribe(&self) -> watch::Receiver<Arc<PresenceView>> {
        self.view.subscribe()
    }

    /// A session with `peer` opened at `at_ms`. Returns whether the view changed.
    pub fn open(&self, peer: NodeId, at_ms: u64) -> bool {
        if peer == self.me {
            return false;
        }
        let mut peers = self.lock();
        let entry = peers.entry(peer).or_default();
        entry.sessions += 1;
        if entry.sessions > 1 {
            return false;
        }
        entry.last_seen_ms = at_ms;
        self.publish(&peers);
        true
    }

    /// A session with `peer` ended at `at_ms`. Returns whether the view changed.
    pub fn close(&self, peer: NodeId, at_ms: u64) -> bool {
        let mut peers = self.lock();
        let Some(entry) = peers.get_mut(&peer).filter(|entry| entry.sessions > 0) else {
            return false;
        };
        entry.sessions -= 1;
        if entry.sessions > 0 {
            return false;
        }
        entry.last_seen_ms = at_ms;
        self.publish(&peers);
        true
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, BTreeMap<NodeId, Entry>> {
        self.peers.lock().unwrap_or_else(PoisonError::into_inner)
    }

    // Publishing under the lock keeps concurrent transitions in the order they happened.
    fn publish(&self, peers: &BTreeMap<NodeId, Entry>) {
        let view = peers
            .iter()
            .map(|(node, entry)| PeerPresence {
                node: *node,
                online: entry.sessions > 0,
                last_seen_ms: entry.last_seen_ms,
            })
            .collect();
        self.view.send_replace(Arc::new(view));
    }
}

/// One running log session's share of its peer's presence: online from creation, and its end
/// recorded when dropped, however the session ended (closed, lost, cancelled).
pub(crate) struct Present<'a> {
    presence: &'a Presence,
    peer: NodeId,
    clock: &'a crate::clock::NodeClock,
}

impl<'a> Present<'a> {
    pub(crate) fn new(
        presence: &'a Presence,
        peer: NodeId,
        clock: &'a crate::clock::NodeClock,
    ) -> Self {
        presence.open(peer, clock.wall_ms());
        Self {
            presence,
            peer,
            clock,
        }
    }
}

impl Drop for Present<'_> {
    fn drop(&mut self) {
        self.presence.close(self.peer, self.clock.wall_ms());
    }
}

#[cfg(test)]
mod tests {
    use super::{NodeId, PeerPresence, Presence};
    use core_testkit::load_value;
    use serde_json::Value;

    fn id(fixture: &Value, alias: &str) -> NodeId {
        fixture["ids"][alias]
            .as_str()
            .expect("an alias")
            .parse()
            .expect("a node id")
    }

    fn view(fixture: &Value, rows: &Value) -> Vec<PeerPresence> {
        rows.as_array()
            .expect("a view")
            .iter()
            .map(|row| PeerPresence {
                node: id(fixture, row["peer"].as_str().expect("peer")),
                online: row["online"].as_bool().expect("online"),
                last_seen_ms: row["last_seen_ms"].as_u64().expect("last_seen_ms"),
            })
            .collect()
    }

    #[test]
    fn the_tracker_follows_the_shared_fixture() {
        let fixture = load_value("presence/presence-v1.json").expect("fixture");
        let cases = fixture["tracker"].as_array().expect("tracker cases");
        assert!(!cases.is_empty());
        for case in cases {
            let name = case["name"].as_str().expect("name");
            let presence = Presence::new(NodeId::from_bytes([0xee; 32]));
            let mut updates = presence.subscribe();
            for (index, step) in case["steps"].as_array().expect("steps").iter().enumerate() {
                let peer = id(&fixture, step["peer"].as_str().expect("peer"));
                let at = step["at_ms"].as_u64().expect("at_ms");
                let changed = match step["event"].as_str().expect("event") {
                    "open" => presence.open(peer, at),
                    "close" => presence.close(peer, at),
                    other => panic!("{name}: unknown event {other}"),
                };
                let publishes = step["publishes"].as_bool().expect("publishes");
                assert_eq!(changed, publishes, "{name} step {index}");
                assert_eq!(
                    updates.has_changed().expect("open"),
                    publishes,
                    "{name} step {index}: the view changes exactly on a transition"
                );
                updates.mark_unchanged();
                assert_eq!(
                    *presence.view(),
                    view(&fixture, &step["view"]),
                    "{name} step {index}"
                );
            }
        }
    }

    #[test]
    fn transitions_before_a_read_are_coalesced_into_the_latest_view() {
        let peer = NodeId::from_bytes([2; 32]);
        let presence = Presence::new(NodeId::from_bytes([1; 32]));
        let mut updates = presence.subscribe();
        assert!(presence.open(peer, 10));
        assert!(presence.close(peer, 20));
        assert!(presence.open(peer, 30));
        // Three transitions, one pending wake-up: the subscriber reads only the latest view.
        assert!(updates.has_changed().expect("open"));
        let latest = vec![PeerPresence {
            node: peer,
            online: true,
            last_seen_ms: 30,
        }];
        assert_eq!(**updates.borrow_and_update(), latest);
        assert!(!updates.has_changed().expect("open"));
    }

    #[test]
    fn the_node_never_lists_itself_and_an_unmatched_close_changes_nothing() {
        let me = NodeId::from_bytes([1; 32]);
        let presence = Presence::new(me);
        assert!(!presence.open(me, 5));
        assert!(!presence.close(NodeId::from_bytes([2; 32]), 6));
        assert!(presence.view().is_empty());
    }
}
