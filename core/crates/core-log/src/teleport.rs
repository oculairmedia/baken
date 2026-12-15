//! Teleport v1 §5.1. Replay is derived from the canonical agent log. The ordinary fold
//! treats these noncompactable extension records as opaque, even on older replicas.

use core_proto::bcbor;
use core_proto::crypto::NodeKey;
use core_proto::{AgentId, Epoch, NodeId};
use core_store::{LogId, LogStore, PayloadState, StoredEntry};
use serde_json::Value;

use crate::hashes::log_id;
use crate::payload::kind;
use crate::value::{Fields, ShapeError, map, text};
use crate::{AgentLog, ClaimJudge, LogError, MAX_PAYLOAD, Payload, Pos, SignedEntry};

/// The pre-checkpoint handoff.
pub const HANDOFF: u16 = 0x8100;
/// An abort after quiesce began.
pub const ABORTED: u16 = 0x8101;

/// Verbatim H-1 data. The target receives the same JSON on every retry.
pub struct Handoff {
    /// Verified target identity, independent of its display name or route.
    pub target: NodeId,
    /// Bundle manifest at the checkpoint.
    pub bundle: String,
    /// The complete teleport_continue payload including approvals and preferences.
    pub continuation: String,
}

/// H-1 when a handoff is present, otherwise H-2. Kept out of debug output because the
/// continuation and client preferences can contain private conversation data.
pub struct Record {
    /// The upstream idempotency key within this conversation.
    pub teleport_id: String,
    /// Conversation within the agent named by the log.
    pub conversation_id: String,
    /// Successful or failed teleport_ready reply, as originally serialized.
    pub ready: String,
    /// Only successful replies carry a handoff.
    pub handoff: Option<Handoff>,
}

/// A remote handoff alone is never evidence that the move committed.
pub enum Replay {
    /// The canonical source still needs to finish or record its abort.
    Pending(Record),
    /// A sealed handoff, successful loopback or abort. Return its original reply.
    Settled(Record),
}

fn invalid() -> LogError {
    ShapeError::Invalid("invalid teleport log record".into()).into()
}

fn require(valid: bool) -> Result<(), LogError> {
    valid.then_some(()).ok_or_else(invalid)
}

fn object(raw: &str) -> Result<Value, LogError> {
    serde_json::from_str::<Value>(raw)
        .ok()
        .filter(Value::is_object)
        .ok_or_else(invalid)
}

fn check_content(entry: &StoredEntry, bytes: &[u8]) -> Result<(), LogError> {
    if bytes.len() as u64 != entry.payload_len
        || crate::hashes::payload_hash(bytes) != entry.payload_hash
    {
        return Err(LogError::PayloadMismatch);
    }
    Ok(())
}

fn verified_bytes<S: LogStore + ?Sized>(
    store: &S,
    entry: &StoredEntry,
) -> Result<Vec<u8>, LogError> {
    let signed = SignedEntry::from_stored(entry)?;
    if signed.to_stored(PayloadState::Stored) != *entry || entry.flags != 0 {
        return Err(LogError::PayloadMismatch);
    }
    let bytes = store
        .blob(&entry.payload_hash)?
        .ok_or(LogError::PayloadMismatch)?;
    check_content(entry, &bytes)?;
    Ok(bytes)
}

fn valid_continuation(data: &Value) -> bool {
    data["approvals"]
        .as_array()
        .is_some_and(|items| items.iter().all(Value::is_object))
        && data.get("terminal_consumer_ids").is_none_or(|ids| {
            ids.as_array()
                .is_some_and(|values| values.iter().all(Value::is_string))
        })
}

impl Handoff {
    fn check_bundle(&self, ready: &Value) -> Result<(), LogError> {
        let bundle = object(&self.bundle)?;
        let scope = &ready["runtime"];
        require(bundle["agent_id"] == scope["agent_id"])?;
        require(bundle["conversation_id"] == scope["conversation_id"])?;
        require(bundle["teleport_id"] == ready["teleport_id"])
    }

    fn check(&self, ready: &Value, source: NodeId) -> Result<(), LogError> {
        self.check_bundle(ready)?;
        let next = object(&self.continuation)?;
        let origin = &next["source"];
        require(origin["device_id"] == source.to_hex())?;
        require(origin["connection_name"].is_string())?;
        require(next["kind"] == "teleport_continue")?;
        require(next["teleport_id"] == ready["teleport_id"])?;
        require(next.get("continuation") == ready.get("continuation"))?;
        require(next["client_preferences"] == ready["client_preferences"])
    }
}

impl Record {
    fn check_scope(&self, log: LogId, ready: &Value) -> Result<(), LogError> {
        let scope = &ready["runtime"];
        let agent = scope["agent_id"].as_str().ok_or_else(invalid)?;
        require(!self.teleport_id.trim().is_empty() && !self.conversation_id.trim().is_empty())?;
        require(!agent.trim().is_empty() && log_id(&AgentId::new(agent)) == log)?;
        require(ready["type"] == "teleport_ready" && ready["teleport_id"] == self.teleport_id)?;
        require(scope["conversation_id"] == self.conversation_id)
    }

    fn validate(&self, log: LogId, source: NodeId) -> Result<(), LogError> {
        let ready = object(&self.ready)?;
        self.check_scope(log, &ready)?;
        require(ready["client_preferences"].is_object())?;
        require(ready["active_turn"].is_boolean())?;
        require(ready["success"] == self.handoff.is_some())?;
        require(ready.get("continuation").is_none_or(valid_continuation))?;
        if let Some(handoff) = &self.handoff {
            handoff.check(&ready, source)
        } else {
            let message = ready["error"].as_str().ok_or_else(invalid)?;
            require(!message.trim().is_empty())
        }
    }

    fn check_reuse(&self, prior: Option<&Replay>) -> Result<(), LogError> {
        match prior {
            None => Ok(()),
            Some(Replay::Pending(_)) if self.handoff.is_none() => Ok(()),
            Some(_) => Err(LogError::ChainMismatch(
                "teleport key already in use".into(),
            )),
        }
    }

    fn payload(&self) -> Result<Payload, LogError> {
        let (kind, data) = if let Some(handoff) = &self.handoff {
            (
                HANDOFF,
                map([
                    (0, text(&self.teleport_id)),
                    (1, text(&self.conversation_id)),
                    (2, text(&handoff.target.to_hex())),
                    (3, text(&handoff.bundle)),
                    (4, text(&handoff.continuation)),
                    (5, text(&self.ready)),
                ]),
            )
        } else {
            (
                ABORTED,
                map([
                    (0, text(&self.teleport_id)),
                    (1, text(&self.conversation_id)),
                    (2, text(&self.ready)),
                ]),
            )
        };
        let bytes = bcbor::encode(&data);
        require(bytes.len() as u64 <= MAX_PAYLOAD)?;
        Ok(Payload::Unknown { kind, bytes })
    }

    fn read<S: LogStore + ?Sized>(store: &S, entry: &StoredEntry) -> Result<Self, LogError> {
        let kind = entry.kind;
        let bytes = verified_bytes(store, entry)?;
        let data = bcbor::decode(&bytes).map_err(ShapeError::from)?;
        let fields = Fields::of(&data)?;
        let handoff = match (kind, fields.0.len()) {
            (HANDOFF, 6) => Some(Handoff {
                target: fields.text(2)?.parse().map_err(|_| invalid())?,
                bundle: fields.text(3)?,
                continuation: fields.text(4)?,
            }),
            (ABORTED, 3) => None,
            _ => return Err(invalid()),
        };
        let record = Self {
            teleport_id: fields.text(0)?,
            conversation_id: fields.text(1)?,
            ready: fields.text(if handoff.is_some() { 5 } else { 2 })?,
            handoff,
        };
        record.validate(entry.log_id, entry.epoch.claimant)?;
        Ok(record)
    }

    fn replay<S: LogStore + ?Sized>(
        self,
        store: &S,
        entry: &StoredEntry,
        following: &[StoredEntry],
    ) -> Result<Replay, LogError> {
        let Some(handoff) = &self.handoff else {
            return Ok(Replay::Settled(self));
        };
        if handoff.target == entry.epoch.claimant
            || committed(store, entry, following, handoff.target)?
        {
            return Ok(Replay::Settled(self));
        }
        Ok(Replay::Pending(self))
    }
}

// The agent is already fixed by the canonical log being replayed.
struct ReplayKey<'a> {
    conversation: &'a str,
    teleport: &'a str,
}

fn replay_at<S: LogStore + ?Sized>(
    store: &S,
    entry: &StoredEntry,
    following: &[StoredEntry],
    key: &ReplayKey<'_>,
) -> Result<Option<Replay>, LogError> {
    if !matches!(entry.kind, HANDOFF | ABORTED) {
        return Ok(None);
    }
    // Validate every teleport record encountered, even when its key turns out to differ.
    let record = Record::read(store, entry)?;
    if record.teleport_id != key.teleport || record.conversation_id != key.conversation {
        return Ok(None);
    }
    record.replay(store, entry, following).map(Some)
}

fn verified_successor<S: LogStore + ?Sized>(
    store: &S,
    previous: &StoredEntry,
    entry: &StoredEntry,
) -> Result<Payload, LogError> {
    if entry.log_id != previous.log_id
        || entry.epoch != previous.epoch
        || entry.prev != previous.entry_hash
        || previous.seq.checked_add(1) != Some(entry.seq)
    {
        return Err(LogError::ChainMismatch(
            "broken teleport commit chain".into(),
        ));
    }
    let bytes = verified_bytes(store, entry)?;
    Ok(Payload::decode(entry.kind, &bytes)?)
}

fn committed<S: LogStore + ?Sized>(
    store: &S,
    handoff: &StoredEntry,
    following: &[StoredEntry],
    target: NodeId,
) -> Result<bool, LogError> {
    let [checkpoint, seal, ..] = following else {
        return Ok(false);
    };
    if checkpoint.kind != kind::CHECKPOINT || seal.kind != kind::EPOCH_SEAL {
        return Ok(false);
    }
    let Payload::Checkpoint(_) = verified_successor(store, handoff, checkpoint)? else {
        return Err(LogError::PayloadMismatch);
    };
    let Payload::EpochSeal(value) = verified_successor(store, checkpoint, seal)? else {
        return Err(LogError::PayloadMismatch);
    };
    let expected = Pos {
        seq: checkpoint.seq,
        hash: checkpoint.entry_hash,
    };
    // F4 made the active epoch the source's maximum at prepare. Replay can run on
    // a replica whose own maximum has already advanced beyond the P-31 proposal.
    let next = Epoch {
        n: handoff
            .epoch
            .n
            .checked_add(1)
            .filter(|n| *n <= crate::EPOCH_N_LIMIT)
            .ok_or_else(invalid)?,
        claimant: target,
    };
    Ok(value.checkpoint == expected && value.next_epoch == Some(next))
}

impl<J: ClaimJudge + ?Sized> AgentLog<'_, J> {
    /// Look up the first settled outcome on this agent's canonical line. An incomplete
    /// handoff is distinct from an unseen key, even immediately after a restart.
    ///
    /// # Errors
    /// Missing or corrupt replay data must block another attempt.
    pub fn teleport_replay<S: LogStore + ?Sized>(
        &self,
        store: &S,
        conversation: &str,
        teleport: &str,
    ) -> Result<Option<Replay>, LogError> {
        let line = self.canonical_line(store)?;
        let key = ReplayKey {
            conversation,
            teleport,
        };
        let mut pending = None;
        for (index, entry) in line.iter().enumerate() {
            match replay_at(store, entry, &line[index + 1..], &key)? {
                None => {}
                settled @ Some(Replay::Settled(_)) => return Ok(settled),
                Some(Replay::Pending(_)) if pending.is_some() => return Err(invalid()),
                first @ Some(Replay::Pending(_)) => pending = first,
            }
        }
        Ok(pending)
    }

    /// Check and append in one caller-owned store transaction. Use this for a loopback
    /// only after the second runtime confirmed admission. A refusal before quiesce writes nothing.
    ///
    /// # Errors
    /// Invalid data, a reused key, unreadable history, or a fenced writer.
    pub fn append_teleport<S: LogStore + ?Sized>(
        &self,
        store: &mut S,
        key: &NodeKey,
        record: &Record,
        ts_ms: u64,
    ) -> Result<SignedEntry, LogError> {
        record.validate(self.log_id(), key.node_id())?;
        record.check_reuse(
            self.teleport_replay(store, &record.conversation_id, &record.teleport_id)?
                .as_ref(),
        )?;
        self.append(store, key, &record.payload()?, ts_ms)
    }
}

#[cfg(test)]
mod tests {
    use super::check_content;
    use crate::hashes::{log_id, payload_hash};
    use crate::payload::kind;
    use crate::{EntryHeader, LogError, SignedEntry};
    use core_proto::crypto::NodeKey;
    use core_proto::{AgentId, Epoch};
    use core_store::{EntryHash, MemoryStore, PayloadState, Store};

    fn seal_header(key: &NodeKey) -> EntryHeader {
        EntryHeader {
            log_id: log_id(&AgentId::new("agent-a")),
            epoch: Epoch {
                n: 1,
                claimant: key.node_id(),
            },
            seq: 1,
            prev: EntryHash::from_bytes([2; 32]),
            kind: kind::EPOCH_SEAL,
            flags: 0,
            ts_ms: 2,
            payload_len: 3,
            payload_hash: payload_hash(b"one"),
        }
    }

    #[test]
    fn matching_previous_hash_requires_the_same_log_epoch_and_next_sequence() {
        let key = NodeKey::from_seed(&[1; 32]);
        let header = seal_header(&key);
        let checkpoint = SignedEntry::sign(
            EntryHeader {
                kind: kind::CHECKPOINT,
                ..header
            },
            &key,
        )
        .unwrap()
        .to_stored(PayloadState::Stored);
        let next = EntryHeader {
            prev: checkpoint.entry_hash,
            seq: checkpoint.seq + 1,
            ..header
        };
        let store = MemoryStore::new();
        for invalid in [
            EntryHeader {
                log_id: log_id(&AgentId::new("agent-b")),
                ..next
            },
            EntryHeader {
                epoch: next.epoch.next(key.node_id()),
                ..next
            },
            EntryHeader {
                seq: next.seq + 1,
                ..next
            },
        ] {
            let seal = SignedEntry::sign(invalid, &key)
                .unwrap()
                .to_stored(PayloadState::Stored);
            let replay = store.read(|txn| super::verified_successor(txn, &checkpoint, &seal));
            assert!(matches!(replay, Err(LogError::ChainMismatch(_))));
        }
    }

    #[test]
    fn equal_length_replacement_is_not_signed_content() {
        let key = NodeKey::from_seed(&[1; 32]);
        let header = seal_header(&key);
        let entry = SignedEntry::sign(header, &key)
            .expect("signed header")
            .to_stored(PayloadState::Stored);
        check_content(&entry, b"one").expect("original bytes");
        assert_eq!(
            check_content(&entry, b"two"),
            Err(LogError::PayloadMismatch)
        );
        assert_eq!(check_content(&entry, b"on"), Err(LogError::PayloadMismatch));
    }
}
