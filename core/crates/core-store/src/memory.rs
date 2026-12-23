//! The in-memory [`Store`]: for tests, the simulator and the wasm client, which is not a store
//! node and keeps nothing across restarts.
//!
//! A write transaction works on a copy of the state and swaps it in on success, so a failed
//! closure leaves nothing behind. Blobs are shared between copies, so the copy costs the index
//! sizes, not the payload bytes.

mod bindings;
mod blob;
mod feed;
mod kv;
mod log;
mod membership;
mod registry;

use std::borrow::Cow;
use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, PoisonError};

use core_proto::{ConversationId, Epoch};

use self::bindings::MemoryBindings;
use crate::bindings::BindingsStore;
use crate::error::StoreError;
use crate::ids::{BlobHash, DivergenceId, DocId, EntryHash, LogId, OpId};
use crate::kv::Namespace;
use crate::log::{DivergenceRecord, MissingCursor, Placement, Segment, StoredEntry, VotePromise};
use crate::membership::StoredOp;
use crate::registry::CatalogDoc;
use crate::{SCHEMA_VERSION, Store, Txn};

#[derive(Clone, Default)]
struct State {
    entries: BTreeMap<EntryHash, StoredEntry>,
    by_seq: BTreeSet<(LogId, u64, EntryHash)>,
    by_segment: BTreeSet<(LogId, Epoch, u64, EntryHash)>,
    missing: BTreeSet<MissingCursor>,
    blobs: BTreeMap<BlobHash, Arc<[u8]>>,
    segments: BTreeMap<(LogId, Epoch), Segment>,
    placements: BTreeMap<LogId, Placement>,
    divergences: BTreeMap<DivergenceId, DivergenceRecord>,
    promises: BTreeMap<LogId, VotePromise>,
    ops: BTreeMap<OpId, StoredOp>,
    docs: BTreeMap<DocId, CatalogDoc>,
    feed: BTreeMap<(ConversationId, u64), EntryHash>,
    kv: BTreeMap<(Namespace, Vec<u8>), Vec<u8>>,
}

/// A [`Store`] held entirely in memory.
///
/// Writers are serialized; a read (also one made from inside a write closure) sees the last
/// committed state, as with a WAL database.
#[derive(Default)]
pub struct MemoryStore {
    writer: Mutex<()>,
    state: Mutex<Arc<State>>,
    bindings: MemoryBindings,
    entry_reads: Option<AtomicUsize>,
}

impl MemoryStore {
    /// An empty store.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// An empty store that counts entry lookup calls for diagnostics.
    #[must_use]
    pub fn counting_entries() -> Self {
        Self {
            entry_reads: Some(AtomicUsize::new(0)),
            ..Self::default()
        }
    }

    /// The number of entry lookup calls since construction.
    #[must_use]
    pub fn entry_reads(&self) -> usize {
        self.entry_reads
            .as_ref()
            .map_or(0, |reads| reads.load(Ordering::Relaxed))
    }

    /// A copy of the committed state, as a backup taken now would hold it. Later writes to either
    /// store do not reach the other. Bindings are node-local and are not copied.
    #[must_use]
    pub fn backup(&self) -> Self {
        Self {
            writer: Mutex::new(()),
            state: Mutex::new(self.snapshot()),
            bindings: MemoryBindings::default(),
            entry_reads: None,
        }
    }

    /// The last committed state. A panic elsewhere never leaves a half-applied state behind (a
    /// write swaps in a whole new state), so a poisoned lock is safe to take over.
    fn snapshot(&self) -> Arc<State> {
        Arc::clone(&self.state.lock().unwrap_or_else(PoisonError::into_inner))
    }
}

impl Store for MemoryStore {
    fn read<T, E: From<StoreError>>(
        &self,
        f: impl FnOnce(&dyn Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        let snapshot = self.snapshot();
        let txn = MemoryTxn {
            state: Cow::Borrowed(&*snapshot),
            entry_reads: self.entry_reads.as_ref(),
        };
        f(&txn)
    }

    fn write<T, E: From<StoreError>>(
        &self,
        f: impl FnOnce(&mut dyn Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        let _writer = self.writer.lock().unwrap_or_else(PoisonError::into_inner);
        let snapshot = self.snapshot();
        let mut txn = MemoryTxn {
            state: Cow::Borrowed(&*snapshot),
            entry_reads: self.entry_reads.as_ref(),
        };
        let value = f(&mut txn)?;
        if let Cow::Owned(next) = txn.state {
            *self.state.lock().unwrap_or_else(PoisonError::into_inner) = Arc::new(next);
        }
        Ok(value)
    }

    fn bindings(&self) -> &dyn BindingsStore {
        &self.bindings
    }

    fn schema_version(&self) -> u32 {
        SCHEMA_VERSION
    }
}

/// One transaction over a [`MemoryStore`].
struct MemoryTxn<'a> {
    state: Cow<'a, State>,
    entry_reads: Option<&'a AtomicUsize>,
}

impl MemoryTxn<'_> {
    fn state_mut(&mut self) -> &mut State {
        self.state.to_mut()
    }
}

fn fits_i64(value: u64, what: &str) -> Result<(), StoreError> {
    i64::try_from(value)
        .map(|_| ())
        .map_err(|_| StoreError::Invalid(format!("{what} exceeds i64::MAX")))
}
