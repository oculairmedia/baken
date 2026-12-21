//! Request and reply surface of a single agent actor.
use core_log::Pos;
use core_placement::pipeline::MoveOptions;
use core_proto::{AgentId, Epoch};
use core_store::LogId;
use tokio::sync::oneshot;

use super::{AgentHandle, Command, FeedEntry, NodeError, Reply, TakenOver};

impl AgentHandle {
    /// The agent log.
    #[must_use]
    pub const fn log_id(&self) -> LogId {
        self.log_id
    }

    pub(crate) fn send(&self, command: Command) {
        let _ = self.tx.send(command);
    }

    pub(crate) fn is_closed(&self) -> bool {
        self.tx.is_closed()
    }

    pub(crate) async fn request<T>(
        &self,
        make: impl FnOnce(Reply<T>) -> Command,
    ) -> Result<T, NodeError> {
        let (reply, response) = oneshot::channel();
        self.tx.send(make(reply)).map_err(|_| NodeError::Stopped)?;
        response.await.map_err(|_| NodeError::Stopped)?
    }

    /// Exports letta-code's latest file changes now (the watcher does it on its own too); returns
    /// the canonical tip.
    ///
    /// # Errors
    ///
    /// [`NodeError`]; `NotHolder` when this node does not hold the agent.
    pub async fn flush(&self) -> Result<Pos, NodeError> {
        self.request(Command::Flush).await
    }

    /// Flushes and writes a checkpoint; returns its position.
    ///
    /// # Errors
    ///
    /// [`NodeError`].
    pub async fn checkpoint(&self) -> Result<Pos, NodeError> {
        self.request(Command::Checkpoint).await
    }

    /// Journals a feed entry; returns its feed seq.
    ///
    /// # Errors
    ///
    /// [`NodeError`].
    pub async fn append_feed(&self, entry: FeedEntry) -> Result<u64, NodeError> {
        self.request(|reply| Command::Feed { entry, reply }).await
    }

    /// Moves the agent to `target` (C1 §5.5) and waits until the target opened its epoch.
    ///
    /// # Errors
    ///
    /// [`NodeError::MoveAborted`] or [`NodeError::Refused`] when the move ended before the seal.
    pub async fn move_to(
        &self,
        target: core_proto::NodeId,
        options: MoveOptions,
    ) -> Result<(), NodeError> {
        self.move_to_epoch(target, options).await.map(|_| ())
    }

    /// Returns the epoch this transfer opened, even if a later move has already started.
    ///
    /// # Errors
    ///
    /// The same refusals and aborts as [`Self::move_to`].
    pub async fn move_to_epoch(
        &self,
        target: core_proto::NodeId,
        options: MoveOptions,
    ) -> Result<Epoch, NodeError> {
        self.request(|reply| Command::Move {
            target,
            options,
            reply,
        })
        .await
    }

    /// Takes the agent over on this node by hand (placement-v1 P-45): claims it with
    /// `epoch_open {reason: takeover}` over this node's canonical tip, installs the line and
    /// starts the runtime. The failover mode, candidate list and unreachable window do not apply:
    /// the user decided.
    ///
    /// # Errors
    ///
    /// [`NodeError::Refused`] with `unknown_agent` (no copy of the log), `busy` (a move, claim or
    /// startup is in progress), `already_holder`, `no_takeover`, `no_execute`, `not_active` or
    /// `quorum_unsupported` (see [`core_placement::TakeoverRefusal`]). Another [`NodeError`] when
    /// the install fails after the claim was written; the claim then stands and the node keeps
    /// retrying the install.
    pub async fn take_over(&self) -> Result<TakenOver, NodeError> {
        self.request(Command::TakeOver).await
    }

    /// Adds a subagent whose files ride in this agent's log.
    pub fn add_subagent(&self, agent: AgentId) {
        self.send(Command::AddSubagent(agent));
    }
}
