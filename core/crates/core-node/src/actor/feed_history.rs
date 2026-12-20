//! Rebuild the feed journal on replicas and recover the signed feed heads
//! used to allocate sequences when attaching the holder.

use std::collections::{BTreeMap, BTreeSet};

use core_log::AgentLog;
use core_log::payload::{Payload, kind};
use core_placement::PlacementRecord;
use core_proto::ConversationId;
use core_store::{EntryHash, FeedRow, LogId, PayloadState, Store, StoreError, StoredEntry, Txn};

use super::Actor;
use super::fenced_projection::{self, Failure};
use crate::node::{Inner, NodeError};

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

fn history_payload(txn: &dyn Txn, entry: &StoredEntry) -> Result<Option<Payload>, Failure> {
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
) -> Result<(), Failure> {
    let mut retired = BTreeSet::new();
    for hash in divergences.iter().flat_map(|d| &d.tail) {
        let entry = txn.entry(hash)?.ok_or(Failure::Invalid)?;
        if entry.log_id != log_id || entry.entry_hash != *hash {
            return Err(Failure::Invalid);
        }
        if entry.kind != kind::FEED_APPEND {
            continue;
        }
        discard_row(txn, &entry, &mut retired)?;
    }
    for row in txn.feed_rows_by_entry(&retired)?.values() {
        txn.delete_feed_row(&row.conversation_id, row.feed_seq)?;
    }
    Ok(())
}

fn discard_row(
    txn: &mut dyn Txn,
    entry: &StoredEntry,
    retired: &mut BTreeSet<EntryHash>,
) -> Result<(), Failure> {
    match history_payload(txn, entry) {
        Ok(Some(payload)) => {
            let row = feed_row(entry.entry_hash, &payload).ok_or(Failure::Invalid)?;
            if indexed_hash(txn, &row)? == Some(entry.entry_hash) {
                txn.delete_feed_row(&row.conversation_id, row.feed_seq)?;
            }
        }
        // This row may have been compacted while it still belonged to the active line.
        // The verified losing header identifies its exact mapping without the body.
        Ok(None) | Err(Failure::Missing(_)) => {
            retired.insert(entry.entry_hash);
        }
        Err(error) => return Err(error),
    }
    Ok(())
}

fn retained_rows(
    txn: &dyn Txn,
    line: &[StoredEntry],
) -> Result<BTreeMap<EntryHash, FeedRow>, StoreError> {
    let pruned = line
        .iter()
        .rev()
        .take_while(|entry| entry.kind != kind::CHECKPOINT)
        .filter(|entry| {
            entry.kind == kind::FEED_APPEND && entry.payload_state == PayloadState::Pruned
        })
        .map(|entry| entry.entry_hash)
        .collect();
    txn.feed_rows_by_entry(&pruned)
}

#[derive(Default)]
pub(super) struct HolderSeed {
    pub(super) payloads: Vec<Payload>,
    pub(super) feed_heads: BTreeMap<ConversationId, u64>,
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
    ) -> Result<(), Failure> {
        use Failure::Invalid;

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

    fn replay(
        &mut self,
        txn: &mut dyn Txn,
        entry: &StoredEntry,
        retained: &BTreeMap<EntryHash, FeedRow>,
    ) -> Result<(), Failure> {
        let Some(payload) = history_payload(txn, entry)? else {
            if entry.kind == kind::FEED_APPEND {
                self.retained_prune(retained.get(&entry.entry_hash));
            }
            return Ok(());
        };
        if let Some(row) = feed_row(entry.entry_hash, &payload) {
            self.advance(&row.conversation_id, row.feed_seq, true)?;
            index_row(txn, &row)?;
        } else if let Payload::Checkpoint(checkpoint) = &payload {
            for (conversation, seq) in &checkpoint.feed_heads {
                self.advance(conversation, *seq, false)?;
            }
        }
        self.payloads.push(payload);
        Ok(())
    }

    /// Rebuild the derived index from the same verified snapshot that seeds the
    /// exporter. A missing blob or failed upsert rolls the entire repair back.
    pub(super) fn recover<S: Store + 'static>(
        inner: &Inner<S>,
        record: &PlacementRecord,
    ) -> Result<Option<Self>, NodeError> {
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
            let retained = retained_rows(txn, &line)?;
            let mut seed = Self::default();
            for entry in line {
                seed.replay(txn, &entry, &retained)?;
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

impl<S: Store + 'static> Actor<S> {
    /// Reclassify losing rows and index the new line in one snapshot. A replica
    /// need not become the holder before it can serve the corrected journal.
    pub(super) fn index_feed(&self) -> Result<(), Failure> {
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        self.inner.store.write(|txn| {
            let analysis = log.analyze(&*txn)?;
            discard_divergent_rows(txn, self.log_id, &analysis.divergences)?;
            for entry in analysis.line {
                if entry.kind == kind::FEED_APPEND && entry.payload_state == PayloadState::Stored {
                    let payload = history_payload(txn, &entry)?.ok_or(Failure::Invalid)?;
                    let row = feed_row(entry.entry_hash, &payload).ok_or(Failure::Invalid)?;
                    index_row(txn, &row)?;
                }
            }
            Ok(())
        })
    }
}

#[cfg(test)]
mod feed_tests {
    use super::{ConversationId, Failure, HolderSeed};

    #[test]
    fn a_checkpoint_cannot_claim_more_positions_than_were_pruned() {
        let mut seed = HolderSeed::default();
        let id = ConversationId::new("thread");
        seed.retained_prune(None);
        assert!(matches!(seed.advance(&id, 2, false), Err(Failure::Invalid)));
        assert_eq!(seed.unassigned_prunes, 1);
    }

    #[test]
    fn a_signed_append_accounts_for_the_gap_but_not_its_own_position() {
        let mut seed = HolderSeed::default();
        let id = ConversationId::new("thread");
        seed.retained_prune(None);
        assert!(seed.advance(&id, 2, true).is_ok());
        assert_eq!(seed.unassigned_prunes, 0);
        assert_eq!(seed.feed_heads.get(&id), Some(&2));
    }
}
