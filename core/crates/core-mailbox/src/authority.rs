//! Mailbox authority derived from the existing membership and placement views.

use std::collections::BTreeMap;

use core_carrier::{NodeAddr, VerifiedPeer};
use core_membership::MembershipView;
use core_placement::PlacementRecord;
use core_proto::{AgentId, NodeId};

use crate::{MailboxAuthority, MailboxRoute};

/// The immutable core state needed to make mailbox authorization decisions.
///
/// Routes and bindings are snapshots from the existing membership and placement
/// subsystems. Missing, inactive, or non-active placement state denies access.
#[derive(Clone, Debug)]
pub struct CoreMailboxAuthority {
    membership: MembershipView,
    local_node: NodeId,
    placements: BTreeMap<AgentId, PlacementRecord>,
    addresses: BTreeMap<NodeId, NodeAddr>,
    sender_bindings: BTreeMap<AgentId, NodeId>,
}

impl CoreMailboxAuthority {
    /// Creates an authority adapter over current core membership and placement state.
    #[must_use]
    pub fn new(
        membership: MembershipView,
        local_node: NodeId,
        placements: impl IntoIterator<Item = PlacementRecord>,
        addresses: impl IntoIterator<Item = NodeAddr>,
        sender_bindings: impl IntoIterator<Item = (AgentId, NodeId)>,
    ) -> Self {
        Self {
            membership,
            local_node,
            placements: placements
                .into_iter()
                .map(|placement| (placement.agent_id.clone(), placement))
                .collect(),
            addresses: addresses
                .into_iter()
                .map(|address| (address.id, address))
                .collect(),
            sender_bindings: sender_bindings.into_iter().collect(),
        }
    }

    fn active_owner(&self, agent_id: &str) -> Option<NodeId> {
        let agent = AgentId::new(agent_id);
        let placement = self.placements.get(&agent)?;
        let owner = placement.holder()?;
        (placement.may_append(&owner) && self.membership.is_member(&owner)).then_some(owner)
    }
}

impl MailboxAuthority for CoreMailboxAuthority {
    fn route(&self, from_agent_id: &str, to_agent_id: &str) -> Option<MailboxRoute> {
        self.active_owner(from_agent_id)?;
        let owner = self.active_owner(to_agent_id)?;
        self.addresses
            .get(&owner)
            .cloned()
            .map(|owner| MailboxRoute { owner })
    }

    fn sender_is_authorized(&self, peer: &VerifiedPeer, from_agent_id: &str) -> bool {
        let Some(bound_node) = self.sender_bindings.get(&AgentId::new(from_agent_id)) else {
            return false;
        };
        self.active_owner(from_agent_id) == Some(*bound_node)
            && matches!(peer, VerifiedPeer::Node(peer_node) if peer_node == bound_node)
    }

    fn local_is_owner(&self, to_agent_id: &str) -> bool {
        self.active_owner(to_agent_id) == Some(self.local_node)
    }
}
