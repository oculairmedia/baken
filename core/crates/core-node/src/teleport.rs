//! Read the same teleport history on a holder or a replica, even during the startup probe.

use core_log::AgentLog;
use core_log::teleport::Replay;
use core_proto::{AgentId, ConversationId};
use core_store::Store;

use crate::{Node, NodeError};

impl<S: Store + 'static> Node<S> {
    /// Look up an authorized request before considering a fresh move (teleport v1 L-2).
    /// The caller must check the peer and conversation scope before exposing a reply.
    /// A pending handoff blocks a second attempt. Only an unseen key returns `None`.
    ///
    /// # Errors
    ///
    /// An empty key, an unreadable log or a missing or corrupt outcome payload.
    pub fn teleport_replay(
        &self,
        agent: &AgentId,
        conversation: &ConversationId,
        teleport: &str,
    ) -> Result<Option<Replay>, NodeError> {
        if [agent.as_str(), conversation.as_str(), teleport]
            .iter()
            .any(|part| part.trim().is_empty())
        {
            return Err(NodeError::Refused("empty teleport key".into()));
        }
        let judge = self.inner.judge();
        let log = AgentLog::for_agent(agent, &judge);
        Ok(self
            .store()
            .read(|txn| log.teleport_replay(txn, conversation.as_str(), teleport))?)
    }
}
