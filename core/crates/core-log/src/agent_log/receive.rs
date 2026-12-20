//! Entry admission and segment progression on replicas.
use super::{
    AgentLog, Incoming, LogError, Received, check_payload, find_open, validate_new_payload,
};
use crate::header::{EntryHeader, SignedEntry};
use crate::judge::ClaimJudge;
use crate::payload::kind;
use core_proto::Epoch;
use core_store::{LogStore, PayloadState, PlacementState, Segment, SegmentState, StoredEntry};

impl<J: ClaimJudge + ?Sized> AgentLog<'_, J> {
    /// Verifies and stores one entry (any segment, any classification), idempotently. The entry's
    /// signature was verified when it was decoded into a [`SignedEntry`]. Call
    /// [`AgentLog::evaluate`] afterwards unless every result was `Stored { simple: true }`, a
    /// duplicate, or pending.
    ///
    /// # Errors
    ///
    /// [`LogError`] for an entry that breaks entry validity (C1 §3.2); it is not stored.
    pub fn receive<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        entry: &SignedEntry,
        incoming: &Incoming,
    ) -> Result<Received, LogError> {
        let header = *entry.header();
        if header.log_id != self.log_id {
            return Err(LogError::WrongLog);
        }
        let (state, bytes) = incoming.verify(&header)?;
        if let Some(existing) = store.entry(&entry.hash())? {
            if existing.payload_state != PayloadState::Missing || state == PayloadState::Missing {
                return Ok(Received::Duplicate);
            }
            return self.attach_missing(store, entry, bytes);
        }
        validate_new_payload(&header, bytes)?;
        if !self.has_valid_parent(store, &header)? {
            return Ok(Received::Pending {
                missing: header.prev,
            });
        }
        if let Some(bytes) = bytes {
            store.put_blob(&header.payload_hash, bytes)?;
        }
        let stored = entry.to_stored(state);
        store.put_entry(&stored)?;
        if header.kind == kind::EPOCH_OPEN {
            self.store_open(store, &stored)?;
            return Ok(Received::Stored { simple: false });
        }
        let simple = self.refresh_and_check_extension(store, &stored)?;
        Ok(Received::Stored { simple })
    }

    fn attach_missing<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        entry: &SignedEntry,
        bytes: Option<&[u8]>,
    ) -> Result<Received, LogError> {
        match bytes {
            Some(bytes) => {
                check_payload(entry.header(), bytes)?;
                store.attach_payload(&entry.hash(), bytes)?;
            }
            None => store.set_payload_state(&entry.hash(), PayloadState::Pruned)?,
        }
        self.recompute_segment(store, &entry.header().epoch)?;
        Ok(Received::PayloadAttached)
    }

    // A missing parent defers the entry. A present but inconsistent parent rejects it.
    fn has_valid_parent<S: LogStore + ?Sized>(
        &self,
        store: &S,
        header: &EntryHeader,
    ) -> Result<bool, LogError> {
        if header.seq > 0 {
            let Some(parent) = store.entry(&header.prev)? else {
                return Ok(false);
            };
            if parent.log_id != self.log_id || parent.seq + 1 != header.seq {
                return Err(LogError::ChainMismatch(
                    "prev is not the entry at seq - 1 of this log".into(),
                ));
            }
            if (header.kind == kind::EPOCH_OPEN) == (parent.epoch == header.epoch) {
                return Err(LogError::ChainMismatch(
                    "only an epoch_open crosses epochs, and it must".into(),
                ));
            }
        }
        Ok(true)
    }

    fn store_open<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        stored: &StoredEntry,
    ) -> Result<(), LogError> {
        // One row per epoch. A claimant that opened one epoch twice (from two fork points)
        // keeps the open with the lower entry hash as the segment's start, whatever the
        // arrival order; the other open's entries are off the segment.
        if self.replaces_open(store, stored)? {
            store.put_segment(&opening_segment(stored))?;
            self.recompute_segment(store, &stored.epoch)?;
        }
        Ok(())
    }

    fn replaces_open<S: LogStore + ?Sized>(
        &self,
        store: &S,
        stored: &StoredEntry,
    ) -> Result<bool, LogError> {
        let replaces = match store.segment(&self.log_id, &stored.epoch)? {
            None => true,
            Some(row) => find_open(store, &row)?.is_none_or(|open| {
                // `find_open` already sees this entry when it shares the row's start seq.
                stored.entry_hash <= open.entry_hash
            }),
        };
        Ok(replaces)
    }

    fn refresh_and_check_extension<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        stored: &StoredEntry,
    ) -> Result<bool, LogError> {
        let segment = self.refresh_segment(store, stored)?;
        // A seal moves the placement, and a divergence entry records a divergence: both need
        // the evaluation.
        Ok(stored.kind != kind::EPOCH_SEAL
            && stored.kind != kind::DIVERGENCE
            && segment.is_some_and(|s| s.head_hash == stored.entry_hash)
            && store.entries_at(&self.log_id, stored.seq)?.len() == 1
            && store
                .placement(&self.log_id)?
                .is_some_and(|p| p.epoch == stored.epoch && p.state == PlacementState::Active)
            && store.max_n_seen(&self.log_id)? == Some(stored.epoch.n))
    }

    /// Advances the segment of a newly stored entry: incrementally when it extends the head,
    /// otherwise by a full walk (an equivocation sibling may change the head).
    fn refresh_segment<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        entry: &StoredEntry,
    ) -> Result<Option<Segment>, LogError> {
        let Some(segment) = store.segment(&self.log_id, &entry.epoch)? else {
            return Ok(None);
        };
        if entry.seq != segment.head_seq + 1 || entry.prev != segment.head_hash {
            return self.recompute_segment(store, &entry.epoch);
        }
        self.advance_segment(store, segment)
    }

    /// Recomputes a segment's head and `complete_seq` from its `epoch_open`: at each seq the
    /// child with the lowest entry hash stays in the segment (C1 §3.8 equivocation rule).
    fn recompute_segment<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        epoch: &Epoch,
    ) -> Result<Option<Segment>, LogError> {
        let Some(mut segment) = store.segment(&self.log_id, epoch)? else {
            return Ok(None);
        };
        let Some(open) = find_open(store, &segment)? else {
            return Ok(Some(segment));
        };
        segment.head_seq = open.seq;
        segment.head_hash = open.entry_hash;
        segment.complete_seq = open.payload_complete().then_some(open.seq);
        self.advance_segment(store, segment)
    }

    fn next_child<S: LogStore + ?Sized>(
        &self,
        store: &S,
        segment: &Segment,
    ) -> Result<Option<StoredEntry>, LogError> {
        let next = store
            .entries_at(&self.log_id, segment.head_seq + 1)?
            .into_iter()
            .filter(|e| {
                e.epoch == segment.epoch
                    && e.prev == segment.head_hash
                    && e.kind != kind::EPOCH_OPEN
            })
            .min_by_key(|e| e.entry_hash);
        Ok(next)
    }

    fn advance_segment<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        mut segment: Segment,
    ) -> Result<Option<Segment>, LogError> {
        loop {
            let next = self.next_child(store, &segment)?;
            let Some(next) = next else { break };
            if segment.complete_seq == Some(segment.head_seq) && next.payload_complete() {
                segment.complete_seq = Some(next.seq);
            }
            segment.head_seq = next.seq;
            segment.head_hash = next.entry_hash;
        }
        store.put_segment(&segment)?;
        Ok(Some(segment))
    }
}

fn opening_segment(stored: &StoredEntry) -> Segment {
    Segment {
        log_id: stored.log_id,
        epoch: stored.epoch,
        start_seq: stored.seq,
        parent: (stored.seq > 0).then_some(stored.prev),
        head_seq: stored.seq,
        head_hash: stored.entry_hash,
        complete_seq: stored.payload_complete().then_some(stored.seq),
        state: SegmentState::Quarantined,
    }
}
