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

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use core_log::payload::{Reason, kind};
use core_log::{AgentLog, LogError, Pos, SignedEntry};
use core_membership::Capability;
use core_placement::fenced::report_if_fenced;
use core_placement::pipeline::{
    MoveOptions, MoveSource, MoveTarget, Prepare, SourceEvent, SourcePhase, TargetEvent,
};
use core_placement::voter::ClaimRequest;
use core_placement::{PlaceMessage, PlacementRecord};
use core_projection::exporter::StreamingExporter;

use core_projection::{BackendWatcher, Gitoxide, Materialized};
use core_proto::{AgentId, ConversationId, Epoch};
use core_store::{LogId, Store, StoreError, Txn};
use tokio::sync::{mpsc, oneshot};

use crate::node::{Inner, NodeError};

mod feed_history;
mod fenced_projection;
mod handle;
mod holder;
mod install_intent;
pub(crate) mod late;
mod move_seal;
mod pending_fences;
mod quorum;
mod restart;
mod source;
mod takeover;
mod target;
mod target_projection;

use quorum::PendingClaim;
use restart::Probe;
pub use takeover::TakenOver;

/// Checkpoint after this many entries (E4).
const CHECKPOINT_EVERY_ENTRIES: u64 = 500;
/// Or after this long with activity (E4).
const CHECKPOINT_EVERY_MS: u64 = 600_000;

type Reply<T> = oneshot::Sender<Result<T, NodeError>>;

/// What an actor is asked to do.
pub(crate) enum Command {
    #[cfg(feature = "testing")]
    RuntimeId(Reply<tokio::runtime::Id>),
    /// Create the log here (genesis) and become holder.
    Create { agent: AgentId, reply: Reply<Pos> },
    /// Export now; reply with the tip.
    Flush(Reply<Pos>),
    /// The backend watcher saw a burst.
    Changed(Arc<holder::Dirty>),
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

/// The handle of one agent's actor.
#[derive(Clone, Debug)]
pub struct AgentHandle {
    log_id: LogId,
    tx: mpsc::UnboundedSender<Command>,
}

pub(crate) fn closed_handle(log_id: LogId) -> AgentHandle {
    let (tx, rx) = mpsc::unbounded_channel();
    drop(rx);
    AgentHandle { log_id, tx }
}

/// Starts the actor of `log_id` on its node runtime.
pub(crate) fn spawn<S: Store + 'static>(inner: Arc<Inner<S>>, log_id: LogId) -> AgentHandle {
    let (tx, rx) = mpsc::unbounded_channel();
    let runtime = inner.runtime.clone();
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
        install_retry: restart::InstallRetry::default(),
        late_retry_ms: None,
        late_delay_ms: 5_000,
        subagents: Vec::new(),
        pending_fences: pending_fences::PendingFences::default(),
    };
    runtime.spawn(actor.run(rx));
    AgentHandle { log_id, tx }
}

struct Holder {
    exporter_out_of_step: bool,
    exporter: Arc<Mutex<StreamingExporter<Gitoxide>>>,
    epoch: Epoch,
    feed_heads: BTreeMap<ConversationId, u64>,
    since_checkpoint: u64,
    checkpoint_due_ms: Option<u64>,
    sweep: holder::SweepJob,
    dirty: Arc<holder::Dirty>,
    watcher: Option<BackendWatcher>,
    watch_retry: holder::WatchRetry,
}

struct SourceMove {
    probe_at: u64,
    id: core_placement::wire::MoveId,
    machine: MoveSource,
    refusal_detail: Vec<String>,
    target: core_proto::NodeId,
    reply: Option<Reply<Epoch>>,
}

struct TargetMove {
    id: core_placement::wire::MoveId,
    machine: MoveTarget,
    source: Epoch,
    proposed: Epoch,
    complete: Pos,
    staging: PathBuf,
    materialized: Option<Materialized>,
    mismatch: Option<core_projection::Mismatch>,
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
    install_retry: restart::InstallRetry,
    late_retry_ms: Option<u64>,
    late_delay_ms: u64,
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

    fn set_install_wait(&mut self, waiting: bool) {
        self.awaiting_install_blob = waiting;
        self.inner.set_install_wait(self.log_id, waiting);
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
                let result = match self.admit_host_write() {
                    Ok(()) => self.flush().await,
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            Command::Changed(dirty) => self.flush_dirty(&dirty).await,
            Command::Feed { entry, reply } => {
                let result = match self.admit_host_write() {
                    Ok(()) => self.append_feed(entry).await,
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            Command::Checkpoint(reply) => {
                let result = match self.admit_host_write() {
                    Ok(()) => self.write_checkpoint().await,
                    Err(error) => Err(error),
                };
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
                    crate::node::lock(&holder.exporter).add_subagent(agent.as_str());
                }
                self.subagents.push(agent);
            }
            Command::LogChanged => self.on_log_changed().await,
            Command::Place { from, message } => self.on_place(from, message).await,
            Command::Resume => {
                self.resume().await;
                if self.probe.is_none() {
                    self.inner.finish_recovery(self.log_id);
                }
            }
            #[cfg(feature = "testing")]
            Command::RuntimeId(reply) => {
                let _ = reply.send(Ok(tokio::runtime::Handle::current().id()));
            }
            Command::Stop(_) => {}
        }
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
        self.reconcile_holder(&record).await;
        self.resume_blob_wait(&record);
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

    async fn reconcile_holder(&mut self, record: &PlacementRecord) {
        // F4: a holder that sees a higher epoch stops at once.
        let committed = self.source.as_ref().is_some_and(|s| s.machine.committed());
        let superseded = !committed && !record.may_append(&self.me());
        if let Some(holder) = &self.holder
            && superseded
        {
            let held = holder.epoch;
            self.fence_holder().await;
            self.report_fenced(record, held);
        }
        if self.holder.is_none() {
            let _ = self.index_feed();
        } else if record.may_append(&self.me()) {
            self.inner.retry_catalog(self.log_id);
        }
    }

    fn resume_blob_wait(&mut self, record: &PlacementRecord) {
        // Only consume an existing wait. Advancing the target below can replace this seal
        // with our open and start a new wait that belongs to the next notification.
        if self.probe.is_some() || self.holder.is_some() {
            return;
        }
        if self.awaiting_install_blob {
            self.set_install_wait(false);
            if record.may_append(&self.me()) {
                self.start_probe();
            } else {
                self.inner.finish_recovery(self.log_id);
            }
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

    async fn on_move_request(&mut self, target: core_proto::NodeId) {
        let options = MoveOptions {
            quiesce_timeout_ms: self.inner.membership.view().policy().quiesce_timeout_ms,
            stop_turn: false,
        };
        let (reply, _) = oneshot::channel();
        self.start_move(target, options, reply).await;
    }

    fn matches_transfer(&self, from: core_proto::NodeId, message: &PlaceMessage) -> bool {
        if let Some(id) = message.move_id()
            && !matches!(
                message,
                PlaceMessage::Prepare { .. } | PlaceMessage::Commit { .. }
            )
        {
            let source = self
                .source
                .as_ref()
                .is_some_and(|s| s.target == from && s.id == id);
            let target = self
                .target
                .as_ref()
                .is_some_and(|t| t.source.claimant == from && t.id == id);
            return source || (target && matches!(message, PlaceMessage::Abort { .. }));
        }
        true
    }

    async fn on_place(&mut self, from: core_proto::NodeId, message: PlaceMessage) {
        if !self.matches_transfer(from, &message) {
            return;
        }
        match message {
            PlaceMessage::MoveRequest { target, .. } => self.on_move_request(target).await,
            PlaceMessage::Prepare {
                probe,
                attempt,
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
                if probe {
                    self.check_target(from, &prepare, attempt);
                } else {
                    self.on_prepare(from, prepare, attempt);
                }
            }
            PlaceMessage::Prepared { complete, .. } => {
                self.drive_source(SourceEvent::Prepared { complete }).await;
            }
            PlaceMessage::Refused { reason, detail, .. } => {
                if let Some(source) = &mut self.source
                    && source.target == from
                {
                    source.refusal_detail = detail;
                    self.drive_source(SourceEvent::Refused(reason)).await;
                }
            }
            PlaceMessage::Verified { checkpoint, .. } => {
                self.drive_source(SourceEvent::Verified(checkpoint)).await;
            }
            PlaceMessage::VerifyFailed {
                diffs,
                refs_mismatch,
                ..
            } => {
                if let Some(source) = &mut self.source
                    && source.target == from
                {
                    source.refusal_detail = source::verification_detail(&diffs, refs_mismatch);
                    self.drive_source(SourceEvent::VerifyFailed).await;
                }
            }
            PlaceMessage::Abort { reason, .. } => self.on_move_abort(reason).await,
            PlaceMessage::Commit { id, seal } => {
                if id.proposed.claimant == self.me()
                    && self.target.as_ref().is_none_or(|t| t.id == id)
                {
                    self.on_move_commit(from, &seal).await;
                }
            }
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
            // The read-only move check (placement-v1 A2) is answered at the node and never reaches an actor.
            PlaceMessage::ClaimRefused { .. }
            | PlaceMessage::MoveCheck { .. }
            | PlaceMessage::MoveCheckResult { .. } => {}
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
        let Ok(entry) = SignedEntry::from_bytes(seal) else {
            return;
        };
        if entry.header().kind != kind::EPOCH_SEAL || entry.header().epoch.claimant != from {
            return;
        }
        if let Some(record) = self.record()
            && entry.hash() == record.tip.hash
        {
            self.advance_target(&record).await;
        }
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

    // ----- ticks: deadlines, failover, periodic checkpoints -----

    async fn tick_moves(&mut self) {
        let now = self.now();
        if let Some(source) = &mut self.source
            && matches!(
                source.machine.phase(),
                SourcePhase::ToppingUp { .. } | SourcePhase::Verifying { .. }
            )
            && now >= source.probe_at
        {
            source.probe_at = now.saturating_add(core_placement::pipeline::COMMIT_RESEND_MS);
            let p = source.machine.prepare();
            self.inner.send_place(
                source.target,
                &PlaceMessage::Prepare {
                    probe: true,
                    attempt: source.id.attempt,
                    log_id: p.log_id,
                    from: p.from,
                    proposed: p.proposed,
                    store_format: p.store_format,
                    runtime_parity: p.runtime_parity.clone(),
                },
            );
        }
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

    async fn retry_report_and_checkpoint(&mut self) {
        // A failed store commit need not produce another LogChanged. Recheck one
        // due report through the normal authorization path, outside a move.
        if self.source.is_none()
            && let Some(report) = self.pending_fences.retry_due(tokio::time::Instant::now())
        {
            self.on_fenced(report.epoch.claimant, report);
        }
        if self.checkpoint_due() {
            let _ = self.periodic_checkpoint().await;
        }
    }

    async fn on_tick(&mut self) {
        self.tick_moves().await;
        self.scan_due_late_writes().await;
        self.retry_report_and_checkpoint().await;
        if self.source.is_none() {
            self.poll_backend().await;
        }
        if self.probe.is_some() {
            self.advance_probe().await;
        } else if self.holder.is_none() && self.target.is_none() {
            if self.pending_install {
                if self.late_retry_ms.is_none() && self.install_retry.ready(self.now()) {
                    self.retry_install().await;
                }
            } else {
                self.consider_failover().await;
            }
        }
    }
    async fn scan_due_late_writes(&mut self) {
        if self.late_retry_ms.is_some_and(|due| self.now() >= due) {
            // Serialize background scans without parking an actor behind another agent.
            // Return moves and commits run their own check without joining this queue.
            let inner = Arc::clone(&self.inner);
            if let Ok(_permit) = inner.late_scans.try_acquire() {
                let _ = self.keep_late_writes().await;
            }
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
