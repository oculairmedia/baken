//! Teleport v1 §5.1. Replay is derived from the canonical agent log. The ordinary fold
//! treats these noncompactable extension records as opaque, even on older replicas.

use core_proto::bcbor;
use core_proto::crypto::NodeKey;
use core_proto::{AgentId, NodeId};
use core_store::{LogId, LogStore, StoredEntry};
use serde_json::Value;

use crate::agent_log::load_payload;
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

fn object(raw: &str) -> Result<Value, LogError> {
    serde_json::from_str::<Value>(raw)
        .ok()
        .filter(Value::is_object)
        .ok_or_else(invalid)
}

impl Record {
    fn validate(&self, log: LogId, source: NodeId) -> Result<(), LogError> {
        let ready = object(&self.ready)?;
        let scope = &ready["runtime"];
        let agent = scope["agent_id"].as_str().ok_or_else(invalid)?;
        if self.teleport_id.trim().is_empty()
            || self.conversation_id.trim().is_empty()
            || agent.trim().is_empty()
            || log_id(&AgentId::new(agent)) != log
            || ready["type"] != "teleport_ready"
            || ready["teleport_id"] != self.teleport_id
            || scope["conversation_id"] != self.conversation_id
            || !ready["client_preferences"].is_object()
            || !ready["active_turn"].is_boolean()
            || ready["success"] != self.handoff.is_some()
        {
            return Err(invalid());
        }
        if let Some(handoff) = &self.handoff {
            let bundle = object(&handoff.bundle)?;
            let next = object(&handoff.continuation)?;
            if bundle["agent_id"] != agent
                || bundle["conversation_id"] != self.conversation_id
                || bundle["teleport_id"] != self.teleport_id
                || next["kind"] != "teleport_continue"
                || next["teleport_id"] != self.teleport_id
                || next["source"]["device_id"] != source.to_hex()
                || next["continuation"] != ready["continuation"]
                || next["client_preferences"] != ready["client_preferences"]
            {
                return Err(invalid());
            }
        } else if ready["error"].as_str().is_none_or(|s| s.trim().is_empty()) {
            return Err(invalid());
        }
        Ok(())
    }

    fn payload(&self) -> Payload {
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
        Payload::Unknown {
            kind,
            bytes: bcbor::encode(&data),
        }
    }

    fn read<S: LogStore + ?Sized>(store: &S, entry: &StoredEntry) -> Result<Self, LogError> {
        let Some(Payload::Unknown { kind, bytes }) = load_payload(store, entry)? else {
            return Err(LogError::PayloadMismatch);
        };
        if entry.flags != 0 || crate::hashes::payload_hash(&bytes) != entry.payload_hash {
            return Err(LogError::PayloadMismatch);
        }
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
}

fn committed<S: LogStore + ?Sized>(
    store: &S,
    line: &[StoredEntry],
    target: NodeId,
) -> Result<bool, LogError> {
    let [handoff, checkpoint, seal, ..] = line else {
        return Ok(false);
    };
    if checkpoint.kind != kind::CHECKPOINT
        || seal.kind != kind::EPOCH_SEAL
        || checkpoint.prev != handoff.entry_hash
        || seal.prev != checkpoint.entry_hash
        || seal.epoch != handoff.epoch
        || checkpoint.epoch != handoff.epoch
    {
        return Ok(false);
    }
    let Some(Payload::EpochSeal(value)) = load_payload(store, seal)? else {
        return Err(LogError::PayloadMismatch);
    };
    let expected = Pos {
        seq: checkpoint.seq,
        hash: checkpoint.entry_hash,
    };
    Ok(value.checkpoint == expected && value.next_epoch.is_some_and(|e| e.claimant == target))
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
        let mut pending = None;
        for (index, entry) in line.iter().enumerate() {
            if !matches!(entry.kind, HANDOFF | ABORTED) {
                continue;
            }
            let record = Record::read(store, entry)?;
            if record.teleport_id != teleport || record.conversation_id != conversation {
                continue;
            }
            if let Some(handoff) = &record.handoff
                && handoff.target != entry.epoch.claimant
                && !committed(store, &line[index..], handoff.target)?
            {
                if pending.is_some() {
                    return Err(invalid());
                }
                pending = Some(Replay::Pending(record));
                continue;
            }
            return Ok(Some(Replay::Settled(record)));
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
        match self.teleport_replay(store, &record.conversation_id, &record.teleport_id)? {
            None => {}
            Some(Replay::Pending(_)) if record.handoff.is_none() => {}
            Some(_) => {
                return Err(LogError::ChainMismatch(
                    "teleport key already in use".into(),
                ));
            }
        }
        let payload = record.payload();
        if let Payload::Unknown { bytes, .. } = &payload
            && bytes.len() as u64 > MAX_PAYLOAD
        {
            return Err(invalid());
        }
        self.append(store, key, &payload, ts_ms)
    }
}
