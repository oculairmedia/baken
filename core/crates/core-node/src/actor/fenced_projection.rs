//! Verified payloads for a holder's divergence entry (log-v1 sections 8.4 and 10).
use core_log::fold::StateFold;
use core_log::hashes::payload_hash;
use core_log::payload::{DivergencePayload, kind};
use core_log::{Divergence, DivergenceProjection, LogError, Payload, Pos, SignedEntry};
use core_projection::diff_lines;
use core_store::{EntryHash, LogStore, PayloadState, StoreError, StoredEntry};

#[derive(Debug, thiserror::Error)]
pub(super) enum Failure {
    #[error("waiting for a log entry or its payload")]
    Missing(EntryHash),
    #[error("invalid divergence input")]
    Invalid,
    #[error(transparent)]
    Store(#[from] StoreError),
    #[error(transparent)]
    Log(#[from] LogError),
}

/// The canonical prefix and every branch of the stranded tail come from a single
/// analysis. Never substitute a partial diff for missing bytes.
pub(super) fn recording_update<S: LogStore + ?Sized>(
    store: &S,
    line: &[StoredEntry],
    divergence: &Divergence,
) -> Result<Option<DivergenceProjection>, Failure> {
    let fork = divergence.inputs.fork;
    let prefix = &line[..line.partition_point(|entry| entry.seq <= fork.seq)];
    if prefix
        .last()
        .is_none_or(|entry| entry.entry_hash != fork.hash)
    {
        return Err(Failure::Invalid);
    }
    let tail = divergent_payloads(store, divergence)?;
    let canonical = canonical_payloads(store, prefix)?;
    let projection = diff_lines(&divergence.inputs, &canonical, &tail, false);
    let proposed = divergence
        .inputs
        .to_payload(divergence.tail_head, &projection);
    Ok(needs_recording(store, line, divergence, &proposed)?.then_some(projection))
}

fn divergent_payloads<S: LogStore + ?Sized>(
    store: &S,
    divergence: &Divergence,
) -> Result<Vec<(Pos, Payload)>, Failure> {
    let mut tail = Vec::with_capacity(divergence.tail.len());
    for hash in &divergence.tail {
        let entry = store.entry(hash)?.ok_or(Failure::Missing(*hash))?;
        if entry.entry_hash != *hash || entry.log_id != divergence.inputs.log_id {
            return Err(Failure::Invalid);
        }
        let pos = Pos {
            seq: entry.seq,
            hash: *hash,
        };
        // Divergent tails retain every payload, even for a compactable kind.
        tail.push((pos, payload(store, &entry)?.ok_or(Failure::Invalid)?));
    }
    Ok(tail)
}

/// The index tracks the latest observed sequence even when its recording names
/// an older head. Check the newest signed recording on this line instead. A
/// missing payload could be a newer recording, so it must delay the decision.
fn needs_recording<S: LogStore + ?Sized>(
    store: &S,
    line: &[StoredEntry],
    divergence: &Divergence,
    proposed: &DivergencePayload,
) -> Result<bool, Failure> {
    for entry in line.iter().rev().filter(|e| e.kind == kind::DIVERGENCE) {
        let Some(Payload::Divergence(previous)) = payload(store, entry)? else {
            return Err(Failure::Invalid);
        };
        if previous.divergence_id != proposed.divergence_id {
            continue;
        }
        if previous.as_ref() == proposed {
            return Ok(false);
        }
        validate_replacement(store, &previous, proposed, divergence)?;
        return Ok(true);
    }
    Ok(true)
}

fn validate_replacement<S: LogStore + ?Sized>(
    store: &S,
    previous: &DivergencePayload,
    proposed: &DivergencePayload,
    divergence: &Divergence,
) -> Result<(), Failure> {
    // A holder catching up must never replace a longer recording with
    // its partial view. Equal heights can have different sibling hashes.
    let prior = previous.tail_head;
    let old_head = store
        .entry(&prior.hash)?
        .ok_or(Failure::Missing(prior.hash))?;
    if old_head.seq != prior.seq || !covers(previous, proposed, divergence) {
        return Err(Failure::Invalid);
    }
    Ok(())
}

/// A sibling can arrive behind an unchanged head. Keep its conversations and
/// refs, and only reconsider an uncertain action when we have its start.
fn covers(old: &DivergencePayload, new: &DivergencePayload, divergence: &Divergence) -> bool {
    same_fork(old, new)
        && !old.from_revoked
        && divergence.tail.contains(&old.tail_head.hash)
        && preserves_conversations(old, new)
        && old
            .memfs_branches
            .iter()
            .all(|r| new.memfs_branches.binary_search(r).is_ok())
        && old
            .uncertain
            .iter()
            .all(|a| divergence.tail.contains(&a.started_at.hash))
}

fn same_fork(old: &DivergencePayload, new: &DivergencePayload) -> bool {
    old.fork == new.fork && old.losing_epoch == new.losing_epoch && old.agent_id == new.agent_id
}

fn preserves_conversations(old: &DivergencePayload, new: &DivergencePayload) -> bool {
    old.conversations.iter().all(|prior| {
        new.conversations
            .binary_search_by(|current| {
                current
                    .conversation_id
                    .as_str()
                    .cmp(prior.conversation_id.as_str())
            })
            .is_ok()
    })
}

fn follows(parent: &StoredEntry, child: &StoredEntry) -> bool {
    let contiguous =
        parent.seq.checked_add(1) == Some(child.seq) && parent.entry_hash == child.prev;
    let boundary = (child.kind == kind::EPOCH_OPEN) == (child.epoch != parent.epoch);
    parent.log_id == child.log_id && contiguous && boundary
}

fn linked_prefix(prefix: &[StoredEntry]) -> bool {
    let genesis = prefix[0].seq == 0 && prefix[0].kind == kind::EPOCH_OPEN;
    genesis && prefix.windows(2).all(|pair| follows(&pair[0], &pair[1]))
}

/// R-61 proves the final manifest, but the fork may predate the replacement.
/// Only an in-prefix checkpoint after the last omitted put can certify this fold.
fn compaction_proof(prefix: &[StoredEntry]) -> Result<Option<EntryHash>, Failure> {
    let Some(pruned) = prefix.iter().rposition(|entry| {
        entry.kind == kind::FILE_PUT && entry.payload_state == PayloadState::Pruned
    }) else {
        return Ok(None);
    };
    let after = &prefix[pruned + 1..];
    let checkpoint = after
        .iter()
        .rposition(|entry| entry.kind == kind::CHECKPOINT)
        .ok_or(Failure::Invalid)?;
    let retained = after[..checkpoint]
        .iter()
        .any(|entry| entry.kind == kind::FILE_PUT);
    let anchored = linked_prefix(prefix) && retained;
    if !anchored || after[checkpoint].is_compactable() {
        return Err(Failure::Invalid);
    }
    Ok(Some(after[checkpoint].entry_hash))
}

fn verify_checkpoint(value: &Payload, fold: &StateFold) -> Result<(), Failure> {
    let Payload::Checkpoint(checkpoint) = value else {
        return Err(Failure::Invalid);
    };
    if checkpoint.store_format != core_log::allowlist::STORE_FORMAT || !fold.matches(checkpoint) {
        return Err(Failure::Invalid);
    }
    Ok(())
}

fn canonical_payloads<S: LogStore + ?Sized>(
    store: &S,
    prefix: &[StoredEntry],
) -> Result<Vec<Payload>, Failure> {
    let proof = compaction_proof(prefix)?;
    let mut canonical = Vec::new();
    let mut fold = StateFold::new();
    for entry in prefix {
        let Some(value) = payload(store, entry)? else {
            continue;
        };
        // diff_lines tolerates a bad fold. A signed recording must not.
        fold.apply(&value).map_err(|_| Failure::Invalid)?;
        if proof == Some(entry.entry_hash) {
            verify_checkpoint(&value, &fold)?;
        }
        canonical.push(value);
    }
    Ok(canonical)
}

/// None means a legitimately compacted payload. Missing and invalid inputs
/// are distinct so only an actual gap can authorize waiting for a blob.
pub(super) fn payload<S: LogStore + ?Sized>(
    store: &S,
    entry: &StoredEntry,
) -> Result<Option<Payload>, Failure> {
    let signed = SignedEntry::from_stored(entry).map_err(LogError::from)?;
    if signed.to_stored(entry.payload_state) != *entry {
        return Err(Failure::Invalid);
    }
    match entry.payload_state {
        PayloadState::Missing => return Err(Failure::Missing(entry.entry_hash)),
        PayloadState::Pruned
            if entry.is_compactable()
                && matches!(entry.kind, kind::FILE_PUT | kind::FEED_APPEND) =>
        {
            return Ok(None);
        }
        PayloadState::Pruned => return Err(Failure::Invalid),
        PayloadState::Stored => {}
    }
    stored_payload(store, entry).map(Some)
}

fn stored_payload<S: LogStore + ?Sized>(
    store: &S,
    entry: &StoredEntry,
) -> Result<Payload, Failure> {
    let bytes = store
        .blob(&entry.payload_hash)?
        .ok_or(Failure::Missing(entry.entry_hash))?;
    if bytes.len() as u64 != entry.payload_len || payload_hash(&bytes) != entry.payload_hash {
        return Err(Failure::Invalid);
    }
    Payload::decode(entry.kind, &bytes).map_err(|_| Failure::Invalid)
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_log::EntryHeader;
    use core_proto::Epoch;
    use core_proto::crypto::NodeKey;
    use core_store::{LogId, MemoryStore, Store, log::FLAG_COMPACTABLE};

    fn compactable_header(kind: u16, bytes: &[u8]) -> StoredEntry {
        let key = NodeKey::from_seed(&[7; 32]);
        let header = EntryHeader {
            log_id: LogId::from_bytes([3; 32]),
            epoch: Epoch {
                n: 1,
                claimant: key.node_id(),
            },
            seq: 1,
            prev: EntryHash::from_bytes([2; 32]),
            kind,
            flags: FLAG_COMPACTABLE,
            ts_ms: 1,
            payload_len: bytes.len() as u64,
            payload_hash: payload_hash(bytes),
        };
        SignedEntry::sign(header, &key)
            .expect("sign compactable entry")
            .to_stored(PayloadState::Stored)
    }

    #[test]
    fn only_compacted_inputs_can_be_omitted_from_the_prefix() -> Result<(), Failure> {
        let bytes = Payload::file_put("agents/a.json", b"{}".to_vec(), false).encode();
        let mut put = compactable_header(kind::FILE_PUT, &bytes);
        let store = MemoryStore::new();
        store.write(|txn| {
            let prefix = std::slice::from_ref(&put);
            assert!(matches!(
                canonical_payloads(txn, prefix),
                Err(Failure::Missing(_))
            ));
            let mut damaged = bytes.clone();
            damaged[0] ^= 1;
            txn.put_blob(&put.payload_hash, &damaged)?;
            assert!(matches!(
                canonical_payloads(txn, prefix),
                Err(Failure::Invalid)
            ));
            put.payload_state = PayloadState::Pruned;
            assert!(
                payload(txn, &put)?.is_none(),
                "full-line install skips pruned puts"
            );
            assert!(matches!(
                canonical_payloads(txn, &[put]),
                Err(Failure::Invalid)
            ));
            Ok(())
        })
    }

    #[test]
    fn a_compacted_fork_needs_its_own_reconstructible_checkpoint() -> Result<(), Failure> {
        use core_log::payload::Checkpoint;
        use core_log::prune::{FeedRetention, prune};
        use core_log::{AgentLog, EpochOpen, Reason, StructuralJudge};
        use core_proto::AgentId;

        let agent = AgentId::new("agent-compact");
        let log = AgentLog::for_agent(&agent, &StructuralJudge);
        let key = NodeKey::from_seed(&[3; 32]);
        let open = EpochOpen {
            agent_id: Some(agent),
            reason: Reason::Genesis,
            prior_epoch: None,
            votes: vec![],
            store_format: 1,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: vec![],
        };
        let mut fold = StateFold::new();
        let checkpoint = |state: &StateFold| Checkpoint {
            manifest: state.manifest(),
            refs: state.refs(),
            feed_heads: vec![],
            store_format: 1,
            runtime_parity: "p".into(),
            h1_violations: vec![],
        };
        let old = Payload::file_put("agents/YQ.json", br#"{"v":1}"#.to_vec(), false);
        let new = Payload::file_put("agents/YQ.json", br#"{"v":2}"#.to_vec(), false);
        MemoryStore::new().write(|txn| {
            log.genesis(txn, &key, open, 1)?;
            let pruned = log.append(txn, &key, &old, 2)?;
            fold.apply(&old).expect("initial state");
            let initial = Payload::Checkpoint(checkpoint(&fold));
            log.append(txn, &key, &initial, 3)?;
            log.append(txn, &key, &new, 4)?;
            fold.apply(&new).expect("replacement");
            let proof = Payload::Checkpoint(checkpoint(&fold));
            log.append(txn, &key, &proof, 5)?;
            assert_eq!(prune(&log, txn, FeedRetention::default())?, [pruned.hash()]);
            let prefix = log.canonical_line(txn)?;
            assert_eq!(prefix[1].payload_state, PayloadState::Pruned);

            // A replacement after the fork is not evidence. Nor is a
            // replacement before the fork with its checkpoint still outside it.
            for end in [2, 3, 4] {
                assert!(matches!(
                    canonical_payloads(txn, &prefix[..end]),
                    Err(Failure::Invalid)
                ));
            }
            let rebuilt = canonical_payloads(txn, &prefix)?;
            assert_eq!(&rebuilt[1..], &[initial.clone(), new, proof]);

            // Even a signed checkpoint must actually match the reconstructed bytes.
            log.append(txn, &key, &initial, 6)?;
            let mismatch = log.canonical_line(txn)?;
            assert!(matches!(
                canonical_payloads(txn, &mismatch),
                Err(Failure::Invalid)
            ));
            let mut damaged = prefix;
            damaged.last_mut().expect("proof").signature[0] ^= 1;
            assert!(canonical_payloads(txn, &damaged).is_err());
            Ok(())
        })
    }

    #[test]
    fn a_pruned_feed_entry_cannot_change_the_fork_files() -> Result<(), Failure> {
        let feed = Payload::FeedAppend {
            conversation_id: core_proto::ConversationId::new("chat"),
            feed_seq: 1,
            turn: "turn".into(),
            entry_kind: "turn_closed".into(),
            entry: b"{}".to_vec(),
            replaces_feed_seq: None,
        };
        let mut entry = compactable_header(kind::FEED_APPEND, &feed.encode());
        entry.payload_state = PayloadState::Pruned;
        MemoryStore::new().read(|txn| {
            assert!(canonical_payloads(txn, &[entry])?.is_empty());
            Ok(())
        })
    }

    #[test]
    fn a_matching_digest_does_not_excuse_an_undecodable_payload() -> Result<(), Failure> {
        let entry = compactable_header(kind::FILE_PUT, &[0]);
        MemoryStore::new().write(|txn| {
            txn.put_blob(&entry.payload_hash, &[0])?;
            assert!(matches!(payload(txn, &entry), Err(Failure::Invalid)));
            Ok(())
        })
    }
}
