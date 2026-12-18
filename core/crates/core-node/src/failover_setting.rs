//! Read the automatic-or-manual failover setting an agent has on this node (placement-v1 P-46).

use core_placement::failover::PeerFacts;
use core_placement::{FailoverSetting, PlacementRecord};
use core_proto::AgentId;
use core_store::Store;

use crate::{Node, NodeError};

impl<S: Store + 'static> Node<S> {
    /// What happens when the node holding `agent` goes away: a candidate takes over by itself
    /// after a window ([`FailoverSetting::Automatic`]), or only a user does
    /// ([`FailoverSetting::Manual`]). `None` when this node has no copy of the agent's log.
    ///
    /// The answer comes from the membership policy every replica holds and the classes the
    /// node knows its peers have ([`crate::NodeConfig::peer_classes`]), so it never needs the
    /// holder to be reachable. A node that does not know a peer's class does not count that peer
    /// as an automatic candidate (placement-v1 P-40), so ask the node that would claim: the
    /// holder reads `Manual` whenever it knows no other node's class.
    ///
    /// # Errors
    ///
    /// A store or log error.
    pub fn failover_setting(&self, agent: &AgentId) -> Result<Option<FailoverSetting>, NodeError> {
        let Some(record) = self.placement(agent)? else {
            return Ok(None);
        };
        Ok(Some(self.setting_for(&record)))
    }

    fn setting_for(&self, record: &PlacementRecord) -> FailoverSetting {
        let config = &self.inner.config;
        let mut facts = PeerFacts {
            classes: config.peer_classes.clone(),
            ..PeerFacts::default()
        };
        facts.classes.insert(self.inner.id, config.class);
        let view = self.inner.membership.view();
        FailoverSetting::of(&view, &record.agent_id, &facts, record.holder().as_ref())
    }
}
