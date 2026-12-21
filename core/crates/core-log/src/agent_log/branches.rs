//! Off-line roots and divergent tails relative to one canonical branch.
use super::{LogError, recorded_on_line, tail_head};
use crate::divergence::{Divergence, DivergenceInputs};
use crate::value::Pos;
use core_proto::{AgentId, Epoch};
use core_store::{EntryHash, LogId, LogStore, StoredEntry};
use std::collections::{BTreeMap, BTreeSet};

pub(super) struct Branch<'a> {
    pub(super) log_id: LogId,
    pub(super) agent: &'a AgentId,
    pub(super) line: &'a [StoredEntry],
    pub(super) on_line: &'a BTreeSet<EntryHash>,
}

impl Branch<'_> {
    pub(super) fn divergences<'e, S: LogStore + ?Sized>(
        &self,
        store: &S,
        epochs: impl Iterator<Item = &'e Epoch>,
    ) -> Result<Vec<Divergence>, LogError> {
        let recorded = recorded_on_line(store, self.line)?;
        let off = self.off_line(store, epochs)?;
        let tails = self.tails(&off);
        let mut by_id: BTreeMap<core_store::DivergenceId, Divergence> = BTreeMap::new();
        for (root_hash, members) in tails {
            let Some(inputs) = self.inputs(&off[&root_hash]) else {
                continue;
            };
            let mut tail: Vec<(u64, EntryHash)> =
                members.iter().map(|e| (e.seq, e.entry_hash)).collect();
            tail.sort();
            let id = inputs.id();
            match by_id.get_mut(&id) {
                Some(existing) => {
                    merge_tail(existing, tail, &off);
                }
                None => {
                    by_id.insert(
                        id,
                        Divergence {
                            inputs,
                            tail_head: tail_head(&tail),
                            tail: tail.iter().map(|(_, h)| *h).collect(),
                            recorded_entry: recorded.get(&id).copied(),
                        },
                    );
                }
            }
        }
        Ok(by_id.into_values().collect())
    }

    fn off_line<'e, S: LogStore + ?Sized>(
        &self,
        store: &S,
        epochs: impl Iterator<Item = &'e Epoch>,
    ) -> Result<BTreeMap<EntryHash, StoredEntry>, LogError> {
        let mut off: BTreeMap<EntryHash, StoredEntry> = BTreeMap::new();
        for epoch in epochs {
            for entry in store.segment_entries(&self.log_id, epoch, 0, usize::MAX)? {
                if !self.on_line.contains(&entry.entry_hash) {
                    off.insert(entry.entry_hash, entry);
                }
            }
        }
        Ok(off)
    }
    fn inputs(&self, root: &StoredEntry) -> Option<DivergenceInputs> {
        let line = self.line;
        let fork_seq = root.seq - 1;
        let (Some(fork), Some(winner)) = (
            line.get(usize::try_from(fork_seq).unwrap_or(usize::MAX)),
            line.get(usize::try_from(root.seq).unwrap_or(usize::MAX)),
        ) else {
            return None;
        };
        let mut competing = [root.entry_hash, winner.entry_hash];
        competing.sort();
        let inputs = DivergenceInputs {
            log_id: self.log_id,
            agent_id: self.agent.clone(),
            fork_epoch: fork.epoch,
            fork: Pos {
                seq: fork.seq,
                hash: fork.entry_hash,
            },
            competing,
            stranded_epoch: root.epoch,
            winning_epoch: winner.epoch,
            equivocation: root.epoch == winner.epoch,
        };
        Some(inputs)
    }
    fn tails<'a>(
        &self,
        off: &'a BTreeMap<EntryHash, StoredEntry>,
    ) -> BTreeMap<EntryHash, Vec<&'a StoredEntry>> {
        let mut root_of = BTreeMap::new();
        for hash in off.keys() {
            self.trace_root(*hash, off, &mut root_of);
        }
        let mut tails: BTreeMap<EntryHash, Vec<&StoredEntry>> = BTreeMap::new();
        for (hash, root) in &root_of {
            if let Some(root) = root {
                tails.entry(*root).or_default().push(&off[hash]);
            }
        }
        tails
    }
    // Memoize each entry's first ancestor whose parent is on the canonical line.
    fn trace_root(
        &self,
        hash: EntryHash,
        off: &BTreeMap<EntryHash, StoredEntry>,
        root_of: &mut BTreeMap<EntryHash, Option<EntryHash>>,
    ) {
        let mut path = Vec::new();
        let mut cursor = hash;
        let root = loop {
            if let Some(known) = root_of.get(&cursor) {
                break *known;
            }
            let Some(entry) = off.get(&cursor) else {
                break None;
            };
            path.push(cursor);
            if entry.seq > 0 && self.on_line.contains(&entry.prev) {
                break Some(cursor);
            }
            if entry.seq == 0 {
                break None;
            }
            cursor = entry.prev;
        };
        for step in path {
            root_of.insert(step, root);
        }
    }
}
fn merge_tail(
    existing: &mut Divergence,
    tail: Vec<(u64, EntryHash)>,
    off: &BTreeMap<EntryHash, StoredEntry>,
) {
    // A second divergent entry of the same stranded epoch at the same fork: one
    // divergence; the lower root hash names it. Roots are visited in ascending
    // hash order, so the first one already is the lower.
    let mut all: Vec<(u64, EntryHash)> = existing
        .tail
        .iter()
        .map(|h| (off[h].seq, *h))
        .chain(tail)
        .collect();
    all.sort();
    existing.tail = all.iter().map(|(_, h)| *h).collect();
    existing.tail_head = tail_head(&all);
}
