//! Control-first transmission with shared per-log and per-connection credit.
use super::{Cursor, Sent, Session};
use crate::header::SIGNED_LEN;
use crate::wire::{Message, WirePayload};
use crate::{
    MAX_BATCH_BYTES, MAX_BATCH_ENTRIES, MAX_INLINE_PAYLOAD, UNACKED_PER_CONN, UNACKED_PER_LOG,
};
use core_store::{LogId, LogStore, PayloadState, StoreError, StoredEntry};
use std::collections::VecDeque;

struct Batch {
    log_id: LogId,
    budget: usize,
    bytes: usize,
    entries: Vec<(Vec<u8>, WirePayload)>,
}

impl Batch {
    fn new(log_id: LogId, budget: usize) -> Self {
        Self {
            log_id,
            budget,
            bytes: 0,
            entries: Vec::new(),
        }
    }

    fn finish(self) -> Option<Message> {
        (!self.entries.is_empty()).then_some(Message::Entries {
            log_id: self.log_id,
            entries: self.entries,
        })
    }

    // The first item can exceed the remaining credit: otherwise it could stall forever.
    fn fits(&self, size: usize) -> bool {
        let within_limits =
            self.bytes + size <= self.budget && self.entries.len() < MAX_BATCH_ENTRIES;
        self.entries.is_empty() || within_limits
    }
}

impl Session {
    /// The next message to send, if any: control frames first, then live tails, then catch-up,
    /// within the credit (`UNACKED_PER_LOG`, `UNACKED_PER_CONN`).
    ///
    /// # Errors
    ///
    /// A store error.
    pub fn poll_transmit<S: LogStore + ?Sized>(
        &mut self,
        store: &S,
        now_ms: u64,
    ) -> Result<Option<Message>, StoreError> {
        let next = self.next_frame(store, now_ms)?;
        if next.is_some() {
            self.last_sent_ms = now_ms;
        }
        Ok(next)
    }

    fn next_control(&mut self) -> Option<Message> {
        let message = self.control.pop_front()?;
        if let Message::Want {
            log_id, live: true, ..
        } = &message
        {
            self.subscribed.insert(*log_id);
        }
        Some(message)
    }

    fn next_frame<S: LogStore + ?Sized>(
        &mut self,
        store: &S,
        now_ms: u64,
    ) -> Result<Option<Message>, StoreError> {
        if let Some(message) = self.next_control() {
            return Ok(Some(message));
        }
        if self.peer.is_none() || self.closing {
            return Ok(None);
        }
        let logs: Vec<LogId> = self
            .live_queue
            .iter()
            .filter(|(_, q)| !q.is_empty())
            .map(|(l, _)| *l)
            .collect();
        for log_id in logs {
            let budget = self.budget(&log_id);
            if budget == 0 {
                self.over_budget_since.entry(log_id).or_insert(now_ms);
                continue;
            }
            self.over_budget_since.remove(&log_id);
            if let Some(frame) = self.live_batch(store, Batch::new(log_id, budget))? {
                return Ok(Some(frame));
            }
        }
        self.catch_up(store)
    }

    fn live_batch<S: LogStore + ?Sized>(
        &mut self,
        store: &S,
        mut batch: Batch,
    ) -> Result<Option<Message>, StoreError> {
        let log_id = batch.log_id;
        while let Some(hash) = self
            .live_queue
            .get_mut(&log_id)
            .and_then(VecDeque::pop_front)
        {
            let Some(entry) = store.entry(&hash)? else {
                continue;
            };
            if !self.try_send(store, &mut batch, &entry)? {
                self.live_queue.entry(log_id).or_default().push_front(hash);
                break;
            }
        }
        Ok(batch.finish())
    }

    fn catch_up<S: LogStore + ?Sized>(&mut self, store: &S) -> Result<Option<Message>, StoreError> {
        for _ in 0..self.cursors.len() {
            let Some(mut cursor) = self.cursors.pop_front() else {
                break;
            };
            let budget = self.budget(&cursor.log_id);
            if budget == 0 {
                self.cursors.push_back(cursor);
                continue;
            }
            if let Some(frame) = self.cursor_batch(store, &mut cursor, budget)? {
                // Keep the cursor until a later poll finds nothing more.
                self.cursors.push_back(cursor);
                return Ok(Some(frame));
            }
        }
        Ok(None)
    }

    fn cursor_batch<S: LogStore + ?Sized>(
        &mut self,
        store: &S,
        cursor: &mut Cursor,
        budget: usize,
    ) -> Result<Option<Message>, StoreError> {
        let rows = store.segment_entries(
            &cursor.log_id,
            &cursor.epoch,
            cursor.from_seq,
            MAX_BATCH_ENTRIES + cursor.sent.len() + 1,
        )?;
        let mut batch = Batch::new(cursor.log_id, budget);
        for entry in rows {
            if cursor.sent.contains(&entry.entry_hash) {
                continue;
            }
            if !self.try_send(store, &mut batch, &entry)? {
                break;
            }
            if entry.seq > cursor.from_seq {
                cursor.sent.clear();
                cursor.from_seq = entry.seq;
            }
            cursor.sent.insert(entry.entry_hash);
        }
        Ok(batch.finish())
    }

    fn try_send<S: LogStore + ?Sized>(
        &mut self,
        store: &S,
        batch: &mut Batch,
        entry: &StoredEntry,
    ) -> Result<bool, StoreError> {
        let (item, bytes) = wire_entry(store, entry)?;
        if !batch.fits(bytes) {
            return Ok(false);
        }
        batch.bytes += bytes;
        batch.entries.push(item);
        self.unacked.entry(batch.log_id).or_default().push(Sent {
            epoch: entry.epoch,
            seq: entry.seq,
            bytes,
        });
        self.unacked_total += bytes;
        Ok(true)
    }
    pub(super) fn budget(&self, log_id: &LogId) -> usize {
        let log: usize = self
            .unacked
            .get(log_id)
            .map_or(0, |s| s.iter().map(|x| x.bytes).sum());
        let per_log = UNACKED_PER_LOG.saturating_sub(log);
        let per_conn = UNACKED_PER_CONN.saturating_sub(self.unacked_total);
        per_log.min(per_conn).min(MAX_BATCH_BYTES)
    }
}
fn wire_entry<S: LogStore + ?Sized>(
    store: &S,
    entry: &core_store::StoredEntry,
) -> Result<((Vec<u8>, WirePayload), usize), StoreError> {
    let mut signed = entry.header.clone();
    signed.extend_from_slice(&entry.signature);
    let payload = match entry.payload_state {
        PayloadState::Stored if entry.payload_len <= MAX_INLINE_PAYLOAD as u64 => store
            .blob(&entry.payload_hash)?
            .map_or(WirePayload::ByHash, WirePayload::Inline),
        PayloadState::Pruned => WirePayload::Pruned,
        _ => WirePayload::ByHash,
    };
    let size = SIGNED_LEN
        + 16
        + match &payload {
            WirePayload::Inline(bytes) => bytes.len(),
            _ => 0,
        };
    Ok(((signed, payload), size))
}
