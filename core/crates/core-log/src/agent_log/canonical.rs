//! Validate segment ancestry and claims, then ratify backwards before choosing the tip.
use super::branches::Branch;
use super::{AgentLog, Analysis, LogError, PlacementTip, find_open, load_payload};
use crate::EPOCH_N_MAX_STEP;
use crate::header::SignedEntry;
use crate::judge::{ClaimContext, ClaimJudge};
use crate::payload::{EpochOpen, EpochSeal, Payload, kind};
use crate::value::Pos;
use core_proto::Epoch;
use core_store::{
    EntryHash, LogStore, PlacementState, Segment, SegmentState, StoreError, StoredEntry,
};
use std::collections::{BTreeMap, BTreeSet};

struct Info {
    row: Segment,
    open: StoredEntry,
    payload: Option<EpochOpen>,
    parent_epoch: Option<Epoch>,
    line_ok: bool,
    claim_ok: bool,
    valid: bool,
}
impl Info {
    fn classification(
        &self,
        canonical: bool,
        head: &StoredEntry,
        on_line: &BTreeSet<EntryHash>,
    ) -> SegmentState {
        if canonical {
            if head.kind == kind::EPOCH_SEAL {
                SegmentState::Sealed
            } else {
                SegmentState::Open
            }
        } else if on_line.contains(&self.open.entry_hash) {
            SegmentState::CanonicalAncestor
        } else if !self.line_ok {
            SegmentState::Invalid
        } else if self.payload.is_none() {
            SegmentState::Quarantined
        } else {
            SegmentState::Divergent
        }
    }
}

impl<J: ClaimJudge + ?Sized> AgentLog<'_, J> {
    /// Analyzes the log without writing: validity and ratification of every segment (C1 §5.3),
    /// the canonical segment and line, the placement state, segment classification and every
    /// divergence relative to the canonical line (C1 §3.8). A pure function of the stored entries
    /// and the judge.
    ///
    /// # Errors
    ///
    /// A store error.
    #[allow(clippy::too_many_lines)]
    pub fn analyze<S: LogStore + ?Sized>(&self, store: &S) -> Result<Analysis, LogError> {
        let mut infos = self.inspect_segments(store)?;
        ratify(&mut infos);
        let mut analysis = Analysis::default();
        let Some((&canonical, canonical_info)) = infos.iter().rev().find(|(_, i)| i.valid) else {
            analysis.segments = infos.into_values().map(|i| i.row).collect();
            return Ok(analysis);
        };
        let line = canonical_path(store, canonical_info)?;
        let agent_id = genesis_agent(store, &line[0])?;
        let head = &line[line.len() - 1];
        let placement_state = self.placement_state(store, canonical, head)?;
        let on_line: BTreeSet<EntryHash> = line.iter().map(|e| e.entry_hash).collect();
        for (epoch, info) in &infos {
            let mut row = info.row.clone();
            row.state = info.classification(*epoch == canonical, head, &on_line);
            analysis.segments.push(row);
        }
        if let Some(agent) = &agent_id {
            let branch = Branch {
                log_id: self.log_id,
                agent,
                line: &line,
                on_line: &on_line,
            };
            analysis.divergences = branch.divergences(store, infos.keys())?;
        }
        analysis.agent_id = agent_id;
        analysis.canonical = Some(canonical);
        analysis.placement_state = Some(placement_state);
        analysis.line = line;
        Ok(analysis)
    }

    /// Reads the current placement without loading the canonical line when there is one genesis.
    ///
    /// Entries are stored only after their parents, so a single seq-zero entry is the root of
    /// every head in an intact log. With zero or multiple roots, use the full analysis to recover
    /// the exact root (including its payload availability) or detect an unreachable genesis.
    /// This fast path does not detect mid-line holes in a damaged store. Use [`Self::analyze`]
    /// or [`Self::evaluate`] for recovery and [`Self::canonical_line`] for materialization.
    ///
    /// # Errors
    ///
    /// A store error, including a missing canonical head.
    pub fn placement_tip<S: LogStore + ?Sized>(
        &self,
        store: &S,
    ) -> Result<Option<PlacementTip>, LogError> {
        let roots = store.entries_at(&self.log_id, 0)?;
        let [genesis] = roots.as_slice() else {
            let analysis = self.analyze(store)?;
            let (Some(agent_id), Some(epoch), Some(state), Some(head)) = (
                analysis.agent_id,
                analysis.canonical,
                analysis.placement_state,
                analysis.line.last(),
            ) else {
                return Ok(None);
            };
            return Ok(Some(PlacementTip {
                agent_id,
                epoch,
                state,
                tip: Pos {
                    seq: head.seq,
                    hash: head.entry_hash,
                },
            }));
        };
        let mut infos = self.inspect_segments(store)?;
        ratify(&mut infos);
        let Some((&epoch, info)) = infos.iter().rev().find(|(_, info)| info.valid) else {
            return Ok(None);
        };
        let head = store
            .entry(&info.row.head_hash)?
            .ok_or_else(|| StoreError::Corrupt("canonical line does not reach genesis".into()))?;
        let agent_id = genesis_agent(store, genesis)?;
        let state = self.placement_state(store, epoch, &head)?;
        Ok(agent_id.map(|agent_id| PlacementTip {
            agent_id,
            epoch,
            state,
            tip: Pos {
                seq: head.seq,
                hash: head.entry_hash,
            },
        }))
    }

    fn inspect_segments<S: LogStore + ?Sized>(
        &self,
        store: &S,
    ) -> Result<BTreeMap<Epoch, Info>, LogError> {
        let mut infos: BTreeMap<Epoch, Info> = BTreeMap::new();
        for row in store.segments(&self.log_id)? {
            let Some(open) = find_open(store, &row)? else {
                continue;
            };
            let payload = match load_payload(store, &open)? {
                Some(Payload::EpochOpen(payload)) => Some(payload),
                _ => None,
            };
            let parent = match row.parent {
                Some(hash) => store.entry(&hash)?,
                None => None,
            };
            let line_ok = valid_ancestry(&row, &open, parent.as_ref(), &infos);
            let claim_ok =
                line_ok && self.claim_valid(store, &open, (payload.as_ref(), parent.as_ref()))?;
            infos.insert(
                row.epoch,
                Info {
                    parent_epoch: parent.as_ref().map(|p| p.epoch),
                    row,
                    open,
                    payload,
                    line_ok,
                    claim_ok,
                    valid: false,
                },
            );
        }
        Ok(infos)
    }
    fn claim_valid<S: LogStore + ?Sized>(
        &self,
        store: &S,
        open: &StoredEntry,
        inputs: (Option<&EpochOpen>, Option<&StoredEntry>),
    ) -> Result<bool, LogError> {
        let (Some(open_payload), parent) = inputs else {
            return Ok(false);
        };
        let signed = SignedEntry::from_stored(open)?;
        let parent_payload = match parent {
            Some(p) => load_payload(store, p)?,
            None => None,
        };
        Ok(self.judge.claim_valid(&ClaimContext {
            log_id: self.log_id,
            open: &signed,
            payload: open_payload,
            parent,
            parent_payload: parent_payload.as_ref(),
        }))
    }
    fn placement_state<S: LogStore + ?Sized>(
        &self,
        store: &S,
        canonical: Epoch,
        head: &StoredEntry,
    ) -> Result<PlacementState, LogError> {
        let max_n = store.max_n_seen(&self.log_id)?.unwrap_or(0);
        if max_n > canonical.n {
            return Ok(PlacementState::SupersededUnknown);
        }
        head_state(store, head)
    }
}
fn head_state<S: LogStore + ?Sized>(
    store: &S,
    head: &StoredEntry,
) -> Result<PlacementState, LogError> {
    let placement_state = if head.kind == kind::EPOCH_SEAL {
        match load_payload(store, head)? {
            Some(Payload::EpochSeal(EpochSeal {
                next_epoch: Some(next),
                ..
            })) => PlacementState::SealedTo(next),
            _ => PlacementState::Placeless,
        }
    } else {
        PlacementState::Active
    };
    Ok(placement_state)
}
fn genesis_agent<S: LogStore + ?Sized>(
    store: &S,
    genesis: &StoredEntry,
) -> Result<Option<core_proto::AgentId>, LogError> {
    let agent_id = match load_payload(store, genesis)? {
        Some(Payload::EpochOpen(open)) => open.agent_id,
        _ => None,
    };
    Ok(agent_id)
}
fn valid_ancestry(
    row: &Segment,
    open: &StoredEntry,
    parent: Option<&StoredEntry>,
    infos: &BTreeMap<Epoch, Info>,
) -> bool {
    let structural = match parent {
        None => row.start_seq == 0 && open.epoch.n == 1,
        Some(p) => open.epoch.n > p.epoch.n && open.epoch.n <= p.epoch.n + EPOCH_N_MAX_STEP,
    };
    let parent_ok = parent
        .as_ref()
        .is_none_or(|p| infos.get(&p.epoch).is_some_and(|i| i.line_ok));
    structural && parent_ok
}

fn ratify(infos: &mut BTreeMap<Epoch, Info>) {
    let mut ratified = BTreeSet::new();
    for (epoch, info) in infos.iter_mut().rev() {
        info.valid = info.line_ok && (info.claim_ok || ratified.contains(epoch));
        if info.valid
            && let Some(parent) = info.parent_epoch
        {
            ratified.insert(parent);
        }
    }
}
fn canonical_path<S: LogStore + ?Sized>(
    store: &S,
    canonical_info: &Info,
) -> Result<Vec<StoredEntry>, LogError> {
    // The canonical line, from the canonical segment's head back to genesis.
    let mut line = Vec::new();
    let mut cursor = store.entry(&canonical_info.row.head_hash)?;
    while let Some(entry) = cursor {
        let prev = entry.prev;
        let at_genesis = entry.seq == 0;
        line.push(entry);
        if at_genesis {
            break;
        }
        cursor = store.entry(&prev)?;
    }
    line.reverse();
    if line.first().is_none_or(|e| e.seq != 0) {
        return Err(StoreError::Corrupt("canonical line does not reach genesis".into()).into());
    }
    Ok(line)
}
