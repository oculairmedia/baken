use std::collections::{BTreeMap, BTreeSet};
use std::ops::Bound;

use core_proto::ConversationId;

use super::{MemoryTxn, fits_i64};
use crate::error::StoreError;
use crate::feed::{FeedJournal, FeedRow};
use crate::ids::EntryHash;

impl FeedJournal for MemoryTxn<'_> {
    fn feed_rows(
        &self,
        conversation_id: &ConversationId,
        after: Option<u64>,
        limit: usize,
    ) -> Result<Vec<FeedRow>, StoreError> {
        let start = match after {
            Some(seq) => Bound::Excluded((conversation_id.clone(), seq)),
            None => Bound::Included((conversation_id.clone(), 0)),
        };
        let end = Bound::Included((conversation_id.clone(), u64::MAX));
        Ok(self
            .state
            .feed
            .range((start, end))
            .take(limit)
            .map(|((conversation, seq), hash)| FeedRow {
                conversation_id: conversation.clone(),
                feed_seq: *seq,
                entry_hash: *hash,
            })
            .collect())
    }

    fn feed_rows_by_entry(
        &self,
        entries: &BTreeSet<EntryHash>,
    ) -> Result<BTreeMap<EntryHash, FeedRow>, StoreError> {
        let mut found = BTreeMap::new();
        if entries.is_empty() {
            return Ok(found);
        }
        for ((conversation, seq), hash) in &self.state.feed {
            if !entries.contains(hash) {
                continue;
            }
            let row = FeedRow {
                conversation_id: conversation.clone(),
                feed_seq: *seq,
                entry_hash: *hash,
            };
            if found.insert(*hash, row).is_some() {
                return Err(StoreError::Corrupt("ambiguous feed entry mapping".into()));
            }
        }
        Ok(found)
    }

    fn feed_head(&self, conversation_id: &ConversationId) -> Result<Option<u64>, StoreError> {
        Ok(self
            .state
            .feed
            .range((conversation_id.clone(), 0)..=(conversation_id.clone(), u64::MAX))
            .next_back()
            .map(|((_, seq), _)| *seq))
    }

    fn put_feed_row(&mut self, row: &FeedRow) -> Result<(), StoreError> {
        fits_i64(row.feed_seq, "feed seq")?;
        self.state_mut()
            .feed
            .insert((row.conversation_id.clone(), row.feed_seq), row.entry_hash);
        Ok(())
    }

    fn delete_feed_row(
        &mut self,
        conversation_id: &ConversationId,
        feed_seq: u64,
    ) -> Result<bool, StoreError> {
        let key = (conversation_id.clone(), feed_seq);
        if !self.state.feed.contains_key(&key) {
            return Ok(false);
        }
        Ok(self.state_mut().feed.remove(&key).is_some())
    }

    fn truncate_feed_after(
        &mut self,
        conversation_id: &ConversationId,
        feed_seq: u64,
    ) -> Result<u64, StoreError> {
        let doomed: Vec<(ConversationId, u64)> = self
            .state
            .feed
            .range((
                Bound::Excluded((conversation_id.clone(), feed_seq)),
                Bound::Included((conversation_id.clone(), u64::MAX)),
            ))
            .map(|(key, _)| key.clone())
            .collect();
        if doomed.is_empty() {
            return Ok(0);
        }
        let state = self.state_mut();
        for key in &doomed {
            state.feed.remove(key);
        }
        Ok(doomed.len() as u64)
    }
}
