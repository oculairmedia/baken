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
    let canonical = canonical_payloads(store, prefix)?;
    let projection = diff_lines(&divergence.inputs, &canonical, &tail, false);
    let proposed = divergence
        .inputs
        .to_payload(divergence.tail_head, &projection);
    Ok(needs_recording(store, line, divergence, &proposed)?.then_some(projection))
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
        // A holder catching up must never replace a longer recording with
        // its partial view. Equal heights can have different sibling hashes.
        let prior = previous.tail_head;
        let old_head = store
            .entry(&prior.hash)?
            .ok_or(Failure::Missing(prior.hash))?;
        if old_head.seq != prior.seq || !covers(&previous, proposed, divergence) {
            return Err(Failure::Invalid);
        }
        return Ok(true);
    }
    Ok(true)
}

/// A sibling can arrive behind an unchanged head. Keep its conversations and
/// refs, and only reconsider an uncertain action when we have its start.
fn covers(old: &DivergencePayload, new: &DivergencePayload, divergence: &Divergence) -> bool {
    old.fork == new.fork
        && old.losing_epoch == new.losing_epoch
        && old.agent_id == new.agent_id
        && !old.from_revoked
        && divergence.tail.contains(&old.tail_head.hash)
        && old.conversations.iter().all(|prior| {
            new.conversations
                .binary_search_by(|current| {
                    current
                        .conversation_id
                        .as_str()
                        .cmp(prior.conversation_id.as_str())
                })
                .is_ok()
        })
        && old
            .memfs_branches
            .iter()
            .all(|r| new.memfs_branches.binary_search(r).is_ok())
        && old
            .uncertain
            .iter()
            .all(|a| divergence.tail.contains(&a.started_at.hash))
}

fn canonical_payloads<S: LogStore + ?Sized>(
    store: &S,
    prefix: &[StoredEntry],
) -> Result<Vec<Payload>, Failure> {
    let mut canonical = Vec::new();
    let mut fold = StateFold::new();
    for entry in prefix {
        let Some(value) = payload(store, entry)? else {
            // R-61 only proves the final manifest. The replacement put can
            // be *after* the fork, and the pruned header has no path.
            if entry.kind == kind::FILE_PUT {
                return Err(Failure::Invalid);
            }
            continue;
        };
        // diff_lines tolerates a bad fold. A signed recording must not.
        fold.apply(&value).map_err(|_| Failure::Invalid)?;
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
    let bytes = store
        .blob(&entry.payload_hash)?
        .ok_or(Failure::Missing(entry.entry_hash))?;
    if bytes.len() as u64 != entry.payload_len || payload_hash(&bytes) != entry.payload_hash {
        return Err(Failure::Invalid);
    }
    Payload::decode(entry.kind, &bytes)
        .map(Some)
        .map_err(|_| Failure::Invalid)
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
