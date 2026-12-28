//! Manual takeover (placement-v1 P-45): the claim a user asked for, built on the same claim and
//! install path as an automatic failover.

use core_log::payload::{EpochOpen, Reason};
use core_placement::PlacementRecord;
use core_placement::takeover::{check_takeover, uncertain_actions};
use core_proto::Epoch;
use core_store::Store;

use super::{Actor, claim_epoch, install_intent};
use crate::node::NodeError;

/// What a manual takeover opened: the new epoch, and the tool actions the old holder started and
/// never finished (placement-v1 P-45). The same actions are in the signed `epoch_open`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TakenOver {
    /// The epoch the takeover opened.
    pub epoch: Epoch,
    /// Actions that may or may not have taken effect, ordered by idempotency key.
    pub uncertain: Vec<core_log::payload::Action>,
}

impl<S: Store + 'static> Actor<S> {
    /// The claim a user asked for (placement-v1 P-45), checked against membership first so the
    /// node never writes a claim every replica would refuse.
    pub(super) async fn take_over(&mut self) -> Result<TakenOver, NodeError> {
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
    pub(super) fn open_over(&self, record: &PlacementRecord, reason: Reason) -> EpochOpen {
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

    pub(super) async fn claim_and_install(
        &mut self,
        record: &PlacementRecord,
        open: &EpochOpen,
    ) -> Result<(), NodeError> {
        self.inner.while_accepting_holdings(|| {
            install_intent::claim(&self.inner, self.log_id, open, record.tip)
        })?;
        self.install_pending(None, None).await
    }
}
