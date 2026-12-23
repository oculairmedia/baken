use std::collections::BTreeSet;

use super::{MemoryTxn, fits_i64};
use crate::error::StoreError;
use crate::ids::OpId;
use crate::membership::{MembershipStore, StoredOp, check_parents};

impl MembershipStore for MemoryTxn<'_> {
    fn op(&self, op_id: &OpId) -> Result<Option<StoredOp>, StoreError> {
        Ok(self.state.ops.get(op_id).cloned())
    }

    fn ops(&self) -> Result<Vec<StoredOp>, StoreError> {
        Ok(self.state.ops.values().cloned().collect())
    }

    fn op_heads(&self) -> Result<Vec<OpId>, StoreError> {
        let parents: BTreeSet<OpId> = self
            .state
            .ops
            .values()
            .flat_map(|op| op.parents.iter().copied())
            .collect();
        Ok(self
            .state
            .ops
            .keys()
            .filter(|id| !parents.contains(id))
            .copied()
            .collect())
    }

    fn put_op(&mut self, op: &StoredOp) -> Result<bool, StoreError> {
        check_parents(op)?;
        fits_i64(op.received_at_ms, "received_at_ms")?;
        if let Some(existing) = self.state.ops.get(&op.op_id) {
            return if existing.envelope == op.envelope {
                Ok(false)
            } else {
                Err(StoreError::Conflict(format!(
                    "op {:?} is stored with another envelope",
                    op.op_id
                )))
            };
        }
        self.state_mut().ops.insert(op.op_id, op.clone());
        Ok(true)
    }
}
