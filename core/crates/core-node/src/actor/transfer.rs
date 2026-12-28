use super::{Actor, source};
use core_log::payload::Reason;
use core_placement::pipeline::{Prepare, SourceEvent, SourcePhase, TargetPhase};
use core_placement::voter::ClaimRequest;
use core_placement::{PlaceMessage, wire::MoveId};
use core_store::Store;

impl<S: Store + 'static> Actor<S> {
    pub(super) fn matches_transfer(
        &self,
        from: core_proto::NodeId,
        message: &PlaceMessage,
    ) -> bool {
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

    pub(super) fn check_target(&mut self, from: core_proto::NodeId, p: &Prepare, attempt: u64) {
        if p.from.claimant != from || p.proposed.claimant != self.me() {
            return;
        }
        let id = MoveId {
            log_id: p.log_id,
            proposed: p.proposed,
            attempt,
        };
        let reply = if let Some(t) = self
            .target
            .as_ref()
            .filter(|t| t.source == p.from && t.id == id)
        {
            if let TargetPhase::AwaitingCommit { checkpoint } = *t.machine.phase() {
                PlaceMessage::Verified { id, checkpoint }
            } else {
                PlaceMessage::Prepared {
                    id,
                    complete: t.complete,
                }
            }
        } else if self
            .record()
            .is_some_and(|r| r.epoch == p.from && r.may_append(&from))
        {
            PlaceMessage::Abort {
                id,
                reason: "not_prepared".into(),
            }
        } else {
            return;
        };
        self.inner.send_place(from, &reply);
    }

    pub(super) fn probe_transfer(&mut self, now: u64) {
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
    }
    pub(super) async fn on_place(&mut self, from: core_proto::NodeId, message: PlaceMessage) {
        if !self.matches_transfer(from, &message) {
            return;
        }
        match message {
            PlaceMessage::MoveRequest { target, .. } => self.on_move_request(from, target).await,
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
            } => self.answer_claim(
                from,
                &ClaimRequest {
                    log_id,
                    epoch,
                    parent,
                    manual: reason == Reason::Takeover,
                },
            ),
            PlaceMessage::ClaimVote { vote } => self.on_vote(vote).await,
            // A refusal only means fewer votes; the claim retries on its schedule.
            // The read-only move check (placement-v1 A2) is answered at the node and never reaches an actor.
            PlaceMessage::ClaimRefused { .. }
            | PlaceMessage::MoveCheck { .. }
            | PlaceMessage::MoveCheckResult { .. }
            | PlaceMessage::DrainRequest { .. }
            | PlaceMessage::DrainStatement { .. } => {}
        }
    }

    fn answer_claim(&mut self, from: core_proto::NodeId, request: &ClaimRequest) {
        if let Some(reply) = self.vote(request) {
            self.inner.send_place(from, &reply);
        }
    }
}
