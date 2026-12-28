use core_membership::{OpPayload, SignedOp};

use super::{DrainStatus, Instant, Node, NodeError, NodeId, OpId, Store, lock};
use crate::membership::HeadInsert;

/// Outcome of a guarded membership revoke.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DrainRemoval {
    /// The revoke was inserted.
    Removed,
    /// The same revoke is already the sole head.
    AlreadyRemoved,
    /// The member still has obligations.
    Blocked,
    /// A current attestation was not available.
    Unknown,
    /// The revoke, head, or gate epoch no longer matches.
    Conflict,
}

/// A signed revoke and the drain proof it must match.
#[derive(Debug)]
pub struct DrainRemovalRequest {
    /// Member being removed.
    pub member: NodeId,
    /// Revoke signed by the requesting node.
    pub signed_revoke: SignedOp,
    /// Sole membership head attested by the member.
    pub expected_head: OpId,
    /// Gate epoch attested by the member.
    pub gate_epoch: u64,
}

impl<S: Store + 'static> Node<S> {
    /// Revoke only after a fresh, matching attestation while holding the member's drain lock.
    /// An unavailable member is never removed by this operation.
    ///
    /// # Errors
    /// Local placements could not be read or membership could not be persisted.
    pub async fn remove_drained(
        &self,
        request: DrainRemovalRequest,
    ) -> Result<DrainRemoval, NodeError> {
        self.remove_drained_with_hook(request, || {}).await
    }

    /// Test seam: change membership after fresh attestation, before guarded insertion.
    #[cfg(feature = "testing")]
    #[doc(hidden)]
    pub async fn remove_drained_after_attestation(
        &self,
        request: DrainRemovalRequest,
        hook: impl FnOnce(),
    ) -> Result<DrainRemoval, NodeError> {
        self.remove_drained_with_hook(request, hook).await
    }

    async fn remove_drained_with_hook(
        &self,
        request: DrainRemovalRequest,
        hook: impl FnOnce(),
    ) -> Result<DrainRemoval, NodeError> {
        let DrainRemovalRequest {
            member,
            signed_revoke,
            expected_head,
            gate_epoch,
        } = request;
        if !valid_revoke(&signed_revoke, member, expected_head, self.inner.id) {
            return Ok(DrainRemoval::Conflict);
        }
        let rpc = self.inner.drain_lock(member);
        let _rpc = rpc.lock().await;
        if let Some(outcome) = self.revoke_precondition(member, &signed_revoke, expected_head) {
            return Ok(outcome);
        }
        let deadline = Instant::now() + std::time::Duration::from_secs(10);
        match self.fresh_drain_status(member, deadline).await? {
            DrainStatus::Drained {
                gate_epoch: epoch,
                head,
            } if epoch == gate_epoch && head == expected_head => {}
            DrainStatus::Drained { .. } => return Ok(DrainRemoval::Conflict),
            DrainStatus::Blocked { .. } => return Ok(DrainRemoval::Blocked),
            DrainStatus::Unknown => return Ok(DrainRemoval::Unknown),
        }
        hook();
        let _gate = lock(&self.inner.drain_gate);
        if !self.inner.member_draining(member) {
            return Ok(DrainRemoval::Unknown);
        }
        let result = self
            .inner
            .add_membership_op_at_head(expected_head, signed_revoke)?;
        Ok(match result {
            HeadInsert::Applied => DrainRemoval::Removed,
            HeadInsert::AlreadyApplied => DrainRemoval::AlreadyRemoved,
            HeadInsert::Conflict => DrainRemoval::Conflict,
        })
    }

    fn revoke_precondition(
        &self,
        member: NodeId,
        signed_revoke: &SignedOp,
        expected_head: OpId,
    ) -> Option<DrainRemoval> {
        if self.inner.drain_head() == Some(signed_revoke.id()) {
            return Some(if self.inner.membership.view().is_member(&member) {
                DrainRemoval::Conflict
            } else {
                DrainRemoval::AlreadyRemoved
            });
        }
        if self.inner.drain_head() != Some(expected_head) {
            return Some(DrainRemoval::Conflict);
        }
        None
    }
}

fn valid_revoke(signed: &SignedOp, member: NodeId, expected: OpId, issuer: NodeId) -> bool {
    let op = signed.op();
    if !matches!(&op.payload, OpPayload::Revoke { subject, .. } if *subject == member) {
        return false;
    }
    op.header.issuer == issuer && op.header.parents.iter().eq([&expected])
}
