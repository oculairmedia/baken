#![allow(
    clippy::similar_names,
    reason = "a materializer and what it materialized read best side by side"
)]
//! One actor per agent log: the only writer of the node's entries for that agent.
//!
//! As holder it runs the exporter (letta-code's files into the log, on watcher bursts and on
//! request), appends feed entries, writes checkpoints (E4), and drives the source side of a move.
//! As replica it serves the target side of a move, evaluates automatic failover, indexes the feed
//! journal, and records nothing. On seeing a higher epoch while holding it stops at once (F4):
//! aborts the turn, stops the runtime and the exporter, and reports `fenced` to the new holder,
//! which records the stranded tail as a divergence.

use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use core_log::payload::{Checkpoint, EpochOpen, Payload, Reason, kind};
use core_log::{AgentLog, LogError, Pos, SignedEntry};
use core_membership::Capability;
use core_membership::policy::Quorum;
use core_placement::failover::{
    FailoverDecision, FailoverInput, Liveness, PeerFacts, StartupProbe, claim_retry_at, evaluate,
    may_resume, self_fenced,
};
use core_placement::fenced::report_if_fenced;
use core_placement::parity;
use core_placement::pipeline::{
    MoveOptions, MoveSource, MoveTarget, Prepare, PrepareRefusal, SourceAction, SourceEvent,
    SourcePhase, TargetAction, TargetEvent, TargetFacts, TargetPhase, check_prepare, check_request,
    recover_source, recover_target,
};
use core_placement::takeover::{check_takeover, uncertain_actions};
use core_placement::voter::{CastError, ClaimRequest, Tally, VoterView, cast_vote};
use core_placement::{PlaceMessage, PlacementRecord, SignedVote, SourceRecovery, TargetRecovery};
use core_projection::exporter::StreamingExporter;
use core_projection::lint::SecretScanner;
use core_projection::{BackendWatcher, Gitoxide, Materialized};
use core_proto::{AgentId, ConversationId, Epoch};
use core_store::{
    BindingKey, EntryHash, FeedRow, LogId, PayloadState, Store, StoreError, StoredEntry, Txn,
};
use tokio::sync::{mpsc, oneshot};

use crate::host::{AgentRuntime, Quiesce, runtime_env};
use crate::node::{Inner, NodeError};

mod fenced_projection;
mod install_intent;
mod move_seal;
mod pending_fences;
mod target_projection;

/// Checkpoint after this many entries (E4).
const CHECKPOINT_EVERY_ENTRIES: u64 = 500;
/// Or after this long with activity (E4).
const CHECKPOINT_EVERY_MS: u64 = 600_000;

type Reply<T> = oneshot::Sender<Result<T, NodeError>>;

/// What an actor is asked to do.
pub(crate) enum Command {
    /// Create the log here (genesis) and become holder.
    Create { agent: AgentId, reply: Reply<Pos> },
    /// Export now; reply with the tip.
    Flush(Reply<Pos>),
    /// The backend watcher saw a burst.
    Changed,
    /// Append a feed entry.
    Feed { entry: FeedEntry, reply: Reply<u64> },
    /// Flush and write a checkpoint.
    Checkpoint(Reply<Pos>),
    /// Move the agent to `target`.
    Move {
        target: core_proto::NodeId,
        options: MoveOptions,
        reply: Reply<Epoch>,
    },
    /// A user takes the agent over by hand (placement-v1 P-45).
    TakeOver(Reply<TakenOver>),
    /// Add a subagent whose files ride in this log.
    AddSubagent(AgentId),
    /// The log changed (replication or membership).
    LogChanged,
    /// A `baken/place/1` message.
    Place {
        from: core_proto::NodeId,
        message: PlaceMessage,
    },
    /// Recover after a restart.
    Resume,
    /// Stop holding and end.
    Stop(oneshot::Sender<()>),
}

/// A feed v1 entry to journal.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FeedEntry {
    /// The conversation.
    pub conversation_id: ConversationId,
    /// The turn.
    pub turn: String,
    /// `turn_open`, `stream_delta`, `turn_closed`, `user_message`, ...
    pub kind: String,
    /// The feed v1 entry JSON, verbatim.
    pub entry: Vec<u8>,
    /// A cumulative snapshot this one supersedes.
    pub replaces_feed_seq: Option<u64>,
}

/// What a manual takeover opened: the new epoch, and the tool actions the old holder started and
/// never finished (placement-v1 P-45). The same actions are in the signed `epoch_open`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TakenOver {
    /// The epoch the takeover opened.
    pub epoch: Epoch,
    /// Actions that may or may not have taken effect, ordered by idempotency key.
    pub uncertain: Vec<core_log::payload::Action>,
}

/// The handle of one agent's actor.
#[derive(Clone, Debug)]
pub struct AgentHandle {
    log_id: LogId,
    tx: mpsc::UnboundedSender<Command>,
}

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

/// Starts the actor of `log_id` on the current runtime.
pub(crate) fn spawn<S: Store + 'static>(inner: Arc<Inner<S>>, log_id: LogId) -> AgentHandle {
    let (tx, rx) = mpsc::unbounded_channel();
    let actor = Actor {
        started_ms: inner.clock.mono_ms(),
        inner,
        log_id,
        agent: None,
        tx: tx.clone(),
        holder: None,
        source: None,
        target: None,
        probe: None,
        awaiting_install_blob: false,
        claim: None,
        pending_install: false,
        subagents: Vec::new(),
        pending_fences: pending_fences::PendingFences::default(),
    };
    tokio::spawn(actor.run(rx));
    AgentHandle { log_id, tx }
}

struct Holder {
    exporter: StreamingExporter<Gitoxide>,
    epoch: Epoch,
    feed_heads: BTreeMap<ConversationId, u64>,
    since_checkpoint: u64,
    checkpoint_due_ms: Option<u64>,
    _watcher: Option<BackendWatcher>,
}

fn feed_row(entry_hash: EntryHash, payload: &Payload) -> Option<FeedRow> {
    let Payload::FeedAppend {
        conversation_id,
        feed_seq,
        ..
    } = payload
    else {
        return None;
    };
    Some(FeedRow {
        conversation_id: conversation_id.clone(),
        feed_seq: *feed_seq,
        entry_hash,
    })
}

// Conversation keys are global to the store. Only replace an existing mapping
// after proving it belongs to a discarded branch of this log.
fn indexed_hash(txn: &dyn Txn, row: &FeedRow) -> Result<Option<EntryHash>, StoreError> {
    Ok(txn
        .feed_rows(&row.conversation_id, row.feed_seq.checked_sub(1), 1)?
        .first()
        .filter(|old| old.feed_seq == row.feed_seq)
        .map(|old| old.entry_hash))
}

fn index_row(txn: &mut dyn Txn, row: &FeedRow) -> Result<(), StoreError> {
    match indexed_hash(txn, row)? {
        Some(hash) if hash != row.entry_hash => {
            Err(StoreError::Conflict("feed row already owned".into()))
        }
        Some(_) => Ok(()),
        None => txn.put_feed_row(row),
    }
}

fn history_payload(
    txn: &dyn Txn,
    entry: &StoredEntry,
) -> Result<Option<Payload>, fenced_projection::Failure> {
    use fenced_projection::Failure;

    match fenced_projection::payload(txn, entry) {
        // A stored entry is never scheduled for blob fetch. Waiting for it would park the writer forever.
        Err(Failure::Missing(_)) if entry.payload_state == PayloadState::Stored => {
            Err(Failure::Invalid)
        }
        result => result,
    }
}

fn discard_divergent_rows(
    txn: &mut dyn Txn,
    log_id: LogId,
    divergences: &[core_log::Divergence],
) -> Result<(), fenced_projection::Failure> {
    use fenced_projection::Failure;

    let mut retired = BTreeSet::new();
    for hash in divergences.iter().flat_map(|d| &d.tail) {
        let entry = txn.entry(hash)?.ok_or(Failure::Invalid)?;
        if entry.log_id != log_id || entry.entry_hash != *hash {
            return Err(Failure::Invalid);
        }
        if entry.kind != kind::FEED_APPEND {
            continue;
        }
        match history_payload(txn, &entry) {
            Ok(Some(payload)) => {
                let row = feed_row(*hash, &payload).ok_or(Failure::Invalid)?;
                if indexed_hash(txn, &row)? == Some(*hash) {
                    txn.delete_feed_row(&row.conversation_id, row.feed_seq)?;
                }
            }
            // This row may have been compacted while it still belonged to the active line.
            // The verified losing header identifies its exact mapping without the body.
            Ok(None) | Err(Failure::Missing(_)) => {
                retired.insert(*hash);
            }
            Err(error) => return Err(error),
        }
    }
    for row in txn.feed_rows_by_entry(&retired)?.values() {
        txn.delete_feed_row(&row.conversation_id, row.feed_seq)?;
    }
    Ok(())
}

#[derive(Default)]
struct HolderSeed {
    payloads: Vec<Payload>,
    feed_heads: BTreeMap<ConversationId, u64>,
    unassigned_prunes: u64,
}

impl HolderSeed {
    // A compacted header alone does not identify a conversation. Only a later
    // signed sequence or checkpoint can account for the missing positions.
    fn advance(
        &mut self,
        conversation: &ConversationId,
        seq: u64,
        appended: bool,
    ) -> Result<(), fenced_projection::Failure> {
        use fenced_projection::Failure::Invalid;

        let head = self.feed_heads.entry(conversation.clone()).or_default();
        let skipped = seq
            .checked_sub(*head)
            .and_then(|n| n.checked_sub(u64::from(appended)))
            .ok_or(Invalid)?;
        // Older writers allocated from the local index, so a reclassified tail
        // could leave a gap on the signed line. A later signed append establishes
        // its own sequence, never the contents of the gap. Still require proof
        // for every compacted position and any increase from a checkpoint alone.
        if !appended || self.unassigned_prunes != 0 {
            self.unassigned_prunes = self.unassigned_prunes.checked_sub(skipped).ok_or(Invalid)?;
        }
        *head = seq;
        Ok(())
    }

    // A retained row can identify even a conversation's very first closed
    // turn. Accept only the next sequence of its verified canonical entry.
    fn retained_prune(&mut self, row: Option<&FeedRow>) {
        if let Some(row) = row
            && self
                .feed_heads
                .get(&row.conversation_id)
                .copied()
                .unwrap_or(0)
                .checked_add(1)
                == Some(row.feed_seq)
        {
            self.feed_heads
                .insert(row.conversation_id.clone(), row.feed_seq);
        } else {
            // A later signed sequence or checkpoint may still account for this gap.
            self.unassigned_prunes += 1;
        }
    }

    /// Rebuild the derived index from the same verified snapshot that seeds the
    /// exporter. A missing blob or failed upsert rolls the entire repair back.
    fn recover<S: Store + 'static>(
        inner: &Inner<S>,
        record: &PlacementRecord,
    ) -> Result<Option<Self>, NodeError> {
        use fenced_projection::Failure;

        let judge = inner.judge();
        let log = AgentLog::new(record.log_id, &judge);
        let result = inner.store.write(|txn| {
            let analysis = log.analyze(&*txn)?;
            let line = analysis.line;
            if line
                .last()
                .is_none_or(|tip| tip.entry_hash != record.tip.hash)
            {
                return Err(Failure::Invalid);
            }
            discard_divergent_rows(txn, record.log_id, &analysis.divergences)?;
            let pruned = line
                .iter()
                .rev()
                .take_while(|entry| entry.kind != kind::CHECKPOINT)
                .filter(|entry| {
                    entry.kind == kind::FEED_APPEND && entry.payload_state == PayloadState::Pruned
                })
                .map(|entry| entry.entry_hash)
                .collect();
            let retained = txn.feed_rows_by_entry(&pruned)?;
            let mut seed = Self::default();
            for entry in line {
                let Some(payload) = history_payload(txn, &entry)? else {
                    if entry.kind == kind::FEED_APPEND {
                        seed.retained_prune(retained.get(&entry.entry_hash));
                    }
                    continue;
                };
                if let Some(row) = feed_row(entry.entry_hash, &payload) {
                    seed.advance(&row.conversation_id, row.feed_seq, true)?;
                    index_row(txn, &row)?;
                } else if let Payload::Checkpoint(checkpoint) = &payload {
                    for (conversation, seq) in &checkpoint.feed_heads {
                        seed.advance(conversation, *seq, false)?;
                    }
                }
                seed.payloads.push(payload);
            }
            if seed.unassigned_prunes != 0 {
                return Err(Failure::Invalid);
            }
            Ok(seed)
        });
        match result {
            Ok(seed) => Ok(Some(seed)),
            Err(Failure::Missing(_)) => Ok(None),
            Err(Failure::Invalid) => Err(NodeError::Refused(
                "incomplete or invalid holder history".into(),
            )),
            Err(Failure::Store(error)) => Err(error.into()),
            Err(Failure::Log(error)) => Err(error.into()),
        }
    }
}

struct SourceMove {
    machine: MoveSource,
    refusal_detail: Vec<String>,
    target: core_proto::NodeId,
    reply: Option<Reply<Epoch>>,
}

struct TargetMove {
    machine: MoveTarget,
    source: Epoch,
    proposed: Epoch,
    complete: Pos,
    staging: PathBuf,
    materialized: Option<Materialized>,
    mismatch: Option<core_projection::Mismatch>,
}

/// A restarted node's startup probe (C1 §5.6): it may resume, or open a sealed-to epoch, once
/// peers answered (a majority of voters with a quorum) or, with no answer, when `resume_alone`.
struct Probe {
    started_ms: u64,
    deadline_ms: u64,
    retry: Option<StartRetry>,
}

impl Probe {
    // Reading the marker may block. Keep the watch and any remaining retry
    // budget until the read succeeds and the inventory is still current.
    fn take_for_resume(
        slot: &mut Option<Self>,
        marker: Result<bool, NodeError>,
        current: bool,
    ) -> Option<(Self, bool)> {
        let pending = marker.ok()?;
        if !current {
            return None;
        }
        Some((slot.take()?, pending))
    }
}

// The backend has already been installed. Retry only acquiring the runtime, never the install or an input.
const START_DELAYS_MS: &[u64] = &[1_000, 2_000, 4_000];

#[derive(Clone, Copy)]
struct StartRetry {
    epoch: Epoch,
    due_ms: u64,
    remaining: &'static [u64],
}

/// A failover claim waiting for a quorum certificate (C1 §5.8).
struct PendingClaim {
    request: ClaimRequest,
    tally: Tally,
    attempt: u32,
    retry_at_ms: u64,
}

struct Actor<S: Store + 'static> {
    inner: Arc<Inner<S>>,
    log_id: LogId,
    agent: Option<AgentId>,
    tx: mpsc::UnboundedSender<Command>,
    holder: Option<Holder>,
    source: Option<SourceMove>,
    target: Option<TargetMove>,
    probe: Option<Probe>,
    awaiting_install_blob: bool,
    claim: Option<PendingClaim>,
    /// A takeover whose open is written but whose install failed. No other node retries the
    /// epoch, so this node reinstalls from a fresh projection on later ticks.
    pending_install: bool,
    subagents: Vec<AgentId>,
    pending_fences: pending_fences::PendingFences,
    started_ms: u64,
}

impl<S: Store + 'static> Inner<S> {
    /// The stored placement can still name a revoked node. Check execution
    /// authority inside every transaction that signs local agent log entries.
    fn write_as_executor<T, E>(
        &self,
        write: impl FnOnce(&mut dyn Txn) -> Result<T, E>,
    ) -> Result<T, E>
    where
        E: From<StoreError> + From<LogError>,
    {
        self.membership.while_current(|view| {
            self.store.write(|txn| {
                if !view.has_capability(&self.id, Capability::NODE_EXECUTE) {
                    return Err(LogError::NotHolder("node.execute required".into()).into());
                }
                write(txn)
            })
        })
    }
}

impl<S: Store + 'static> Actor<S> {
    async fn run(mut self, mut rx: mpsc::UnboundedReceiver<Command>) {
        let mut membership = self.inner.membership.subscribe();
        let mut tick = tokio::time::interval(self.inner.config.tick);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            tokio::select! {
                // Direct membership inserts publish the watch even without a queued LogChanged.
                Ok(()) = membership.changed(), if self.holder.is_some() => {
                    self.fence_if_revoked().await;
                }
                command = rx.recv() => match command {
                    None => break,
                    Some(Command::Stop(done)) => {
                        self.stop_holding().await;
                        let _ = done.send(());
                        break;
                    }
                    Some(command) => self.handle(command).await,
                },
                _ = tick.tick() => self.on_tick().await,
            }
        }
    }

    fn me(&self) -> core_proto::NodeId {
        self.inner.id
    }

    fn now(&self) -> u64 {
        self.inner.clock.mono_ms()
    }

    fn record(&mut self) -> Option<PlacementRecord> {
        let record = self.inner.record(self.log_id).ok().flatten();
        if let Some(record) = &record {
            self.agent.get_or_insert_with(|| record.agent_id.clone());
        }
        record
    }

    fn require_execution(&self) -> Result<(), NodeError> {
        let view = self.inner.membership.view();
        if !view.has_capability(&self.me(), Capability::NODE_EXECUTE) {
            return Err(NodeError::Refused("node.execute required".into()));
        }
        Ok(())
    }

    // Check after dequeue: a move or grant change may have overtaken a host request.
    // Internal move checkpoints still run through the actor's own quiesce path.
    fn admit_host_write(&self) -> Result<(), NodeError> {
        self.require_execution()?;
        let moving = self.inner.is_moving(self.log_id);
        let active = self
            .inner
            .record(self.log_id)?
            .is_some_and(|record| record.gate(&self.me(), moving) == core_placement::Gate::Active);
        if self.holder.is_none() || !active {
            return Err(NodeError::Refused("not_holder".into()));
        }
        Ok(())
    }

    async fn handle(&mut self, command: Command) {
        match command {
            Command::Create { agent, reply } => {
                let result = self.create(agent).await;
                let _ = reply.send(result);
            }
            Command::Flush(reply) => {
                let result = self.admit_host_write().and_then(|()| self.flush());
                let _ = reply.send(result);
            }
            Command::Changed => {
                let _ = self.flush();
            }
            Command::Feed { entry, reply } => {
                let result = self
                    .admit_host_write()
                    .and_then(|()| self.append_feed(entry));
                let _ = reply.send(result);
            }
            Command::Checkpoint(reply) => {
                let result = self
                    .admit_host_write()
                    .and_then(|()| self.write_checkpoint());
                let _ = reply.send(result);
            }
            Command::Move {
                target,
                options,
                reply,
            } => self.start_move(target, options, reply).await,
            Command::TakeOver(reply) => {
                let result = self.take_over().await;
                let _ = reply.send(result);
            }
            Command::AddSubagent(agent) => {
                if let Some(holder) = &mut self.holder {
                    holder.exporter.add_subagent(agent.as_str());
                }
                self.subagents.push(agent);
            }
            Command::LogChanged => self.on_log_changed().await,
            Command::Place { from, message } => self.on_place(from, message).await,
            Command::Resume => {
                self.resume().await;
                if self.probe.is_none() {
                    self.inner.startup.done(self.log_id);
                }
            }
            Command::Stop(_) => {}
        }
    }

    // ----- holding -----

    async fn create(&mut self, agent: AgentId) -> Result<Pos, NodeError> {
        self.require_execution()?;
        if let Some(record) = self.record() {
            return self.create_again(&record).await;
        }
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let open = EpochOpen {
            agent_id: Some(agent.clone()),
            reason: Reason::Genesis,
            prior_epoch: None,
            votes: Vec::new(),
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: Some(self.inner.parity.clone()),
            prior_head_seen: None,
            uncertain: Vec::new(),
        };
        let key = Arc::clone(&self.inner.key);
        let ts = self.inner.clock.wall_ms();
        let entry = self
            .inner
            .write_as_executor(|txn| log.genesis(txn, &key, open, ts))?;
        self.inner.publish(self.log_id, &[entry]);
        self.agent = Some(agent);
        self.become_holder(None).await
    }

    /// A create for a log this node already has. An earlier create here that wrote the genesis but
    /// failed to take the holder role (the runtime did not start) left only the genesis, with this
    /// node its claimant and nothing holding, moving or probing the agent: this create finishes
    /// it. Any other existing log (held, moving, being probed, or another node's) is refused.
    async fn create_again(&mut self, record: &PlacementRecord) -> Result<Pos, NodeError> {
        let genesis_only_here = record.epoch.claimant == self.me() && record.tip.seq == 0;
        let busy = [
            self.holder.is_some(),
            self.source.is_some(),
            self.target.is_some(),
            self.probe.is_some(),
            self.claim.is_some(),
        ]
        .contains(&true);
        if genesis_only_here && !busy {
            return self.become_holder(None).await;
        }
        Err(NodeError::Refused(format!(
            "agent {} already exists",
            record.agent_id.as_str()
        )))
    }

    /// Takes the holder role over the current canonical line: seeds the exporter with it, starts
    /// the runtime and the watcher, exports anything newer and writes the post-open checkpoint.
    async fn become_holder(&mut self, probe: Option<&Probe>) -> Result<Pos, NodeError> {
        if self.holder.is_some() {
            return Err(NodeError::Refused("runtime already attached".into()));
        }
        let record = self
            .record()
            .filter(|record| record.may_append(&self.me()))
            .ok_or_else(|| NodeError::Refused("no placement".into()))?;
        if install_intent::pending(self.inner.store.as_ref(), self.log_id)? {
            return Err(NodeError::Refused("backend install pending".into()));
        }
        let bindings = self.inner.store.bindings().bindings()?;
        let runtime = AgentRuntime {
            agent_id: record.agent_id.clone(),
            backend_dir: self.inner.config.backend_dir.clone(),
            hooks_dir: self.inner.hooks_dir()?,
            env: runtime_env(&self.inner.config.backend_dir, &bindings),
        };
        let inner = Arc::clone(&self.inner);
        let tx = self.tx.clone();
        let subagents = self.subagents.clone();
        let hooks_dir = runtime.hooks_dir.clone();
        let holder = self
            .inner
            .backend_jobs
            .spawn(move || {
                let Some(seed) = HolderSeed::recover(&inner, &record)? else {
                    return Ok(None);
                };
                let bindings = bindings.into_iter().map(|(_, value)| value);
                let backend = &inner.config.backend_dir;
                target_projection::ensure_dir(backend)
                    .map_err(|e| NodeError::Refused(e.to_string()))?;
                let mut exporter = StreamingExporter::new(
                    backend,
                    Gitoxide,
                    record.agent_id.as_str(),
                    SecretScanner::new(bindings),
                );
                for sub in &subagents {
                    exporter.add_subagent(sub.as_str());
                }
                exporter.seed(seed.payloads.iter())?;
                let watcher =
                    BackendWatcher::start(backend, inner.config.watch_debounce, move |_| {
                        let _ = tx.send(Command::Changed);
                    })
                    .ok();
                target_projection::ensure_dir(&hooks_dir)
                    .map_err(|e| NodeError::Refused(e.to_string()))?;
                Ok::<_, NodeError>(Some(Holder {
                    exporter,
                    epoch: record.epoch,
                    feed_heads: seed.feed_heads,
                    since_checkpoint: 0,
                    checkpoint_due_ms: None,
                    _watcher: watcher,
                }))
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        let Some(holder) = holder else {
            self.awaiting_install_blob = true;
            return Err(NodeError::Refused("holder awaiting payload".into()));
        };
        self.activate_holder(holder, &runtime, probe).await
    }

    async fn activate_holder(
        &mut self,
        holder: Holder,
        runtime: &AgentRuntime,
        probe: Option<&Probe>,
    ) -> Result<Pos, NodeError> {
        let epoch = holder.epoch;
        self.require_execution()?;
        self.attach_runtime(runtime, epoch, probe).await?;
        self.holder = Some(holder);
        if let Err(error) = self.require_execution() {
            self.fence_holder().await;
            return Err(error);
        }
        let checkpoint = self.write_checkpoint();
        if checkpoint.is_ok() {
            self.inner.set_serving(self.log_id, Some(epoch));
            self.inner.copy_placement(self.log_id);
        } else {
            self.stop_holding().await;
        }
        checkpoint
    }

    /// Lost startup evidence can be refreshed. A changed writer, revoked grant or
    /// failed placement read cannot authorize a retry of this attachment.
    async fn attach_runtime(
        &mut self,
        runtime: &AgentRuntime,
        epoch: Epoch,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        self.require_start_authority(epoch, probe)?;
        if probe.is_some_and(|p| !self.still_admitted(p)) {
            self.retry_start(epoch, probe);
            return Err(NodeError::Refused("startup evidence changed".into()));
        }
        self.inner.host.start(runtime).await?;
        if let Err(error) = self.require_start_authority(epoch, probe) {
            let _ = self.inner.host.stop(&runtime.agent_id).await;
            return Err(error);
        }
        if probe.is_some_and(|p| !self.still_admitted(p)) {
            self.detach_for_retry(&runtime.agent_id, epoch, probe).await;
            return Err(NodeError::Refused("startup evidence changed".into()));
        }
        Ok(())
    }

    fn require_start_authority(
        &self,
        epoch: Epoch,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        let current = self.inner.record(self.log_id)?;
        let view = self.inner.membership.view();
        if !view.has_capability(&self.me(), Capability::NODE_EXECUTE)
            || !current.is_some_and(|r| r.epoch == epoch && r.may_append(&self.me()))
            || probe
                .and_then(|p| p.retry)
                .is_some_and(|retry| retry.epoch != epoch)
        {
            return Err(NodeError::Refused(
                "holder superseded during startup".into(),
            ));
        }
        Ok(())
    }

    async fn stop_holding(&mut self) {
        self.inner.set_serving(self.log_id, None);
        self.pending_fences = pending_fences::PendingFences::default();
        if self.holder.take().is_some()
            && let Some(agent) = self.agent.clone()
        {
            let _ = self.inner.host.stop(&agent).await;
        }
    }

    fn append(
        &mut self,
        payloads: impl Iterator<Item = Result<Payload, core_projection::ProjectionError>>,
    ) -> Result<Vec<SignedEntry>, NodeError> {
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let key = Arc::clone(&self.inner.key);
        let ts = self.inner.clock.wall_ms();
        let entries = self.inner.write_as_executor(|txn| {
            // One transaction for the entire scan. Only signed headers outlive each payload.
            payloads
                .map(|payload| Ok(log.append(txn, &key, &payload?, ts)?))
                .collect::<Result<Vec<_>, NodeError>>()
        })?;
        self.inner.publish(self.log_id, &entries);
        if let Some(holder) = &mut self.holder {
            holder.since_checkpoint += entries.len() as u64;
            holder
                .checkpoint_due_ms
                .get_or_insert(self.inner.clock.mono_ms() + CHECKPOINT_EVERY_MS);
        }
        Ok(entries)
    }

    fn tip(&mut self) -> Result<Pos, NodeError> {
        self.record()
            .map(|r| r.tip)
            .ok_or_else(|| NodeError::Refused("no placement".into()))
    }

    fn flush(&mut self) -> Result<Pos, NodeError> {
        self.require_execution()?;
        let Some(holder) = &mut self.holder else {
            return Err(NodeError::Refused("not_holder".into()));
        };
        let staged = holder.exporter.scan().map_err(NodeError::from);
        let result = staged.and_then(|mut batch| {
            if !batch.is_empty() {
                self.append(batch.payloads()?)?;
            }
            Ok(())
        });
        if let Err(error) = result {
            // The exporter counted the batch as exported: rebuild it from the log.
            self.reseed()?;
            return Err(error);
        }
        let due = self.holder.as_ref().is_some_and(|h| {
            h.since_checkpoint >= CHECKPOINT_EVERY_ENTRIES
                || h.checkpoint_due_ms.is_some_and(|t| t <= self.now())
        });
        if due {
            return self.checkpoint_now();
        }
        self.tip()
    }

    fn reseed(&mut self) -> Result<(), NodeError> {
        let line = self.inner.canonical(self.log_id, None)?;
        if let (Some(holder), Some(agent)) = (&mut self.holder, &self.agent) {
            let backend = holder.exporter.root().to_path_buf();
            let scope = holder.exporter.scope().clone();
            let bindings = self.inner.store.bindings().bindings()?;
            let mut exporter = StreamingExporter::new(
                &backend,
                Gitoxide,
                agent.as_str(),
                SecretScanner::new(bindings.into_iter().map(|(_, value)| value)),
            );
            for agent in scope {
                exporter.add_subagent(&agent);
            }
            exporter.seed(line.iter().map(|(_, p)| p))?;
            holder.exporter = exporter;
        }
        Ok(())
    }

    /// RH-7b: after the host's idle fence, include working tree edits in the exported refs.
    /// A regular periodic checkpoint never commits a live turn's unfinished edits.
    async fn move_checkpoint(&mut self) -> Result<Pos, NodeError> {
        use core_projection::{GitBackend as _, ProjectionError, layout};

        let holder = self.holder.as_ref().ok_or(NodeError::Stopped)?;
        let root = holder.exporter.root().to_path_buf();
        let scope = holder.exporter.scope().clone();
        let node = self.me();
        let seconds = self.inner.clock.wall_ms() / 1000;
        let job = self.inner.backend_jobs.spawn(move || {
            for agent in scope {
                if let Some(repo) = layout::checked_memory_repo(&root, &agent)? {
                    Gitoxide.commit_memory(&repo, node.as_bytes(), seconds)?;
                }
            }
            Ok::<_, ProjectionError>(())
        })?;
        job.await.map_err(|_| NodeError::Stopped)??;
        self.write_checkpoint()
    }

    fn write_checkpoint(&mut self) -> Result<Pos, NodeError> {
        self.flush()?;
        self.checkpoint_now()
    }

    fn checkpoint_now(&mut self) -> Result<Pos, NodeError> {
        let Some(holder) = &self.holder else {
            return Err(NodeError::Refused("not_holder".into()));
        };
        let heads: Vec<(ConversationId, u64)> = holder
            .feed_heads
            .iter()
            .map(|(c, s)| (c.clone(), *s))
            .collect();
        let checkpoint = holder.exporter.checkpoint(heads, &self.inner.parity);
        let entries = self.append(std::iter::once(Ok(Payload::Checkpoint(checkpoint))))?;
        if let Some(holder) = &mut self.holder {
            holder.since_checkpoint = 0;
            holder.checkpoint_due_ms = None;
        }
        let entry = entries.first().ok_or(NodeError::Stopped)?;
        Ok(Pos {
            seq: entry.header().seq,
            hash: entry.hash(),
        })
    }

    fn append_feed(&mut self, feed: FeedEntry) -> Result<u64, NodeError> {
        let Some(holder) = &self.holder else {
            return Err(NodeError::Refused("not_holder".into()));
        };
        let signed_head = holder
            .feed_heads
            .get(&feed.conversation_id)
            .copied()
            .unwrap_or(0);
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let key = Arc::clone(&self.inner.key);
        let ts = self.inner.clock.wall_ms();
        let (entry, seq) = self.inner.write_as_executor(|txn| {
            // The index may have lost a row to retention. It must never advance
            // beyond the signed history of the writer we attached.
            if txn
                .feed_head(&feed.conversation_id)?
                .is_some_and(|head| head > signed_head)
            {
                return Err(NodeError::Refused(
                    "feed index ahead of signed history".into(),
                ));
            }
            let seq = signed_head
                .checked_add(1)
                .ok_or_else(|| NodeError::Refused("feed sequence exhausted".into()))?;
            let payload = Payload::FeedAppend {
                conversation_id: feed.conversation_id.clone(),
                feed_seq: seq,
                turn: feed.turn.clone(),
                entry_kind: feed.kind.clone(),
                entry: feed.entry.clone(),
                replaces_feed_seq: feed.replaces_feed_seq,
            };
            let entry = log.append(txn, &key, &payload, ts)?;
            txn.put_feed_row(&FeedRow {
                conversation_id: feed.conversation_id.clone(),
                feed_seq: seq,
                entry_hash: entry.hash(),
            })?;
            Ok::<_, NodeError>((entry, seq))
        })?;
        self.inner
            .publish(self.log_id, std::slice::from_ref(&entry));
        if let Some(holder) = &mut self.holder {
            holder.feed_heads.insert(feed.conversation_id, seq);
            holder.since_checkpoint += 1;
        }
        Ok(seq)
    }

    /// Reclassify losing rows and index the new line in one snapshot. A replica
    /// need not become the holder before it can serve the corrected journal.
    fn index_feed(&self) -> Result<(), fenced_projection::Failure> {
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        self.inner.store.write(|txn| {
            let analysis = log.analyze(&*txn)?;
            discard_divergent_rows(txn, self.log_id, &analysis.divergences)?;
            for entry in analysis.line {
                if entry.kind == kind::FEED_APPEND && entry.payload_state == PayloadState::Stored {
                    let payload =
                        history_payload(txn, &entry)?.ok_or(fenced_projection::Failure::Invalid)?;
                    let row = feed_row(entry.entry_hash, &payload)
                        .ok_or(fenced_projection::Failure::Invalid)?;
                    index_row(txn, &row)?;
                }
            }
            Ok(())
        })
    }

    // ----- replication events -----

    async fn fence_holder(&mut self) {
        // A durable seal stays committed even when this node loses execution.
        if self.source.as_ref().is_some_and(|s| !s.machine.committed()) {
            self.drive_source(SourceEvent::HigherEpochSeen).await;
        }
        self.abort_and_stop().await;
    }

    async fn abort_and_stop(&mut self) {
        if let Some(agent) = self.agent.clone() {
            let _ = self.inner.host.abort_turn(&agent).await;
        }
        self.stop_holding().await;
    }

    async fn fence_if_revoked(&mut self) {
        if self.holder.is_some() && self.require_execution().is_err() {
            self.fence_holder().await;
        }
    }

    async fn on_log_changed(&mut self) {
        // Revocation can invalidate the only genesis and leave no record at all.
        self.fence_if_revoked().await;
        let Some(record) = self.record() else {
            return;
        };
        self.advance_source(&record).await;
        // F4: a holder that sees a higher epoch stops at once.
        if let Some(holder) = &self.holder
            && !record.may_append(&self.me())
            && !self.source.as_ref().is_some_and(|s| s.machine.committed())
        {
            let held = holder.epoch;
            self.fence_holder().await;
            self.report_fenced(&record, held);
        }
        if self.holder.is_none() {
            let _ = self.index_feed();
        } else if record.may_append(&self.me()) {
            self.inner.retry_catalog(self.log_id);
        }
        // Only consume an existing wait. Advancing the target below can replace this seal
        // with our open and start a new wait that belongs to the next notification.
        if self.awaiting_install_blob && self.probe.is_none() && self.holder.is_none() {
            self.awaiting_install_blob = false;
            if record.may_append(&self.me()) {
                self.start_probe();
            } else {
                self.inner.startup.done(self.log_id);
            }
        }
        self.advance_target(&record).await;
        if self.probe.is_some() {
            self.advance_probe().await;
        }
        // Both replicated entries and completed blob fetches send LogChanged.
        let ready = self.pending_fences.ready_in(self.inner.store.as_ref());
        for report in ready {
            self.on_fenced(report.epoch.claimant, report);
        }
    }

    fn report_fenced(&self, record: &PlacementRecord, held: Epoch) {
        let row = self
            .inner
            .store
            .read(|txn| txn.segment(&self.log_id, &held));
        let Ok(Some(segment)) = row else {
            return;
        };
        let segment_head = Pos {
            seq: segment.head_seq,
            hash: segment.head_hash,
        };
        if let (Some(report), Some(holder)) = (
            report_if_fenced(record, held, segment_head),
            record.holder(),
        ) {
            self.inner.send_place(holder, &PlaceMessage::Fenced(report));
        }
    }

    // ----- place messages -----

    async fn on_place(&mut self, from: core_proto::NodeId, message: PlaceMessage) {
        match message {
            PlaceMessage::MoveRequest { target, .. } => {
                let options = MoveOptions {
                    quiesce_timeout_ms: self.inner.membership.view().policy().quiesce_timeout_ms,
                    stop_turn: false,
                };
                let (reply, _) = oneshot::channel();
                self.start_move(target, options, reply).await;
            }
            PlaceMessage::Prepare {
                log_id,
                from: from_epoch,
                proposed,
                store_format,
                runtime_parity,
            } => {
                let prepare = Prepare {
                    log_id,
                    from: from_epoch,
                    proposed,
                    store_format,
                    runtime_parity,
                };
                self.on_prepare(from, prepare);
            }
            PlaceMessage::Prepared { complete } => {
                self.drive_source(SourceEvent::Prepared { complete }).await;
            }
            PlaceMessage::Refused { reason, detail } => {
                if let Some(source) = &mut self.source
                    && source.target == from
                {
                    source.refusal_detail = detail;
                    self.drive_source(SourceEvent::Refused(reason)).await;
                }
            }
            PlaceMessage::Verified { checkpoint } => {
                self.drive_source(SourceEvent::Verified(checkpoint)).await;
            }
            PlaceMessage::VerifyFailed { .. } => {
                self.drive_source(SourceEvent::VerifyFailed).await;
            }
            PlaceMessage::Abort { reason } => self.on_move_abort(reason).await,
            PlaceMessage::Commit { seal } => self.on_move_commit(from, &seal).await,
            PlaceMessage::Fenced(report) => self.on_fenced(from, report),
            PlaceMessage::ClaimRequest {
                log_id,
                epoch,
                parent,
                reason,
            } => {
                let request = ClaimRequest {
                    log_id,
                    epoch,
                    parent,
                    manual: reason == Reason::Takeover,
                };
                if let Some(reply) = self.vote(&request) {
                    self.inner.send_place(from, &reply);
                }
            }
            PlaceMessage::ClaimVote { vote } => self.on_vote(vote).await,
            // A refusal only means fewer votes; the claim retries on its schedule.
            PlaceMessage::ClaimRefused { .. } => {}
        }
    }

    async fn on_move_abort(&mut self, reason: String) {
        if self.source.is_some() {
            self.drive_source(SourceEvent::PeerAborted(reason.clone()))
                .await;
        }
        if self.target.is_some() {
            self.drive_target(TargetEvent::PeerAborted(reason)).await;
        }
    }

    /// A commit is a hint. An early one will be followed by log replication, and a
    /// delayed one cannot name the tip once the receiver has opened its epoch.
    async fn on_move_commit(&mut self, from: core_proto::NodeId, seal: &[u8]) {
        if let Ok(entry) = SignedEntry::from_bytes(seal)
            && entry.header().kind == kind::EPOCH_SEAL
            && entry.header().epoch.claimant == from
            && let Some(record) = self.record()
            && entry.hash() == record.tip.hash
        {
            self.advance_target(&record).await;
        }
    }

    // ----- quorum votes -----

    /// Answers a `claim_request` as a voter (V1-V4): the promise is persisted in the same
    /// transaction that decides, and that transaction commits before the vote is sent.
    fn vote(&mut self, request: &ClaimRequest) -> Option<PlaceMessage> {
        if request.log_id != self.log_id {
            return None;
        }
        let view = self.inner.membership.view();
        let me = self.me();
        let now = self.now();
        // V3 asks whether this voter heard the holder; a voter that is the holder hears itself.
        let holder_heard_ms = self.record().and_then(|r| r.holder()).and_then(|holder| {
            if holder == me {
                Some(now)
            } else {
                self.inner.last_heard(&holder)
            }
        });
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let key = Arc::clone(&self.inner.key);
        let cast = self.inner.store.write(|txn| {
            let line = log.canonical_line(&*txn)?;
            let complete_seq = line.last().map_or(0, |e| e.seq);
            let voter = VoterView {
                me,
                policy: view.policy(),
                line: &line,
                complete_seq,
                holder_heard_ms,
                now_ms: now,
            };
            match cast_vote(txn, &key, request, &voter) {
                Ok(vote) => Ok(Ok(vote)),
                Err(CastError::Refused(refusal)) => Ok(Err(refusal.code())),
                // The store keeps one fork point per epoch and never lowers a promise (V1).
                Err(CastError::Store(
                    core_store::StoreError::Fenced { .. } | core_store::StoreError::Conflict(_),
                )) => Ok(Err("promised")),
                Err(CastError::Store(error)) => Err(NodeError::Store(error)),
                Err(CastError::Vote(_)) => Err(NodeError::Refused("vote".into())),
            }
        });
        match cast {
            Ok(Ok(vote)) => Some(PlaceMessage::ClaimVote { vote }),
            Ok(Err(reason)) => Some(PlaceMessage::ClaimRefused {
                reason: reason.to_owned(),
            }),
            Err(_) => None,
        }
    }

    /// Counts a vote for this node's pending claim; claims once the certificate is complete.
    async fn on_vote(&mut self, vote: SignedVote) {
        let Some(claim) = &mut self.claim else {
            return;
        };
        if !claim.tally.add(vote) {
            return;
        }
        self.claim_if_certified().await;
    }

    async fn claim_if_certified(&mut self) {
        let Some(votes) = self.claim.as_ref().and_then(|c| c.tally.certificate()) else {
            return;
        };
        let Some(claim) = self.claim.take() else {
            return;
        };
        let Some(record) = self.record() else {
            return;
        };
        // The certificate is for exactly this parent and epoch; a changed log means a new claim.
        if record.tip != claim.request.parent
            || claim_epoch(&record, &self.me()) != claim.request.epoch
        {
            return;
        }
        let _ = self.claim_failover(&record, votes).await;
    }

    /// Asks every voter for a vote on a failover claim over the canonical tip (C1 §5.8), voting
    /// itself when it is a voter. Re-asks on `stagger_ms × 2^attempt`; after the last attempt it
    /// waits a full window.
    async fn request_votes(&mut self, record: &PlacementRecord, quorum: &Quorum) {
        let now = self.now();
        let me = self.me();
        let request = ClaimRequest {
            log_id: self.log_id,
            epoch: claim_epoch(record, &me),
            parent: record.tip,
            manual: false,
        };
        let same = self.claim.as_ref().is_some_and(|c| c.request == request);
        if same && self.claim.as_ref().is_some_and(|c| now < c.retry_at_ms) {
            return;
        }
        let view = self.inner.membership.view();
        let policy = view.policy();
        let attempt = self
            .claim
            .as_ref()
            .filter(|_| same)
            .map_or(0, |c| c.attempt + 1);
        let (attempt, retry_at_ms) = match claim_retry_at(policy, attempt, now) {
            Some(at) => (attempt, at),
            None => (0, now.saturating_add(policy.after_ms)),
        };
        // Votes already in stay valid for the same claim.
        let tally = match self.claim.take() {
            Some(claim) if same => claim.tally,
            _ => Tally::new(request, quorum.clone()),
        };
        self.claim = Some(PendingClaim {
            request,
            tally,
            attempt,
            retry_at_ms,
        });
        let message = PlaceMessage::ClaimRequest {
            log_id: request.log_id,
            epoch: request.epoch,
            parent: request.parent,
            reason: Reason::Failover,
        };
        for voter in &quorum.voters {
            if *voter == me {
                if let Some(PlaceMessage::ClaimVote { vote }) = self.vote(&request)
                    && let Some(claim) = &mut self.claim
                {
                    claim.tally.add(vote);
                }
            } else {
                self.inner.send_place(*voter, &message);
            }
        }
        self.claim_if_certified().await;
    }

    fn on_fenced(&mut self, from: core_proto::NodeId, report: core_placement::FencedReport) {
        if report.epoch.claimant != from {
            return;
        }
        let view = self.inner.membership.view();
        let authorized =
            view.has_capability(&self.me(), Capability::NODE_EXECUTE) && view.is_member(&from);
        if self.holder.is_none() || !authorized {
            self.pending_fences.finish(report);
            return;
        }
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let context = pending_fences::Recording {
            log: &log,
            key: &self.inner.key,
            sender: from,
            ts_ms: self.inner.clock.wall_ms(),
        };
        let inner = &self.inner;
        if let Ok(entries) = self.pending_fences.record_with(&context, report, |run| {
            inner.write_as_executor(|txn| run(txn))
        }) && !entries.is_empty()
        {
            self.inner.publish(self.log_id, &entries);
            // A signed divergence joins the holder's session tree.
            self.inner.copy_placement(self.log_id);
        }
    }

    /// The signed seal is the commit point, even if its writer died before sending
    /// the control message. Verify the canonical tip and the exact checkpoint it extends.
    fn sealed_checkpoint(&self, record: &PlacementRecord) -> Option<Pos> {
        let TargetRecovery::WriteOpen {
            epoch,
            prior_epoch,
            seal,
        } = recover_target(record, &self.me())
        else {
            return None;
        };
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        self.inner
            .store
            .read(|txn| -> Result<_, NodeError> {
                if PlacementRecord::derive(&log, txn)?.as_ref() != Some(record) {
                    return Ok(None);
                }
                let Some(entry) = txn.entry(&seal.hash)? else {
                    return Ok(None);
                };
                let Ok(Some(Payload::EpochSeal(value))) = fenced_projection::payload(txn, &entry)
                else {
                    return Ok(None);
                };
                let checkpoint = value.checkpoint;
                let linked = value.next_epoch == Some(epoch)
                    && entry.log_id == self.log_id
                    && entry.epoch == prior_epoch
                    && entry.seq == seal.seq
                    && entry.prev == checkpoint.hash
                    && checkpoint.seq.checked_add(1) == Some(seal.seq);
                Ok(linked.then_some(checkpoint))
            })
            .ok()
            .flatten()
    }

    // ----- the move, source side -----

    async fn start_move(
        &mut self,
        target: core_proto::NodeId,
        options: MoveOptions,
        reply: Reply<Epoch>,
    ) {
        if self.source.is_some() || self.holder.is_none() {
            let _ = reply.send(Err(NodeError::Refused("not_holder_or_busy".into())));
            return;
        }
        let Some(record) = self.record() else {
            let _ = reply.send(Err(NodeError::Refused("no placement".into())));
            return;
        };
        let view = self.inner.membership.view();
        if let Err(refusal) = check_request(&record, &view, &self.me(), &target) {
            let _ = reply.send(Err(NodeError::Refused(format!("{refusal:?}"))));
            return;
        }
        let (machine, actions) = MoveSource::start(
            &record,
            target,
            core_log::allowlist::STORE_FORMAT,
            self.inner.parity.clone(),
            options,
            self.now(),
        );
        self.inner.note_move(target, self.log_id);
        self.source = Some(SourceMove {
            machine,
            refusal_detail: Vec::new(),
            target,
            reply: Some(reply),
        });
        let mut events = VecDeque::new();
        for action in actions {
            if let Some(event) = self.perform_source(action).await {
                events.push_back(event);
            }
        }
        while let Some(event) = events.pop_front() {
            self.drive_source(event).await;
        }
    }

    /// A later failover ends the source's work too. Only a signed move open over
    /// this seal proves that the requested transfer ever happened.
    async fn advance_source(&mut self, record: &PlacementRecord) {
        let Some(source) = &self.source else {
            return;
        };
        let prepare = source.machine.prepare();
        let event = match *source.machine.phase() {
            SourcePhase::Sealing { checkpoint } => {
                // An error left the seal outcome uncertain. Never infer a rollback from a timeout.
                let judge = self.inner.judge();
                let log = AgentLog::new(self.log_id, &judge);
                self.inner
                    .store
                    .read(|txn| move_seal::reconcile(txn, &log, prepare, checkpoint))
                    .ok()
                    .flatten()
            }
            SourcePhase::Committed { seal, .. }
                if record.epoch >= prepare.proposed || record.max_n_seen > prepare.proposed.n =>
            {
                let judge = self.inner.judge();
                let log = AgentLog::new(self.log_id, &judge);
                self.inner
                    .store
                    .read(|txn| move_seal::completion(txn, &log, prepare, seal))
                    .ok()
            }
            _ => None,
        };
        if let Some(event) = event {
            self.drive_source(event).await;
        }
    }

    async fn drive_source(&mut self, event: SourceEvent) {
        let mut events = VecDeque::from([event]);
        while let Some(event) = events.pop_front() {
            let now = self.now();
            let Some(source) = &mut self.source else {
                return;
            };
            let actions = source.machine.handle(&event, now);
            for action in actions {
                self.note_gate(&action);
                if let Some(next) = self.perform_source(action).await {
                    events.push_back(next);
                }
            }
            self.finish_source_if_done(&event).await;
        }
    }

    /// The gate reads `moving` from `GateMoving` until `GateReopen` or the move's end (node-v1
    /// N-14a); it is set before the runtime host is asked to quiesce.
    fn note_gate(&self, action: &SourceAction) {
        match action {
            SourceAction::GateMoving => self.inner.set_moving(self.log_id, true),
            SourceAction::GateReopen => self.inner.set_moving(self.log_id, false),
            _ => {}
        }
    }

    async fn finish_source_if_done(&mut self, event: &SourceEvent) {
        let Some(source) = &self.source else {
            return;
        };
        let outcome = match source.machine.phase() {
            SourcePhase::Done => move_seal::outcome(event, source.machine.prepare().proposed),
            SourcePhase::Aborted(reason) => Err(NodeError::MoveAborted {
                reason: reason.code().to_owned(),
                detail: source.refusal_detail.clone(),
            }),
            _ => return,
        };
        let Some(mut source) = self.source.take() else {
            return;
        };
        self.inner.end_move(&source.target);
        self.inner.set_moving(self.log_id, false);
        if source.machine.committed() {
            self.stop_holding().await;
        }
        if let Some(reply) = source.reply.take() {
            let _ = reply.send(outcome);
        }
    }

    /// The machine owns the deadline. A host can report Busy immediately or use the entire
    /// remaining interval. An early refusal is retried only on a later actor tick.
    async fn poll_quiesce(&mut self) -> Option<SourceEvent> {
        let SourcePhase::Quiescing {
            deadline_ms: Some(deadline),
        } = *self.source.as_ref()?.machine.phase()
        else {
            return None;
        };
        let timeout = Duration::from_millis(deadline.saturating_sub(self.now()));
        let agent = self.agent.as_ref()?;
        let host = &self.inner.host;
        let me = self.me();
        let membership = &self.inner.membership;
        let mut changes = membership.subscribe();
        let drain = async {
            !timeout.is_zero()
                && matches!(host.quiesce(agent, timeout).await, Ok(Quiesce::Idle))
                && membership
                    .view()
                    .has_capability(&me, Capability::NODE_EXECUTE)
                && host.checkpoint(agent).await.is_ok()
        };
        // The outer actor loop cannot poll its watch here. Check the current view first,
        // keep the same drain alive across unrelated updates, and drop it before fencing.
        let result = tokio::select! {
            biased;
            _ = changes.wait_for(|view| !view.has_capability(&me, Capability::NODE_EXECUTE)) => None,
            idle = tokio::time::timeout(timeout, drain) => Some(idle),
        };
        let Some(idle) = result.filter(|_| self.require_execution().is_ok()) else {
            self.abort_and_stop().await;
            return Some(SourceEvent::HigherEpochSeen);
        };
        if self.now() >= deadline {
            return Some(SourceEvent::Tick);
        }
        matches!(idle, Ok(true)).then_some(SourceEvent::TurnIdle)
    }

    fn write_move_seal(&self, checkpoint: Pos) -> Option<SourceEvent> {
        let prepare = self.source.as_ref()?.machine.prepare();
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let ts = self.inner.clock.wall_ms();
        // A failed transaction leaves Sealing in place until a fresh record proves its outcome.
        let entry = self
            .inner
            .write_as_executor(|txn| {
                move_seal::append(
                    txn,
                    &log,
                    move_seal::SealRequest {
                        key: &self.inner.key,
                        prepare,
                        checkpoint,
                        ts,
                    },
                    |record| {
                        // A signed grant may change while the target verifies the checkpoint.
                        check_request(
                            record,
                            &self.inner.membership.view(),
                            &self.me(),
                            &prepare.proposed.claimant,
                        )
                        .is_ok()
                    },
                )
            })
            .ok()?;
        let Some(entry) = entry else {
            return Some(SourceEvent::CheckpointFailed);
        };
        self.inner
            .publish(self.log_id, std::slice::from_ref(&entry));
        Some(SourceEvent::SealWritten(Pos {
            seq: entry.header().seq,
            hash: entry.hash(),
        }))
    }

    async fn perform_source(&mut self, action: SourceAction) -> Option<SourceEvent> {
        let target = self.source.as_ref()?.target;
        match action {
            SourceAction::SendPrepare(prepare) => {
                self.inner.send_place(
                    target,
                    &PlaceMessage::Prepare {
                        log_id: prepare.log_id,
                        from: prepare.from,
                        proposed: prepare.proposed,
                        store_format: prepare.store_format,
                        runtime_parity: prepare.runtime_parity,
                    },
                );
                None
            }
            SourceAction::GateMoving => self.poll_quiesce().await,
            SourceAction::GateReopen | SourceAction::TopUp => None,
            SourceAction::StopTurn => {
                let agent = self.agent.clone()?;
                let _ = self.inner.host.abort_turn(&agent).await;
                if self.require_execution().is_err() {
                    // Revoked while stopping at the deadline. The abort has already run.
                    self.stop_holding().await;
                    return Some(SourceEvent::HigherEpochSeen);
                }
                // The confirmation that the stopped turn is gone (RH-7c): without it, no checkpoint.
                match self.inner.host.checkpoint(&agent).await {
                    Ok(()) => Some(SourceEvent::TurnIdle),
                    Err(_) => Some(SourceEvent::CheckpointFailed),
                }
            }
            SourceAction::WriteCheckpoint => match self.move_checkpoint().await {
                Ok(pos) => Some(SourceEvent::CheckpointWritten(pos)),
                Err(_) => Some(SourceEvent::CheckpointFailed),
            },
            SourceAction::WriteSeal { checkpoint, .. } => self.write_move_seal(checkpoint),
            SourceAction::SendCommit { seal } => {
                let stored = self.inner.store.read(|txn| txn.entry(&seal.hash)).ok()??;
                let entry = SignedEntry::from_stored(&stored).ok()?;
                self.inner.send_place(
                    target,
                    &PlaceMessage::Commit {
                        seal: entry.to_bytes(),
                    },
                );
                None
            }
            SourceAction::SendAbort(reason) => {
                self.inner.send_place(
                    target,
                    &PlaceMessage::Abort {
                        reason: reason.code().to_owned(),
                    },
                );
                None
            }
        }
    }

    // ----- the move, target side -----

    fn on_prepare(&mut self, from: core_proto::NodeId, prepare: Prepare) {
        if prepare.from.claimant != from {
            return;
        }
        let record = self.record();
        let Ok(facts) = self.target_facts(record.as_ref().map(|r| r.tip)) else {
            self.inner.send_place(
                from,
                &PlaceMessage::Abort {
                    reason: "target_unavailable".into(),
                },
            );
            return;
        };
        let view = self.inner.membership.view();
        let checked = check_prepare(&prepare, &view, &self.me(), &facts)
            .and_then(|complete| self.prepare_receiver(prepare, record.as_ref(), complete));
        match checked {
            Ok(complete) => self
                .inner
                .send_place(from, &PlaceMessage::Prepared { complete }),
            Err(refusal) => {
                self.inner.send_place(
                    from,
                    &PlaceMessage::Refused {
                        reason: refusal.code().to_owned(),
                        detail: refusal.detail(),
                    },
                );
            }
        }
    }

    fn prepare_receiver(
        &mut self,
        prepare: Prepare,
        record: Option<&PlacementRecord>,
        complete: Pos,
    ) -> Result<Pos, PrepareRefusal> {
        if !record.is_some_and(|r| {
            r.epoch == prepare.from
                && r.may_append(&prepare.from.claimant)
                && r.max_n_seen.checked_add(1) == Some(prepare.proposed.n)
        }) {
            return Err(PrepareRefusal::BadEpoch);
        }
        // A repeated prepare must not rewind verification or replace its staging.
        if let Some(target) = &self.target {
            return (target.source == prepare.from && target.proposed == prepare.proposed)
                .then_some(target.complete)
                .ok_or(PrepareRefusal::BadEpoch);
        }
        self.inner.note_move(prepare.from.claimant, self.log_id);
        self.target = Some(TargetMove {
            source: prepare.from,
            proposed: prepare.proposed,
            machine: MoveTarget::new(prepare, self.now()),
            complete,
            staging: self.staging_dir(),
            materialized: None,
            mismatch: None,
        });
        Ok(complete)
    }

    fn target_facts(&self, replica: Option<Pos>) -> Result<TargetFacts, NodeError> {
        let line = self.inner.canonical(self.log_id, None)?;
        let mut fold = core_log::fold::StateFold::new();
        let mut latest: Option<Checkpoint> = None;
        for (_, payload) in &line {
            fold.apply(payload)
                .map_err(core_projection::ProjectionError::from)?;
            if let Payload::Checkpoint(checkpoint) = payload {
                latest = Some(checkpoint.clone());
            }
        }
        let manifest = fold.manifest();
        let path_conflicts = core_projection::materialize::conflicts(
            &self.inner.config.backend_dir,
            manifest.iter().map(|entry| entry.path.as_str()),
        )?;
        let mut profiles = std::collections::BTreeSet::new();
        for entry in manifest {
            let is_record =
                entry.path.starts_with("agents/") || entry.path.ends_with("/conversation.json");
            if !is_record {
                continue;
            }
            if let Some(model) = fold
                .file(&entry.path)
                .and_then(|b| serde_json::from_slice::<serde_json::Value>(b).ok())
                .and_then(|v| v.get("model").and_then(|m| m.as_str()).map(str::to_owned))
                && model.starts_with("profile/")
            {
                profiles.insert(model);
            }
        }
        let bindings = self.inner.store.bindings();
        let missing_profiles = profiles
            .into_iter()
            .filter(|p| {
                bindings
                    .binding(&BindingKey::ModelProfile(p.clone()))
                    .ok()
                    .flatten()
                    .is_none()
            })
            .collect();
        Ok(TargetFacts {
            path_conflicts,
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: self.inner.parity.clone(),
            missing_profiles,
            h1_violations: latest.map(|c| c.h1_violations).unwrap_or_default(),
            replica,
        })
    }

    /// A prepared stage belongs to one source, proposed epoch and verified checkpoint.
    /// A canonical seal that overtook a stale preparation recovers from the log instead.
    async fn advance_target(&mut self, record: &PlacementRecord) {
        if let Some(target) = &self.target {
            if record.epoch == target.source && record.may_append(&target.source.claimant) {
                let seq = match target.machine.phase() {
                    TargetPhase::AwaitingCheckpoint { .. } => target.complete.seq,
                    TargetPhase::AwaitingCommit { checkpoint } => checkpoint.seq,
                    _ => return,
                };
                if let Some(checkpoint) = self.tip_checkpoint(record, seq) {
                    self.drive_target(TargetEvent::CheckpointComplete(checkpoint))
                        .await;
                }
                return;
            }
            if record.epoch == target.source
                && record.state == core_store::PlacementState::SealedTo(target.proposed)
                && let TargetPhase::AwaitingCommit { checkpoint } = target.machine.phase()
                && self.sealed_checkpoint(record) == Some(*checkpoint)
            {
                self.drive_target(TargetEvent::Commit {
                    seal: record.tip,
                    checkpoint: *checkpoint,
                })
                .await;
                return;
            }
            self.inner.end_move(&target.source.claimant);
            self.target = None;
        }
        if self.probe.is_none() {
            self.open_if_sealed_to_me(record, None).await;
        }
    }

    /// The tip, when it is a checkpoint of the current epoch stored with its payload, after `seq`.
    fn tip_checkpoint(&self, record: &PlacementRecord, seq: u64) -> Option<Pos> {
        let tip_is_checkpoint = self
            .inner
            .store
            .read(|txn| txn.entry(&record.tip.hash))
            .ok()
            .flatten()
            .is_some_and(|e| {
                e.kind == kind::CHECKPOINT
                    && e.payload_state == PayloadState::Stored
                    && e.epoch == record.epoch
            });
        (tip_is_checkpoint && record.tip.seq > seq).then_some(record.tip)
    }

    async fn drive_target(&mut self, event: TargetEvent) {
        let mut events = VecDeque::from([event]);
        while let Some(event) = events.pop_front() {
            let now = self.now();
            let Some(target) = &mut self.target else {
                return;
            };
            let actions = target.machine.handle(&event, now);
            for action in actions {
                if let Some(next) = self.perform_target(action).await {
                    events.push_back(next);
                }
            }
        }
        if let Some(target) = &self.target
            && matches!(
                target.machine.phase(),
                TargetPhase::Opened | TargetPhase::Aborted(_)
            )
        {
            let source = target.source.claimant;
            self.target = None;
            self.inner.end_move(&source);
        }
        // A commit that arrived before verify finished is acted on now.
        if self.target.is_some()
            && let Some(record) = self.record()
        {
            Box::pin(self.advance_target(&record)).await;
        }
    }

    async fn perform_target(&mut self, action: TargetAction) -> Option<TargetEvent> {
        let source = self.target.as_ref()?.source.claimant;
        match action {
            TargetAction::Materialize { checkpoint } => Some(
                self.materialize_staging(checkpoint)
                    .await
                    .unwrap_or(TargetEvent::Materialized { matches: false }),
            ),
            TargetAction::SendVerified(checkpoint) => {
                self.inner
                    .send_place(source, &PlaceMessage::Verified { checkpoint });
                None
            }
            TargetAction::SendVerifyFailed => {
                self.send_verify_failed(source);
                None
            }
            TargetAction::WriteOpen { prior_epoch, seal } => {
                Some(self.write_move_open(prior_epoch, seal))
            }
            TargetAction::TakeOver => {
                self.install_verified_target().await;
                None
            }
            TargetAction::DiscardStaging => {
                if let Some(target) = &self.target {
                    target_projection::discard_stage(
                        &self.inner.backend_jobs,
                        target.staging.clone(),
                    )
                    .await;
                }
                None
            }
            TargetAction::SendAbort(reason) => {
                self.inner.send_place(
                    source,
                    &PlaceMessage::Abort {
                        reason: reason.code().to_owned(),
                    },
                );
                None
            }
        }
    }

    fn send_verify_failed(&self, source: core_proto::NodeId) {
        let mismatch = self
            .target
            .as_ref()
            .and_then(|t| t.mismatch.clone())
            .unwrap_or_default();
        self.inner.send_place(
            source,
            &PlaceMessage::VerifyFailed {
                diffs: mismatch.diffs,
                refs_mismatch: mismatch.refs_mismatch,
            },
        );
    }

    fn write_move_open(&self, prior_epoch: Epoch, seal: Pos) -> TargetEvent {
        let open = EpochOpen {
            agent_id: None,
            reason: Reason::Move,
            prior_epoch: Some(prior_epoch),
            votes: Vec::new(),
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: Some(self.inner.parity.clone()),
            prior_head_seen: None,
            uncertain: Vec::new(),
        };
        match install_intent::claim(&self.inner, self.log_id, &open, seal) {
            Ok(()) => TargetEvent::OpenWritten,
            Err(error) => TargetEvent::PeerAborted(error.to_string()),
        }
    }

    async fn install_verified_target(&mut self) {
        let Some(checked) = self
            .target
            .as_mut()
            .and_then(|target| target.materialized.take())
        else {
            return;
        };
        // A missing payload resumes through LogChanged. Any other failure leaves the
        // claimed open pending, and staged sources may already have moved, so a retry
        // rematerializes the line.
        if self.install_pending(Some(checked), None).await.is_err() && !self.awaiting_install_blob {
            self.pending_install = true;
        }
    }

    /// Retries a failed takeover install while the record still names this node's open epoch
    /// and the claim's install marker is still unfinished.
    async fn retry_install(&mut self) {
        let Some(record) = self.record() else {
            return;
        };
        if !owes_install(&record, &self.me()) {
            self.pending_install = false;
            return;
        }
        match install_intent::pending(self.inner.store.as_ref(), self.log_id) {
            Ok(true) => {}
            Ok(false) => {
                self.pending_install = false;
                return;
            }
            Err(_) => return,
        }
        if self.install_pending(None, None).await.is_ok() {
            self.pending_install = false;
        }
    }

    /// Materializes the canonical line through its checkpoint while the actor awaits the result.
    async fn materialize_staging(&mut self, checkpoint: Pos) -> Result<TargetEvent, NodeError> {
        let target = self.target.as_ref().ok_or(NodeError::Stopped)?;
        let staging = target.staging.clone();
        let reversible = !matches!(target.machine.phase(), TargetPhase::Rematerializing { .. });
        let inner = Arc::clone(&self.inner);
        let log_id = self.log_id;
        let pre_seal = reversible.then(|| self.subagents.clone());
        let checked = self
            .inner
            .backend_jobs
            .spawn(move || {
                target_projection::stage_checkpoint(
                    &inner,
                    log_id,
                    &staging,
                    checkpoint,
                    pre_seal.as_deref(),
                )
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        let Some(checked) = checked else {
            return Ok(TargetEvent::Materialized { matches: false });
        };
        let target = self.target.as_mut().ok_or(NodeError::Stopped)?;
        // A seal is irrevocable. Only verification of a still-pending move can refuse.
        if reversible && let Some(refusal) = checked.refusal {
            self.inner.send_place(
                target.source.claimant,
                &PlaceMessage::Refused {
                    reason: refusal.code().to_owned(),
                    detail: refusal.detail(),
                },
            );
            return Ok(TargetEvent::PeerAborted(refusal.code().to_owned()));
        }
        target.materialized = Some(checked.materialized);
        let matches = checked.mismatch.is_none();
        target.mismatch = checked.mismatch;
        Ok(TargetEvent::Materialized { matches })
    }

    // ----- ticks: deadlines, failover, periodic checkpoints -----

    async fn tick_moves(&mut self) {
        // A failed read may have hidden the only LogChanged that carried the target's open.
        // Check again at the existing resend cadence, without scanning every tick.
        let reconcile = self
            .source
            .as_ref()
            .is_some_and(|source| match source.machine.phase() {
                SourcePhase::Sealing { .. } => true,
                SourcePhase::Committed { resend_at_ms, .. } => self.now() >= *resend_at_ms,
                _ => false,
            });
        if reconcile && let Some(record) = self.record() {
            self.advance_source(&record).await;
        }
        if let Some(source) = &self.source {
            // Even an expired drain checks execution before the machine can reopen the gate.
            let event = if matches!(source.machine.phase(), SourcePhase::Quiescing { .. }) {
                self.poll_quiesce().await
            } else {
                Some(SourceEvent::Tick)
            };
            if let Some(event) = event {
                self.drive_source(event).await;
            }
        }
        if self.target.is_some() {
            self.drive_target(TargetEvent::Tick).await;
        }
    }

    async fn on_tick(&mut self) {
        self.tick_moves().await;
        // A failed store commit need not produce another LogChanged. Recheck one
        // due report through the normal authorization path, outside a move.
        if self.source.is_none()
            && let Some(report) = self.pending_fences.retry_due(tokio::time::Instant::now())
        {
            self.on_fenced(report.epoch.claimant, report);
        }
        if let Some(holder) = &self.holder
            && holder.checkpoint_due_ms.is_some_and(|t| t <= self.now())
        {
            let _ = self.write_checkpoint();
        }
        if self.probe.is_some() {
            self.advance_probe().await;
        } else if self.holder.is_none() && self.target.is_none() {
            if self.pending_install {
                self.retry_install().await;
            } else {
                self.consider_failover().await;
            }
        }
    }

    async fn consider_failover(&mut self) {
        let Some(record) = self.record() else {
            return;
        };
        let watched = match record.state {
            core_store::PlacementState::Active => record.epoch.claimant,
            core_store::PlacementState::SealedTo(next) => next.claimant,
            _ => return,
        };
        let view = self.inner.membership.view();
        let mut facts = PeerFacts {
            classes: self.inner.config.peer_classes.clone(),
            complete_seq: BTreeMap::new(),
        };
        facts.classes.insert(self.me(), self.inner.config.class);
        let line = self.inner.canonical(self.log_id, None).unwrap_or_default();
        let latest_checkpoint = line.iter().rev().find_map(|(_, p)| match p {
            Payload::Checkpoint(c) => Some(c.runtime_parity.as_str()),
            _ => None,
        });
        let parity_matches =
            parity::matches_latest_checkpoint(latest_checkpoint, &self.inner.parity);
        let input = FailoverInput {
            view: &view,
            placement: &record,
            me: self.me(),
            facts: &facts,
            liveness: Liveness {
                last_heard_ms: self.inner.last_heard(&watched).unwrap_or(self.started_ms),
                last_dial_failure_ms: self.inner.last_dial_failure(&watched),
                peer_heard_ms: None,
            },
            runtime_parity_matches: parity_matches,
            now_ms: self.now(),
        };
        if let FailoverDecision::Claim { .. } = evaluate(&input) {
            match &view.policy().quorum {
                None => {
                    let _ = self.claim_failover(&record, Vec::new()).await;
                }
                Some(quorum) => self.request_votes(&record, quorum).await,
            }
        } else {
            // The holder came back, the log moved on, or this node is no longer due.
            self.claim = None;
        }
    }

    /// Claims by failover over the canonical tip (with the quorum certificate when the policy has
    /// one), then materializes and takes over.
    async fn claim_failover(
        &mut self,
        record: &PlacementRecord,
        votes: Vec<core_proto::bcbor::Value>,
    ) -> Result<(), NodeError> {
        let open = EpochOpen {
            votes,
            ..self.open_over(record, Reason::Failover)
        };
        self.claim_and_install(record, &open).await
    }

    /// The claim a user asked for (placement-v1 P-45), checked against membership first so the
    /// node never writes a claim every replica would refuse.
    async fn take_over(&mut self) -> Result<TakenOver, NodeError> {
        let record = self
            .record()
            .ok_or_else(|| NodeError::Refused("unknown_agent".into()))?;
        let view = self.inner.membership.view();
        check_takeover(&record, &view, &self.me())
            .map_err(|refusal| NodeError::Refused(refusal.code().into()))?;
        if self.owns_placement_work() {
            return Err(NodeError::Refused("busy".into()));
        }
        let line = self.inner.canonical(self.log_id, None)?;
        let uncertain = uncertain_actions(&line);
        let open = EpochOpen {
            uncertain: uncertain.clone(),
            ..self.open_over(&record, Reason::Takeover)
        };
        self.claim_and_install(&record, &open).await?;
        let epoch = self
            .record()
            .map_or_else(|| claim_epoch(&record, &self.me()), |opened| opened.epoch);
        Ok(TakenOver { epoch, uncertain })
    }

    /// Whether a hold, a move, a vote round, a startup probe or an unfinished install is in
    /// progress: any of them owns the actor's placement state, so a takeover must wait.
    fn owns_placement_work(&self) -> bool {
        let moving = self.source.is_some() || self.target.is_some();
        let starting = self.probe.is_some() || self.pending_install;
        let holding = self.holder.is_some() || self.claim.is_some();
        moving || starting || holding
    }

    /// An `epoch_open` over `record`'s canonical tip with no votes and no uncertain actions.
    fn open_over(&self, record: &PlacementRecord, reason: Reason) -> EpochOpen {
        EpochOpen {
            agent_id: None,
            reason,
            prior_epoch: Some(record.epoch),
            votes: Vec::new(),
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: Some(self.inner.parity.clone()),
            prior_head_seen: Some(record.tip),
            uncertain: Vec::new(),
        }
    }

    async fn claim_and_install(
        &mut self,
        record: &PlacementRecord,
        open: &EpochOpen,
    ) -> Result<(), NodeError> {
        install_intent::claim(&self.inner, self.log_id, open, record.tip)?;
        self.install_pending(None, None).await
    }

    /// Start only after the claimed backend is installed, verified and marked complete.
    async fn install_pending(
        &mut self,
        prepared: Option<Materialized>,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        // A live move can reach installation without a restart probe. Capture any
        // inventory that arrives during the install, attach or failed detach.
        self.inner.startup.watch(self.log_id, self.now());
        // A live takeover can overtake a parked retry for an earlier epoch.
        // Keep its inventory bounds, but retire the old retry before any install
        // or attach. It must never restart the new writer after a failed detach.
        let superseded = self.probe.take().map(|mut old| {
            old.retry = None;
            old
        });
        let result = self
            .install_and_start(prepared, probe.or(superseded.as_ref()))
            .await;
        self.end_watch_unless_retrying();
        result
    }

    fn end_watch_unless_retrying(&self) {
        if self.probe.is_none() && !self.awaiting_install_blob {
            self.inner.startup.done(self.log_id);
        }
    }

    async fn install_and_start(
        &mut self,
        prepared: Option<Materialized>,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        let staging = self.staging_dir();
        let inner = Arc::clone(&self.inner);
        let log_id = self.log_id;
        self.awaiting_install_blob = false;
        let subagents = self.subagents.clone();
        let installed = self
            .inner
            .backend_jobs
            .spawn(move || {
                target_projection::install_pending(&inner, log_id, &staging, prepared, &subagents)
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        if !installed {
            self.awaiting_install_blob = true;
            return Err(NodeError::Refused("install awaiting payload".into()));
        }
        self.start_installed(probe).await
    }

    /// A host failure after the install transaction must not require restarting the whole node.
    /// A failed detach leaves the runtime's ownership uncertain, so never retry it automatically.
    async fn start_installed(&mut self, probe: Option<&Probe>) -> Result<(), NodeError> {
        let record = self
            .record()
            .ok_or_else(|| NodeError::Refused("no placement".into()))?;
        let result = self.become_holder(probe).await.map(|_| ());
        if matches!(result, Err(NodeError::Runtime(_))) {
            self.detach_for_retry(&record.agent_id, record.epoch, probe)
                .await;
        }
        result
    }

    async fn detach_for_retry(&mut self, agent: &AgentId, epoch: Epoch, probe: Option<&Probe>) {
        if matches!(
            self.inner.host.stop(agent).await,
            Ok(()) | Err(crate::host::RuntimeError::NotRunning)
        ) {
            self.retry_start(epoch, probe);
        }
    }

    fn retry_start(&mut self, epoch: Epoch, probe: Option<&Probe>) {
        let delays = probe
            .and_then(|p| p.retry)
            .map_or(START_DELAYS_MS, |retry| retry.remaining);
        if let Some((&delay, remaining)) = delays.split_first()
            && self.require_start_authority(epoch, probe).is_ok()
        {
            self.probe_with_retry(Some(StartRetry {
                epoch,
                due_ms: self.now().saturating_add(delay),
                remaining,
            }));
        }
    }

    // ----- restart: the crash table and the startup probe -----

    /// After a restart, from the log alone (C1 §5.5 crash table): a source that sealed keeps
    /// resending `commit` and never writes again; a holder of record, or a target whose seal has
    /// no open yet, first runs the startup probe; anything else discards stale staging and waits
    /// for replication.
    async fn resume(&mut self) {
        let Some(record) = self.record() else {
            return;
        };
        let me = self.me();
        match recover_source(&record, &me) {
            SourceRecovery::ResendCommit { to, seal } => {
                self.resend_commit(&record, to, seal).await;
            }
            SourceRecovery::ResumeAfterStartupCheck => self.start_probe(),
            SourceRecovery::NotHolder => match recover_target(&record, &me) {
                TargetRecovery::WriteOpen { .. } | TargetRecovery::ResumeAfterStartupCheck => {
                    self.start_probe();
                }
                TargetRecovery::Nothing => {
                    target_projection::discard_stage(&self.inner.backend_jobs, self.staging_dir())
                        .await;
                }
            },
        }
    }

    fn staging_dir(&self) -> PathBuf {
        self.inner
            .config
            .data_dir
            .join("staging")
            .join(hex::encode(self.log_id.as_bytes()))
    }

    /// A source restarted after its seal: committed, resending `commit` to the target until its
    /// `epoch_open` (or any higher epoch) is seen.
    async fn resend_commit(&mut self, record: &PlacementRecord, to: Epoch, seal: Pos) {
        let (machine, actions) = MoveSource::resume_committed(
            record,
            to,
            seal,
            core_log::allowlist::STORE_FORMAT,
            self.inner.parity.clone(),
            self.now(),
        );
        self.inner.note_move(to.claimant, self.log_id);
        self.source = Some(SourceMove {
            machine,
            refusal_detail: Vec::new(),
            target: to.claimant,
            reply: None,
        });
        for action in actions {
            let _ = self.perform_source(action).await;
        }
    }

    fn start_probe(&mut self) {
        self.probe_with_retry(None);
    }

    fn probe_with_retry(&mut self, retry: Option<StartRetry>) {
        let now = self.now();
        let started_ms = self.inner.startup.watch(self.log_id, now);
        let window = u64::try_from(self.inner.config.startup_probe.as_millis()).unwrap_or(u64::MAX);
        self.probe = Some(Probe {
            started_ms,
            deadline_ms: now.saturating_add(window),
            retry,
        });
    }

    /// A stream proves liveness immediately, but a returning writer also needs to know
    /// whether the peer has already recorded a successor. Never time out past that evidence.
    fn probe_outcome(&self, probe: &Probe) -> Option<(StartupProbe, u64)> {
        let view = self.inner.membership.view();
        let policy = view.policy();
        let me = self.me();
        let now = self.now();
        let mut evidence = self.inner.startup.evidence(
            self.log_id,
            &view,
            probe.started_ms,
            probe.retry.is_some(),
        )?;
        let answered = if policy.quorum.is_some() {
            // A heartbeat can refresh a voter that answered on a still-live
            // session. It cannot substitute for an authenticated inventory.
            for (peer, at) in &mut evidence.answers {
                if let Some(heard) = self.inner.last_heard(peer) {
                    *at = (*at).max(heard);
                }
            }
            (!self_fenced(policy, &me, &evidence.answers, now))
                .then_some(StartupProbe::MajorityAnswered)
        } else {
            evidence
                .answers
                .keys()
                .any(|node| *node != me && view.has_capability(node, Capability::STORE))
                .then_some(StartupProbe::PeerAnswered)
        };
        let outcome = answered.or((now >= probe.deadline_ms).then_some(StartupProbe::NoAnswer))?;
        if !evidence.targets.is_empty() {
            let local = self.inner.record(self.log_id).ok()??;
            for target in evidence.targets {
                if !target.covered(&local, |pos| {
                    self.inner
                        .store
                        .read(|txn| txn.entry(&pos.hash))
                        .is_ok_and(|entry| {
                            entry.is_some_and(|row| {
                                row.log_id == self.log_id
                                    && row.epoch == local.epoch
                                    && row.seq == pos.seq
                            })
                        })
                }) {
                    return None;
                }
            }
        }
        Some((outcome, evidence.revision))
    }

    /// A blocked attachment can outlive its voter majority or a peer's new inventory.
    fn still_admitted(&self, probe: &Probe) -> bool {
        self.probe_outcome(probe)
            .is_some_and(|(outcome, revision)| {
                may_resume(self.inner.membership.view().policy(), outcome)
                    && self.inner.startup.current(self.log_id, revision)
            })
    }

    /// After the probe allows resuming (P-44), act on the log as it is now:
    /// resume holding, or open the epoch a seal names for this node. A peer that revealed a higher
    /// epoch has fenced this node through the log by then. Without an outcome that allows it, the
    /// node keeps waiting for answers.
    async fn advance_probe(&mut self) {
        let Some(probe) = &self.probe else {
            return;
        };
        let retry = probe.retry;
        if retry.is_some_and(|retry| self.now() < retry.due_ms) {
            return;
        }
        let Some((outcome, revision)) = self.probe_outcome(probe) else {
            return;
        };
        if !may_resume(self.inner.membership.view().policy(), outcome) {
            return;
        }
        let Some(record) = self.record() else {
            return;
        };
        if !self.inner.startup.current(self.log_id, revision) {
            return;
        }
        if retry.is_some_and(|attempt| attempt.epoch != record.epoch) {
            self.probe = None;
            self.inner.startup.done(self.log_id);
            if record.may_append(&self.me())
                || matches!(
                    recover_target(&record, &self.me()),
                    TargetRecovery::WriteOpen { .. }
                )
            {
                self.start_probe();
            }
            return;
        }
        if record.may_append(&self.me()) {
            let marker = install_intent::pending(self.inner.store.as_ref(), self.log_id);
            let current = self.inner.startup.current(self.log_id, revision);
            let Some((approved, pending)) =
                Probe::take_for_resume(&mut self.probe, marker, current)
            else {
                return;
            };
            if pending {
                let _ = self.install_pending(None, Some(&approved)).await;
            } else {
                let _ = self.start_installed(Some(&approved)).await;
            }
        } else {
            let approved = self.probe.take();
            self.open_if_sealed_to_me(&record, approved.as_ref()).await;
        }
        self.end_watch_unless_retrying();
    }

    /// The target's crash-table row without a move in progress: a seal names this node's epoch
    /// and no open followed. Once the seal is stored with its payload, writes the `epoch_open` over
    /// it (the epoch and seq are fixed by the seal), materializes the line and takes over.
    async fn open_if_sealed_to_me(&mut self, record: &PlacementRecord, probe: Option<&Probe>) {
        if self.target.is_some() || self.holder.is_some() {
            return;
        }
        let TargetRecovery::WriteOpen {
            prior_epoch, seal, ..
        } = recover_target(record, &self.me())
        else {
            return;
        };
        if self.sealed_checkpoint(record).is_none() {
            return;
        }
        if matches!(
            self.write_move_open(prior_epoch, seal),
            TargetEvent::OpenWritten
        ) {
            let _ = self.install_pending(None, probe).await;
        }
    }
}

/// The epoch a claim over `record`'s canonical tip takes: `max_n_seen + 1`, above the sealed-to
/// epoch when the tip is a seal (as `AgentLog::claim` computes it), claimed by `me`.
fn claim_epoch(record: &PlacementRecord, me: &core_proto::NodeId) -> Epoch {
    let sealed_to = match record.state {
        core_store::PlacementState::SealedTo(next) => next.n,
        _ => 0,
    };
    Epoch {
        n: record.max_n_seen.max(sealed_to) + 1,
        claimant: *me,
    }
}

/// Whether this node's open epoch is still the record's active holder, so a failed takeover
/// install remains its own to finish.
fn owes_install(record: &PlacementRecord, me: &core_proto::NodeId) -> bool {
    matches!(record.state, core_store::PlacementState::Active) && record.epoch.claimant == *me
}

#[cfg(test)]
mod probe_tests {
    use super::{NodeError, Probe, StartRetry};
    use core_proto::{Epoch, NodeId};
    use core_store::StoreError;

    #[test]
    fn an_unreadable_marker_or_changed_inventory_preserves_the_probe_for_the_next_tick() {
        let epoch = Epoch::genesis(NodeId::from_bytes([1; 32]));
        let mut slot = Some(Probe {
            started_ms: 10,
            deadline_ms: 20,
            retry: Some(StartRetry {
                epoch,
                due_ms: 30,
                remaining: &[1000],
            }),
        });
        let error = NodeError::Store(StoreError::Backend("marker unavailable".into()));
        assert!(Probe::take_for_resume(&mut slot, Err(error), true).is_none());
        assert!(Probe::take_for_resume(&mut slot, Ok(false), false).is_none());
        let (approved, pending) =
            Probe::take_for_resume(&mut slot, Ok(true), true).expect("fresh inventory");
        assert!(pending);
        assert!(slot.is_none());
        assert_eq!((approved.started_ms, approved.deadline_ms), (10, 20));
        let retry = approved.retry.expect("same retry");
        assert_eq!(retry.epoch, epoch);
        assert_eq!(retry.due_ms, 30);
        assert_eq!(retry.remaining, &[1000]);
    }
}
