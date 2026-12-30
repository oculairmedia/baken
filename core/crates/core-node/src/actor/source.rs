//! Source-side move progression, runtime quiescence and durable sealing.
use std::collections::VecDeque;
use std::time::Duration;

use core_log::{AgentLog, Pos, SignedEntry};
use core_membership::Capability;
use core_placement::pipeline::{
    MoveOptions, MoveSource, SourceAction, SourceEvent, SourcePhase, check_request,
};
use core_placement::{PlaceMessage, PlacementRecord};
use core_proto::Epoch;
use core_store::Store;

use super::{Actor, NodeError, Reply, SourceMove, move_seal};
use crate::host::Quiesce;

impl<S: Store + 'static> Actor<S> {
    pub(super) async fn start_move(
        &mut self,
        target: core_proto::NodeId,
        options: MoveOptions,
        reply: Reply<Epoch>,
    ) {
        let refusal = self.source.is_some().then_some("busy");
        let record = self.holder.is_some().then(|| self.record()).flatten();
        let (None, Some(record)) = (refusal, record) else {
            let code = refusal.unwrap_or("not_holder").into();
            let _ = reply.send(Err(NodeError::Refused(code)));
            return;
        };
        let view = self.inner.membership.view();
        if let Err(refusal) = check_request(&record, &view, &self.me(), &target) {
            let _ = reply.send(Err(NodeError::Refused(refusal.code().into())));
            return;
        }
        let actions = self.begin_source(&record, target, (options, reply));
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

    fn begin_source(
        &mut self,
        record: &PlacementRecord,
        target: core_proto::NodeId,
        request: (MoveOptions, Reply<Epoch>),
    ) -> Vec<SourceAction> {
        let (options, reply) = request;
        let (machine, actions) = MoveSource::start(
            record,
            target,
            core_log::allowlist::STORE_FORMAT,
            self.inner.parity.clone(),
            options,
            self.now(),
        );
        let id = match core_placement::wire::MoveId::for_source(
            self.inner.store.as_ref(),
            self.log_id,
            machine.prepare().proposed,
            false,
        ) {
            Ok(id) => id,
            Err(error) => {
                let _ = reply.send(Err(error.into()));
                return Vec::new();
            }
        };
        if !self.inner.admit_move(
            target,
            target,
            self.log_id,
            crate::node::drain::MoveRole::Source,
        ) {
            let _ = reply.send(Err(NodeError::Refused(
                crate::node::drain::MEMBER_DRAINING.into(),
            )));
            return Vec::new();
        }
        self.source = Some(SourceMove {
            probe_at: self
                .now()
                .saturating_add(core_placement::pipeline::COMMIT_RESEND_MS),
            id,
            machine,
            refusal_detail: Vec::new(),
            target,
            reply: Some(reply),
        });
        actions
    }

    /// A later failover ends the source's work too. Only a signed move open over
    /// this seal proves that the requested transfer ever happened.
    pub(super) async fn advance_source(&mut self, record: &PlacementRecord) {
        let Some(source) = &self.source else {
            return;
        };
        let prepare = source.machine.prepare();
        let event = match *source.machine.phase() {
            SourcePhase::Sealing { checkpoint } => self.reconcile_seal(prepare, checkpoint),
            SourcePhase::Committed { seal, .. }
                if record.epoch >= prepare.proposed || record.max_n_seen > prepare.proposed.n =>
            {
                self.seal_completion(prepare, seal)
            }
            _ => None,
        };
        if let Some(event) = event {
            self.drive_source(event).await;
        }
    }

    fn reconcile_seal(
        &self,
        prepare: &core_placement::pipeline::Prepare,
        checkpoint: Pos,
    ) -> Option<SourceEvent> {
        // An error left the seal outcome uncertain. Never infer a rollback from a timeout.
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        self.inner
            .store
            .read(|txn| move_seal::reconcile(txn, &log, prepare, checkpoint))
            .ok()
            .flatten()
    }
    fn seal_completion(
        &self,
        prepare: &core_placement::pipeline::Prepare,
        seal: Pos,
    ) -> Option<SourceEvent> {
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        self.inner
            .store
            .read(|txn| move_seal::completion(txn, &log, prepare, seal))
            .ok()
    }

    pub(super) async fn drive_source(&mut self, event: SourceEvent) {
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
                refusal: reason.refusal().map(str::to_owned),
                detail: source.refusal_detail.clone(),
            }),
            _ => return,
        };
        let Some(mut source) = self.source.take() else {
            return;
        };
        self.inner.end_move(
            &source.target,
            self.log_id,
            crate::node::drain::MoveRole::Source,
        );
        self.inner.set_moving(self.log_id, false);
        if source.machine.committed() {
            self.stop_holding().await;
        }
        if let Some(reply) = source.reply.take() {
            let _ = reply.send(outcome);
        }
        if source.machine.committed() {
            let _ = self.keep_late_writes().await;
        }
    }

    /// The machine owns the deadline. A host can report Busy immediately or use the entire
    /// remaining interval. An early refusal is retried only on a later actor tick.
    pub(super) async fn poll_quiesce(&mut self) -> Option<SourceEvent> {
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

    pub(super) async fn perform_source(&mut self, action: SourceAction) -> Option<SourceEvent> {
        let target = self.source.as_ref()?.target;
        let id = self.source.as_ref()?.id;
        match action {
            SourceAction::SendPrepare(prepare) => {
                self.inner.send_place(
                    target,
                    &PlaceMessage::Prepare {
                        probe: false,
                        attempt: id.attempt,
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
            SourceAction::WriteCheckpoint => {
                let checkpoint = self.move_checkpoint().await;
                Some(checkpoint_event(
                    checkpoint,
                    &mut self.source.as_mut()?.refusal_detail,
                ))
            }
            SourceAction::WriteSeal { checkpoint, .. } => self.write_move_seal(checkpoint),
            SourceAction::SendCommit { seal } => {
                let stored = self.inner.store.read(|txn| txn.entry(&seal.hash)).ok()??;
                let entry = SignedEntry::from_stored(&stored).ok()?;
                self.inner.send_place(
                    target,
                    &PlaceMessage::Commit {
                        id,
                        seal: entry.to_bytes(),
                    },
                );
                None
            }
            SourceAction::SendAbort(reason) => {
                self.inner.send_place(
                    target,
                    &PlaceMessage::Abort {
                        id,
                        reason: reason.code().to_owned(),
                    },
                );
                None
            }
        }
    }
}

pub(super) fn verification_detail(
    diffs: &[core_placement::wire::Diff],
    refs_mismatch: bool,
) -> Vec<String> {
    let mut detail = vec![format!(
        "differing_paths={} refs_mismatch={refs_mismatch}",
        diffs.len()
    )];
    detail.extend(
        diffs
            .iter()
            .map(|(path, _, _)| path)
            .filter(|path| {
                core_log::allowlist::is_well_formed(path)
                    && !path.contains(':')
                    && !path.chars().any(char::is_control)
            })
            .take(3)
            .map(|path| path.chars().take(160).collect::<String>()),
    );
    detail
}

fn checkpoint_event(result: Result<Pos, NodeError>, detail: &mut Vec<String>) -> SourceEvent {
    match result {
        Ok(pos) => SourceEvent::CheckpointWritten(pos),
        Err(NodeError::Projection(core_projection::ProjectionError::MemoryMoveRefused(
            message,
        ))) => {
            *detail = vec![message];
            SourceEvent::CheckpointFailed
        }
        Err(_) => SourceEvent::CheckpointFailed,
    }
}

#[cfg(test)]
mod checkpoint_tests {
    use super::*;

    #[test]
    fn verification_summary_is_bounded_and_omits_digests() {
        let diffs = [
            "../private",
            "agents/a.json",
            "agents/b.json",
            "agents/c.json",
            "agents/d.json",
        ]
        .map(|path| (path.to_owned(), [42; 32], Some([7; 32])));
        assert_eq!(
            verification_detail(&diffs, true),
            [
                "differing_paths=5 refs_mismatch=true",
                "agents/a.json",
                "agents/b.json",
                "agents/c.json"
            ]
        );
        assert_eq!(
            verification_detail(&[], false),
            ["differing_paths=0 refs_mismatch=false"]
        );
    }

    #[test]
    fn unrelated_io_does_not_expose_the_path_to_the_caller() {
        let mut detail = Vec::new();
        let error = core_projection::ProjectionError::Io("/private/backend: read failed".into());
        assert_eq!(
            checkpoint_event(Err(error.into()), &mut detail),
            SourceEvent::CheckpointFailed
        );
        assert!(detail.is_empty(), "{detail:?}");
    }
}
