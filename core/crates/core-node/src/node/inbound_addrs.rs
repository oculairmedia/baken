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

#[cfg(test)]
mod tests {
    use super::*;

    fn id(seed: u8) -> NodeId {
        core_proto::crypto::NodeKey::from_seed(&[seed; 32]).node_id()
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
