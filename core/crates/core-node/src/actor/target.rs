//! Receiver-side move progression, checkpoint verification and installation.
use super::{
    Actor, NodeError, TargetMove, fenced_projection, install_intent, owes_install,
    target_projection,
};
use core_log::payload::kind;
use core_log::{AgentLog, EpochOpen, Payload, Pos, Reason};
use core_placement::pipeline::{
    MoveTarget, Prepare, PrepareRefusal, TargetAction, TargetEvent, TargetFacts, TargetPhase,
    check_prepare, recover_target,
};
use core_placement::wire::MoveId;
use core_placement::{PlaceMessage, PlacementRecord, TargetRecovery};
use core_proto::Epoch;
use core_store::{PayloadState, Store};
use std::collections::VecDeque;
use std::sync::Arc;

impl<S: Store + 'static> Actor<S> {
    /// The signed seal is the commit point, even if its writer died before sending
    /// the control message. Verify the canonical tip and the exact checkpoint it extends.
    pub(super) fn sealed_checkpoint(&self, record: &PlacementRecord) -> Option<Pos> {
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
                let linked = seal_links_checkpoint(&entry, seal, prior_epoch, &value);
                let addressed = entry.log_id == self.log_id && value.next_epoch == Some(epoch);
                Ok((linked && addressed).then_some(value.checkpoint))
            })
            .ok()
            .flatten()
    }

    pub(super) fn on_prepare(&mut self, from: core_proto::NodeId, prepare: Prepare, attempt: u64) {
        let id = MoveId {
            log_id: self.log_id,
            proposed: prepare.proposed,
            attempt,
        };
        if prepare.from.claimant != from {
            return;
        }
        let record = self.record();
        let Ok(facts) = self.target_facts(record.as_ref().map(|r| r.tip)) else {
            self.inner.send_place(
                from,
                &PlaceMessage::Abort {
                    id,
                    reason: "target_unavailable".into(),
                },
            );
            return;
        };
        let view = self.inner.membership.view();
        let source = prepare.from;
        let requested_here = prepare.proposed.claimant == self.me()
            && record_accepts_prepare(record.as_ref(), &prepare);
        let checked = check_prepare(&prepare, &view, &self.me(), &facts)
            .and_then(|complete| self.prepare_receiver(prepare, record.as_ref(), (complete, id)));
        self.notify_refused_fetch(requested_here, source, &checked);
        self.inner
            .send_place(from, &Self::prepare_response(checked, id));
    }

    fn notify_refused_fetch(
        &self,
        requested_here: bool,
        source: Epoch,
        checked: &Result<Pos, PrepareRefusal>,
    ) {
        // A fetch waits here on the target, not on the holder's move reply channel.
        if requested_here && let Err(refusal) = checked {
            let _ = self
                .inner
                .prepare_refusals
                .send((self.log_id, source, refusal.code()));
        }
    }

    fn prepare_response(checked: Result<Pos, PrepareRefusal>, id: MoveId) -> PlaceMessage {
        match checked {
            Ok(complete) => PlaceMessage::Prepared { complete, id },
            Err(refusal) => PlaceMessage::Refused {
                id,
                reason: refusal.code().to_owned(),
                detail: refusal.detail(),
            },
        }
    }

    fn prepare_receiver(
        &mut self,
        prepare: Prepare,
        record: Option<&PlacementRecord>,
        incoming: (Pos, MoveId),
    ) -> Result<Pos, PrepareRefusal> {
        let (complete, id) = incoming;
        if !record_accepts_prepare(record, &prepare) {
            return Err(PrepareRefusal::BadEpoch);
        }
        // A pre-seal retry has the same epoch. A newer attempt replaces stale
        // staging; an exact duplicate must not rewind verification.
        if let Some(target) = &self.target {
            if target.source != prepare.from || target.proposed != prepare.proposed {
                return Err(PrepareRefusal::BadEpoch);
            }
            if id.attempt < target.id.attempt {
                return Err(PrepareRefusal::BadEpoch);
            }
            if id == target.id {
                return Ok(target.complete);
            }
        }
        self.inner.admit_new_incoming_move(
            self.target.is_none(),
            prepare.from.claimant,
            self.log_id,
        )?;
        self.target = Some(TargetMove {
            id,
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
        self.inner.target_facts(self.log_id, replica)
    }

    /// A prepared stage belongs to one source, proposed epoch and verified checkpoint.
    /// A canonical seal that overtook a stale preparation recovers from the log instead.
    pub(super) async fn advance_target(&mut self, record: &PlacementRecord) {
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
            if let Some(checkpoint) = self.prepared_commit(record, target) {
                self.drive_target(TargetEvent::Commit {
                    seal: record.tip,
                    checkpoint,
                })
                .await;
                return;
            }
            self.inner.end_move(
                &target.source.claimant,
                self.log_id,
                crate::node::drain::MoveRole::Target,
            );
            self.target = None;
        }
        if self.probe.is_none() {
            self.open_if_sealed_to_me(record, None).await;
        }
    }

    fn prepared_commit(&self, record: &PlacementRecord, target: &TargetMove) -> Option<Pos> {
        if record.epoch != target.source
            || record.state != core_store::PlacementState::SealedTo(target.proposed)
        {
            return None;
        }
        let TargetPhase::AwaitingCommit { checkpoint } = target.machine.phase() else {
            return None;
        };
        self.sealed_checkpoint(record)
            .filter(|pos| pos == checkpoint)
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

    pub(super) async fn drive_target(&mut self, event: TargetEvent) {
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
        self.finish_target_if_done();
        // A commit that arrived before verify finished is acted on now.
        if self.target.is_some()
            && let Some(record) = self.record()
        {
            Box::pin(self.advance_target(&record)).await;
        }
    }

    fn finish_target_if_done(&mut self) {
        if let Some(target) = &self.target
            && matches!(
                target.machine.phase(),
                TargetPhase::Opened | TargetPhase::Aborted(_)
            )
        {
            let source = target.source.claimant;
            self.target = None;
            self.inner
                .end_move(&source, self.log_id, crate::node::drain::MoveRole::Target);
        }
    }

    async fn perform_target(&mut self, action: TargetAction) -> Option<TargetEvent> {
        let source = self.target.as_ref()?.source.claimant;
        let id = self.target.as_ref()?.id;
        match action {
            TargetAction::Materialize { checkpoint } => Some(
                self.materialize_staging(checkpoint)
                    .await
                    .unwrap_or_else(|error| staging_failed(&error)),
            ),
            TargetAction::SendVerified(checkpoint) => {
                self.inner
                    .send_place(source, &PlaceMessage::Verified { checkpoint, id });
                None
            }
            TargetAction::SendVerifyFailed => {
                self.send_verify_failed(source, id);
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
                        id,
                        reason: reason.code().to_owned(),
                    },
                );
                None
            }
        }
    }

    fn send_verify_failed(&self, source: core_proto::NodeId, id: MoveId) {
        let mismatch = self
            .target
            .as_ref()
            .and_then(|t| t.mismatch.clone())
            .unwrap_or_default();
        self.inner.send_place(
            source,
            &PlaceMessage::VerifyFailed {
                id,
                diffs: mismatch.diffs,
                refs_mismatch: mismatch.refs_mismatch,
            },
        );
    }

    pub(super) fn write_move_open(&self, prior_epoch: Epoch, seal: Pos) -> TargetEvent {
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
    pub(super) async fn retry_install(&mut self) {
        let Some(record) = self.record() else {
            return;
        };
        if !owes_install(&record, &self.me()) {
            self.pending_install = false;
            self.inner.set_install_wait(self.log_id, false);
            return;
        }
        match install_intent::pending(self.inner.store.as_ref(), self.log_id) {
            Ok(true) => {}
            Ok(false) => {
                self.pending_install = false;
                self.inner.set_install_wait(self.log_id, false);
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
        self.keep_late_writes().await?;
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
                    id: target.id,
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
}

fn seal_links_checkpoint(
    entry: &core_store::StoredEntry,
    seal: Pos,
    prior_epoch: Epoch,
    value: &core_log::EpochSeal,
) -> bool {
    let checkpoint = value.checkpoint;
    let follows = entry.prev == checkpoint.hash && checkpoint.seq.checked_add(1) == Some(seal.seq);
    let same_position = entry.epoch == prior_epoch && entry.seq == seal.seq;
    same_position && follows
}

fn staging_failed(error: &NodeError) -> TargetEvent {
    // No comparison ran: distinguish this from a real mismatch locally,
    // without forwarding platform paths or raw error text to the peer.
    let category = match error {
        NodeError::Projection(core_projection::ProjectionError::Git(_)) => "git",
        NodeError::Projection(core_projection::ProjectionError::Io(_)) => "io",
        NodeError::Projection(_) => "projection",
        NodeError::Store(_) => "store",
        NodeError::Log(_) => "log",
        NodeError::Refused(_) => "refused",
        _ => "other",
    };
    eprintln!("move staging failed before verification: {category}: {error}");
    TargetEvent::Materialized { matches: false }
}

fn record_accepts_prepare(record: Option<&PlacementRecord>, prepare: &Prepare) -> bool {
    record.is_some_and(|r| {
        r.epoch == prepare.from
            && r.may_append(&prepare.from.claimant)
            && r.max_n_seen.checked_add(1) == Some(prepare.proposed.n)
    })
}
