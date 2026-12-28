//! Transport hints keyed by the authenticated identity of the inbound session.

use std::collections::BTreeMap;

use core_carrier::{NodeAddr, VerifiedPeer};
use core_proto::NodeId;

#[derive(Default)]
pub(super) struct InboundAddrs(BTreeMap<NodeId, NodeAddr>);

impl InboundAddrs {
    pub(super) fn observe(&mut self, peer: VerifiedPeer, addr: NodeAddr) {
        if peer.node_id() == Some(&addr.id) {
            self.0.insert(addr.id, addr);
        }
    }

    pub(super) fn get(&self, id: NodeId) -> Option<NodeAddr> {
        self.0.get(&id).cloned()
    }

    pub(super) fn retain_members(&mut self, is_member: impl Fn(&NodeId) -> bool) {
        self.0.retain(|id, _| is_member(id));
    }
}

/// Both hints refer to the same member. Iroh takes one relay and a set of direct paths.
pub(super) fn merge_hints(learned: NodeAddr, supplied: NodeAddr) -> NodeAddr {
    debug_assert_eq!(learned.id, supplied.id);
    let mut seen = std::collections::BTreeSet::new();
    let direct = learned
        .direct
        .into_iter()
        .chain(supplied.direct)
        .filter(|addr| seen.insert(*addr))
        .collect();
    NodeAddr {
        id: learned.id,
        direct,
        relay: learned.relay.or(supplied.relay),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn id(seed: u8) -> NodeId {
        core_proto::crypto::NodeKey::from_seed(&[seed; 32]).node_id()
    }

    #[test]
    fn merges_hints_without_duplicates() {
        let a = "127.0.0.1:41001".parse().unwrap();
        let b = "127.0.0.1:41002".parse().unwrap();
        let mut learned = NodeAddr::new(id(1)).with_direct(a).with_direct(a);
        let mut supplied = NodeAddr::new(id(1)).with_direct(b).with_direct(a);
        supplied.relay = Some("supplied".into());
        let combined = merge_hints(learned.clone(), supplied.clone());
        assert_eq!(combined.direct, vec![a, b]);
        assert_eq!(combined.relay, supplied.relay);
        learned.relay = Some("learned".into());
        assert_eq!(merge_hints(learned.clone(), supplied).relay, learned.relay);
    }

    #[test]
    fn inbound_address_is_bound_to_its_authenticated_identity() {
        let mut cache = InboundAddrs::default();
        let alice = id(1);
        let bob = id(2);
        cache.observe(VerifiedPeer::Node(alice), NodeAddr::new(bob));
        assert_eq!(cache.get(bob), None);
        cache.observe(VerifiedPeer::Node(alice), NodeAddr::new(alice));
        assert_eq!(cache.get(alice), Some(NodeAddr::new(alice)));
        assert_eq!(cache.get(bob), None);
    }

    #[test]
    fn inbound_address_is_replaced_then_forgotten_on_revocation() {
        let mut cache = InboundAddrs::default();
        let alice = id(1);
        let bob = id(2);
        let fresh = NodeAddr::new(alice).with_direct("127.0.0.1:41234".parse().expect("socket"));
        cache.observe(VerifiedPeer::Node(bob), NodeAddr::new(bob));
        cache.observe(VerifiedPeer::Node(alice), NodeAddr::new(alice));
        cache.observe(VerifiedPeer::Node(alice), fresh.clone());
        assert_eq!(cache.get(alice), Some(fresh));
        cache.retain_members(|member| *member != alice);
        assert_eq!(cache.get(alice), None);
        assert_eq!(cache.get(bob), Some(NodeAddr::new(bob)));
    }
}
