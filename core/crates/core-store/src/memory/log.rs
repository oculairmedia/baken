use std::ops::Bound;
use std::sync::atomic::Ordering;

use core_proto::{Epoch, NodeId};

use super::{MemoryTxn, fits_i64};
use crate::error::StoreError;
use crate::ids::{BlobHash, DivergenceId, EntryHash, LogId};
use crate::log::{
    DivergenceRecord, LogStore, MissingCursor, PayloadState, Placement, Segment, StoredEntry,
    VotePromise, check_promise,
};

/// The lowest epoch, used as a range bound.
const MIN_EPOCH: Epoch = Epoch {
    n: 0,
    claimant: NodeId::from_bytes([0; 32]),
};
const MAX_EPOCH: Epoch = Epoch {
    n: u64::MAX,
    claimant: NodeId::from_bytes([0xff; 32]),
};

impl MemoryTxn<'_> {
    fn count_entry_read(&self) {
        if let Some(reads) = self.entry_reads {
            reads.fetch_add(1, Ordering::Relaxed);
        }
    }
}

impl LogStore for MemoryTxn<'_> {
    fn missing_entries(
        &self,
        log_id: Option<&LogId>,
        after: Option<MissingCursor>,
        limit: usize,
    ) -> Result<Vec<StoredEntry>, StoreError> {
        let floor = log_id.map(|id| (*id, MIN_EPOCH, 0, EntryHash::from_bytes([0; 32])));
        let start = match (floor, after) {
            (Some(floor), Some(after)) if floor > after => Bound::Included(floor),
            (_, Some(after)) => Bound::Excluded(after),
            (Some(floor), None) => Bound::Included(floor),
            (None, None) => Bound::Unbounded,
        };
        Ok(self
            .state
            .missing
            .range((start, Bound::Unbounded))
            .take_while(|(id, ..)| log_id.is_none_or(|log| id == log))
            .filter(|(id, epoch, ..)| self.state.segments.contains_key(&(*id, *epoch)))
            .take(limit)
            .map(|(_, _, _, hash)| self.state.entries[hash].clone())
            .collect())
    }

    fn entry(&self, hash: &EntryHash) -> Result<Option<StoredEntry>, StoreError> {
        self.count_entry_read();
        Ok(self.state.entries.get(hash).cloned())
    }

    fn entries_at(&self, log_id: &LogId, seq: u64) -> Result<Vec<StoredEntry>, StoreError> {
        self.count_entry_read();
        let low = (*log_id, seq, EntryHash::from_bytes([0; 32]));
        let high = (*log_id, seq, EntryHash::from_bytes([0xff; 32]));
        Ok(self
            .state
            .by_seq
            .range(low..=high)
            .filter_map(|(_, _, hash)| self.state.entries.get(hash).cloned())
            .collect())
    }

    fn segment_entries(
        &self,
        log_id: &LogId,
        epoch: &Epoch,
        from_seq: u64,
        limit: usize,
    ) -> Result<Vec<StoredEntry>, StoreError> {
        self.count_entry_read();
        let low = (*log_id, *epoch, from_seq, EntryHash::from_bytes([0; 32]));
        let high = (*log_id, *epoch, u64::MAX, EntryHash::from_bytes([0xff; 32]));
        Ok(self
            .state
            .by_segment
            .range(low..=high)
            .take(limit)
            .filter_map(|(_, _, _, hash)| self.state.entries.get(hash).cloned())
            .collect())
    }

    fn payload_refs(&self, hash: &BlobHash) -> Result<u64, StoreError> {
        Ok(self
            .state
            .entries
            .values()
            .filter(|entry| {
                entry.payload_hash == *hash && entry.payload_state == PayloadState::Stored
            })
            .count() as u64)
    }

    fn max_n_seen(&self, log_id: &LogId) -> Result<Option<u64>, StoreError> {
        let low = (*log_id, MIN_EPOCH, 0, EntryHash::from_bytes([0; 32]));
        let high = (
            *log_id,
            MAX_EPOCH,
            u64::MAX,
            EntryHash::from_bytes([0xff; 32]),
        );
        Ok(self
            .state
            .by_segment
            .range(low..=high)
            .next_back()
            .map(|(_, epoch, _, _)| epoch.n))
    }

    fn logs(&self) -> Result<Vec<LogId>, StoreError> {
        let mut logs: Vec<LogId> = self.state.by_seq.iter().map(|(log, _, _)| *log).collect();
        logs.dedup();
        Ok(logs)
    }

    fn segment(&self, log_id: &LogId, epoch: &Epoch) -> Result<Option<Segment>, StoreError> {
        Ok(self.state.segments.get(&(*log_id, *epoch)).cloned())
    }

    fn segments(&self, log_id: &LogId) -> Result<Vec<Segment>, StoreError> {
        Ok(self
            .state
            .segments
            .range((*log_id, MIN_EPOCH)..=(*log_id, MAX_EPOCH))
            .map(|(_, segment)| segment.clone())
            .collect())
    }

    fn placement(&self, log_id: &LogId) -> Result<Option<Placement>, StoreError> {
        Ok(self.state.placements.get(log_id).cloned())
    }

    fn placements(&self) -> Result<Vec<Placement>, StoreError> {
        Ok(self.state.placements.values().cloned().collect())
    }

    fn divergence(&self, id: &DivergenceId) -> Result<Option<DivergenceRecord>, StoreError> {
        Ok(self.state.divergences.get(id).cloned())
    }

    fn divergences(&self, log_id: &LogId) -> Result<Vec<DivergenceRecord>, StoreError> {
        Ok(self
            .state
            .divergences
            .values()
            .filter(|record| record.log_id == *log_id)
            .cloned()
            .collect())
    }

    fn vote_promise(&self, log_id: &LogId) -> Result<Option<VotePromise>, StoreError> {
        Ok(self.state.promises.get(log_id).cloned())
    }

    fn put_entry(&mut self, entry: &StoredEntry) -> Result<bool, StoreError> {
        entry.check_shape()?;
        if let Some(existing) = self.state.entries.get(&entry.entry_hash) {
            return if existing.header == entry.header && existing.signature == entry.signature {
                Ok(false)
            } else {
                Err(StoreError::Conflict(format!(
                    "entry {:?} is stored with another header or signature",
                    entry.entry_hash
                )))
            };
        }
        let state = self.state_mut();
        state.entries.insert(entry.entry_hash, entry.clone());
        if entry.payload_state == PayloadState::Missing {
            state.missing.insert(entry.missing_cursor());
        }
        state
            .by_seq
            .insert((entry.log_id, entry.seq, entry.entry_hash));
        state
            .by_segment
            .insert((entry.log_id, entry.epoch, entry.seq, entry.entry_hash));
        Ok(true)
    }

    fn set_payload_state(
        &mut self,
        hash: &EntryHash,
        payload_state: PayloadState,
    ) -> Result<(), StoreError> {
        let Some(existing) = self.state.entries.get(hash) else {
            return Err(StoreError::NotFound(format!("entry {hash:?}")));
        };
        if payload_state == PayloadState::Pruned && !existing.is_compactable() {
            return Err(StoreError::Invalid(
                "only a compactable payload may be pruned".into(),
            ));
        }
        let key = existing.missing_cursor();
        let state = self.state_mut();
        if payload_state == PayloadState::Missing {
            state.missing.insert(key);
        } else {
            state.missing.remove(&key);
        }
        if let Some(entry) = state.entries.get_mut(hash) {
            entry.payload_state = payload_state;
        }
        Ok(())
    }

    fn put_segment(&mut self, segment: &Segment) -> Result<(), StoreError> {
        fits_i64(segment.head_seq, "segment head")?;
        self.state_mut()
            .segments
            .insert((segment.log_id, segment.epoch), segment.clone());
        Ok(())
    }

    fn put_divergence(&mut self, record: &DivergenceRecord) -> Result<(), StoreError> {
        fits_i64(record.tail_head_seq, "tail head")?;
        self.state_mut()
            .divergences
            .insert(record.id, record.clone());
        Ok(())
    }

    fn set_vote_promise(&mut self, promise: &VotePromise) -> Result<(), StoreError> {
        if let Some(existing) = self.state.promises.get(&promise.log_id) {
            check_promise(existing, promise)?;
        }
        self.state_mut()
            .promises
            .insert(promise.log_id, promise.clone());
        Ok(())
    }

    fn write_placement_row(&mut self, placement: &Placement) -> Result<(), StoreError> {
        self.state_mut()
            .placements
            .insert(placement.log_id, placement.clone());
        Ok(())
    }
}
