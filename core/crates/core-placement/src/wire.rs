//! `baken/place/1` messages (C1 §5.10): a `u32 BE` length, then a BCBOR map whose key 0 is the
//! type, at most `core_log::MAX_FRAME` bytes. Encoding goes through `core_proto::bcbor`.

use std::collections::BTreeMap;

use core_log::header::SIGNED_LEN;
use core_log::value::{epoch_value, pos_value};
use core_log::{MAX_FRAME, Pos, Reason};
use core_proto::bcbor::{self, BcborError, Value};
use core_proto::{Epoch, NodeId};
use core_store::{EntryHash, LogId};
use thiserror::Error;

use crate::fenced::FencedReport;
use crate::vote::SignedVote;

const DETAIL_LIMIT: usize = 64;

pub(crate) fn bounded_detail(items: &[String]) -> Vec<String> {
    let mut detail: Vec<_> = items.iter().take(DETAIL_LIMIT).cloned().collect();
    if items.len() > DETAIL_LIMIT {
        detail.push(format!("…+{}", items.len() - DETAIL_LIMIT));
    }
    detail
}

/// One `verify_failed` difference: path, expected SHA-256, actual SHA-256 (absent file: `None`).
pub type Diff = (String, [u8; 32], Option<[u8; 32]>);

/// The proposed epoch is reused on pre-seal retry, so the source also allocates
/// a durable, monotonically increasing per-log attempt number.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct MoveId {
    /// Agent log.
    pub log_id: LogId,
    /// Proposed target epoch.
    pub proposed: Epoch,
    /// Source-local attempt counter.
    pub attempt: u64,
}

const ATTEMPTS: core_store::Namespace = core_store::Namespace::new("placement.move-attempt.v1");

impl MoveId {
    /// Allocate before sending prepare; resume the same identity on a sealed restart.
    ///
    /// # Errors
    /// Store failure, corrupt counter or exhausted counter.
    pub fn for_source(
        store: &impl core_store::Store,
        log_id: LogId,
        proposed: Epoch,
        resume: bool,
    ) -> Result<Self, core_store::StoreError> {
        use core_store::StoreError;
        store.write(|txn| {
            let bytes = txn.kv_get(ATTEMPTS, log_id.as_bytes())?;
            let previous = match bytes {
                Some(bytes) => u64::from_be_bytes(
                    bytes
                        .as_slice()
                        .try_into()
                        .map_err(|_| StoreError::Invalid("invalid move counter".into()))?,
                ),
                None => 0,
            };
            let attempt = if resume {
                previous
            } else {
                let next = previous
                    .checked_add(1)
                    .ok_or_else(|| StoreError::Invalid("move counter exhausted".into()))?;
                txn.kv_put(ATTEMPTS, log_id.as_bytes(), &next.to_be_bytes())?;
                next
            };
            Ok(Self {
                log_id,
                proposed,
                attempt,
            })
        })
    }
}

/// A `baken/place/1` message.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PlaceMessage {
    /// 1: ask the holder to move the agent.
    MoveRequest {
        /// The agent log.
        log_id: LogId,
        /// The target.
        target: NodeId,
    },
    /// 2: the source's prepare.
    Prepare {
        /// Recheck an existing attempt only; never start a new target.
        probe: bool,
        /// Source-local attempt number.
        attempt: u64,
        /// The agent log.
        log_id: LogId,
        /// The source's epoch.
        from: Epoch,
        /// The target's epoch.
        proposed: Epoch,
        /// The source's store format.
        store_format: u64,
        /// The source's runtime parity.
        runtime_parity: String,
    },
    /// 3: the target accepts; its complete position.
    Prepared {
        /// Transfer being answered.
        id: MoveId,
        /// The complete position.
        complete: Pos,
    },
    /// 4: the target refuses.
    Refused {
        /// Transfer being answered.
        id: MoveId,
        /// Why.
        reason: String,
        /// Missing profiles, H1 findings or conflicting paths. Omitted when empty.
        detail: Vec<String>,
    },
    /// 5: the materialized checkpoint matches.
    Verified {
        /// Transfer being answered.
        id: MoveId,
        /// The checkpoint.
        checkpoint: Pos,
    },
    /// 6: it does not.
    VerifyFailed {
        /// Transfer being answered.
        id: MoveId,
        /// File differences.
        diffs: Vec<Diff>,
        /// Whether refs differ.
        refs_mismatch: bool,
    },
    /// 7: the seal, signed (232 bytes).
    Commit {
        /// Transfer being answered.
        id: MoveId,
        /// The signed seal entry.
        seal: Vec<u8>,
    },
    /// 8: either side ends the move.
    Abort {
        /// Transfer being answered.
        id: MoveId,
        /// Why.
        reason: String,
    },
    /// 9: a candidate asks for a vote.
    ClaimRequest {
        /// The agent log.
        log_id: LogId,
        /// The epoch it will claim.
        epoch: Epoch,
        /// Its fork point.
        parent: Pos,
        /// `failover` or `takeover` (voters waive V3 for a takeover).
        reason: Reason,
    },
    /// 10: a vote.
    ClaimVote {
        /// The signed vote.
        vote: SignedVote,
    },
    /// 11: a voter refuses.
    ClaimRefused {
        /// `promised`, `behind`, `holder_alive` or `not_voter`.
        reason: String,
    },
    /// 12: a fenced old holder reports its segment head.
    Fenced(FencedReport),
    /// 13: the holder asks a member whether it would accept a prepare now (A2; read-only).
    MoveCheck {
        /// The agent log.
        log_id: LogId,
        /// The holder's store format.
        store_format: u64,
        /// The holder's runtime parity.
        runtime_parity: String,
        /// Correlates the result (A2-5).
        nonce: u64,
    },
    /// 14: the member's answer to a move check (A2).
    MoveCheckResult {
        /// The check's nonce.
        nonce: u64,
        /// The first P-31 refusal code, or empty when it would prepare.
        reason: String,
        /// The refusal's bounded list (A1-10). Omitted when empty.
        detail: Vec<String>,
    },
    /// 15: ask the peer to close or lift its own drain gate.
    DrainRequest {
        /// Fresh requester challenge.
        nonce: u64,
        /// Close when true, lift when false.
        set: bool,
    },
    /// 16: authenticated snapshot taken after applying a drain request.
    DrainStatement {
        /// Echo of the requester challenge.
        nonce: u64,
        /// Local holdings.
        held: u64,
        /// Locally open transfers.
        open: u64,
        /// Placements still unresolved.
        unresolved: u64,
        /// Sole membership head at the snapshot.
        membership_head: [u8; 32],
        /// Durable generation of the member's gate.
        gate_epoch: u64,
    },
}

/// Why a frame does not decode.
#[derive(Clone, Debug, Error, PartialEq, Eq)]
pub enum PlaceWireError {
    /// Not canonical BCBOR.
    #[error("bcbor: {0}")]
    Bcbor(#[from] BcborError),
    /// A field is missing or has the wrong shape.
    #[error("bad field {0}")]
    Field(u64),
    /// An unknown message type.
    #[error("unknown type {0}")]
    UnknownType(u64),
    /// Over `MAX_FRAME`, or a length prefix that does not match.
    #[error("bad frame length")]
    Length,
}

impl PlaceWireError {
    /// The stable code fixtures name.
    #[must_use]
    pub const fn code(&self) -> &'static str {
        match self {
            Self::Bcbor(error) => error.code(),
            Self::Field(_) => "bad_field",
            Self::UnknownType(_) => "unknown_type",
            Self::Length => "bad_length",
        }
    }
}

impl PlaceMessage {
    /// Transfer identity, absent outside the prepare-to-commit protocol.
    #[must_use]
    pub const fn move_id(&self) -> Option<MoveId> {
        match self {
            Self::Prepare {
                log_id,
                proposed,
                attempt,
                ..
            } => Some(MoveId {
                log_id: *log_id,
                proposed: *proposed,
                attempt: *attempt,
            }),
            Self::Prepared { id, .. }
            | Self::Refused { id, .. }
            | Self::Verified { id, .. }
            | Self::VerifyFailed { id, .. }
            | Self::Abort { id, .. }
            | Self::Commit { id, .. } => Some(*id),
            _ => None,
        }
    }

    /// The message type number.
    #[must_use]
    pub const fn type_number(&self) -> u64 {
        match self {
            Self::MoveRequest { .. } => 1,
            Self::Prepare { .. } => 2,
            Self::Prepared { .. } => 3,
            Self::Refused { .. } => 4,
            Self::Verified { .. } => 5,
            Self::VerifyFailed { .. } => 6,
            Self::Commit { .. } => 7,
            Self::Abort { .. } => 8,
            Self::ClaimRequest { .. } => 9,
            Self::ClaimVote { .. } => 10,
            Self::ClaimRefused { .. } => 11,
            Self::Fenced(_) => 12,
            Self::MoveCheck { .. } => 13,
            Self::MoveCheckResult { .. } => 14,
            Self::DrainRequest { .. } => 15,
            Self::DrainStatement { .. } => 16,
        }
    }

    /// The BCBOR map.
    #[must_use]
    pub fn to_value(&self) -> Value {
        let mut map = BTreeMap::new();
        map.insert(0, Value::Uint(self.type_number()));
        self.put_identity_fields(&mut map);
        self.put_message_fields(&mut |key, value| {
            map.insert(key, value);
        });
        Value::Map(map)
    }

    fn put_identity_fields(&self, map: &mut BTreeMap<u64, Value>) {
        if let Some(id) = self.move_id() {
            if !matches!(self, Self::Prepare { .. }) {
                map.insert(6, bytes(id.log_id.as_bytes()));
                map.insert(7, epoch_value(&id.proposed));
            }
            map.insert(8, Value::Uint(id.attempt));
        }
    }

    fn put_message_fields(&self, put: &mut impl FnMut(u64, Value)) {
        match self {
            Self::MoveRequest { log_id, target } => {
                put(1, bytes(log_id.as_bytes()));
                put(2, bytes(target.as_bytes()));
            }
            Self::Prepare {
                log_id,
                from,
                proposed,
                store_format,
                runtime_parity,
                probe,
                ..
            } => {
                put(1, bytes(log_id.as_bytes()));
                put(2, epoch_value(from));
                put(3, epoch_value(proposed));
                put(4, Value::Uint(*store_format));
                put(5, Value::Text(runtime_parity.clone()));
                if *probe {
                    put(9, Value::Bool(true));
                }
            }
            Self::Prepared { complete, .. } => put(1, pos_value(complete)),
            Self::Refused { reason, detail, .. } => {
                put(1, Value::Text(reason.clone()));
                if !detail.is_empty() {
                    let items = detail.iter().cloned().map(Value::Text).collect();
                    put(2, Value::Array(items));
                }
            }
            Self::Abort { reason, .. } | Self::ClaimRefused { reason } => {
                put(1, Value::Text(reason.clone()));
            }
            Self::Verified { checkpoint, .. } => put(1, pos_value(checkpoint)),
            Self::VerifyFailed {
                diffs,
                refs_mismatch,
                ..
            } => {
                put(1, Value::Array(diffs.iter().map(diff_value).collect()));
                put(2, Value::Bool(*refs_mismatch));
            }
            Self::Commit { seal, .. } => put(1, Value::Bytes(seal.clone())),
            Self::ClaimRequest { .. }
            | Self::ClaimVote { .. }
            | Self::Fenced(_)
            | Self::MoveCheck { .. }
            | Self::MoveCheckResult { .. }
            | Self::DrainRequest { .. }
            | Self::DrainStatement { .. } => self.put_coordination_fields(put),
        }
    }

    fn put_drain_fields(&self, put: &mut impl FnMut(u64, Value)) {
        match self {
            Self::DrainRequest { nonce, set } => {
                put(1, Value::Uint(*nonce));
                put(2, Value::Bool(*set));
            }
            Self::DrainStatement {
                nonce,
                held,
                open,
                unresolved,
                membership_head,
                gate_epoch,
            } => {
                for (key, value) in [
                    (1, *nonce),
                    (2, *held),
                    (3, *open),
                    (4, *unresolved),
                    (6, *gate_epoch),
                ] {
                    put(key, Value::Uint(value));
                }
                put(5, bytes(membership_head));
            }
            _ => unreachable!("not a drain message"),
        }
    }

    fn put_coordination_fields(&self, put: &mut impl FnMut(u64, Value)) {
        match self {
            Self::ClaimRequest {
                log_id,
                epoch,
                parent,
                reason,
            } => {
                put(1, bytes(log_id.as_bytes()));
                put(2, epoch_value(epoch));
                put(3, pos_value(parent));
                put(4, Value::Uint(reason.code()));
            }
            Self::ClaimVote { vote } => put(1, vote.to_value()),
            Self::Fenced(report) => {
                put(1, bytes(report.log_id.as_bytes()));
                put(2, epoch_value(&report.epoch));
                put(3, pos_value(&report.head));
            }
            Self::MoveCheck { .. } | Self::MoveCheckResult { .. } => {
                self.put_check_fields(put);
            }
            Self::DrainRequest { .. } | Self::DrainStatement { .. } => self.put_drain_fields(put),
            Self::MoveRequest { .. }
            | Self::Prepare { .. }
            | Self::Prepared { .. }
            | Self::Refused { .. }
            | Self::Verified { .. }
            | Self::VerifyFailed { .. }
            | Self::Commit { .. }
            | Self::Abort { .. }
            | Self::ClaimRefused { .. } => unreachable!("encoded by put_message_fields"),
        }
    }

    /// The fields of the A2 messages (types 13 and 14).
    fn put_check_fields(&self, put: &mut impl FnMut(u64, Value)) {
        match self {
            Self::MoveCheck {
                log_id,
                store_format,
                runtime_parity,
                nonce,
            } => {
                put(1, bytes(log_id.as_bytes()));
                put(2, Value::Uint(*store_format));
                put(3, Value::Text(runtime_parity.clone()));
                put(4, Value::Uint(*nonce));
            }
            Self::MoveCheckResult {
                nonce,
                reason,
                detail,
            } => {
                put(1, Value::Uint(*nonce));
                put(2, Value::Text(reason.clone()));
                if !detail.is_empty() {
                    put(
                        3,
                        Value::Array(detail.iter().cloned().map(Value::Text).collect()),
                    );
                }
            }
            _ => {}
        }
    }

    /// The canonical body.
    #[must_use]
    pub fn encode_body(&self) -> Vec<u8> {
        bcbor::encode(&self.to_value())
    }

    /// The framed bytes: `u32 BE` length, then the body.
    ///
    /// # Errors
    /// Returns a length error when the body exceeds the frame limit.
    pub fn encode_frame(&self) -> Result<Vec<u8>, PlaceWireError> {
        let body = self.encode_body();
        if body.len() > MAX_FRAME {
            return Err(PlaceWireError::Length);
        }
        let len = u32::try_from(body.len()).map_err(|_| PlaceWireError::Length)?;
        let mut out = Vec::with_capacity(body.len() + 4);
        out.extend_from_slice(&len.to_be_bytes());
        out.extend_from_slice(&body);
        Ok(out)
    }

    /// Decodes a framed message.
    ///
    /// # Errors
    ///
    /// [`PlaceWireError`].
    pub fn decode_frame(frame: &[u8]) -> Result<Self, PlaceWireError> {
        let (prefix, body) = frame.split_at_checked(4).ok_or(PlaceWireError::Length)?;
        let len = u32::from_be_bytes([prefix[0], prefix[1], prefix[2], prefix[3]]);
        if usize::try_from(len).ok() != Some(body.len()) {
            return Err(PlaceWireError::Length);
        }
        Self::decode_body(body)
    }

    /// Decodes a body.
    ///
    /// # Errors
    ///
    /// [`PlaceWireError`].
    pub fn decode_body(body: &[u8]) -> Result<Self, PlaceWireError> {
        if body.len() > MAX_FRAME {
            return Err(PlaceWireError::Length);
        }
        let Value::Map(map) = bcbor::decode(body)? else {
            return Err(PlaceWireError::Field(0));
        };
        let f = Fields(&map);
        Ok(match f.message_kind()? {
            1 => Self::MoveRequest {
                log_id: LogId::from_bytes(f.bytes32(1)?),
                target: NodeId::from_bytes(f.bytes32(2)?),
            },
            2 => Self::Prepare {
                probe: match map.get(&9) {
                    None => false,
                    Some(Value::Bool(true)) => true,
                    _ => return Err(PlaceWireError::Field(9)),
                },
                attempt: f.uint(8)?,
                log_id: LogId::from_bytes(f.bytes32(1)?),
                from: f.epoch(2)?,
                proposed: f.epoch(3)?,
                store_format: f.uint(4)?,
                runtime_parity: f.text(5)?,
            },
            3 => Self::Prepared {
                id: f.move_identity()?,
                complete: f.pos(1)?,
            },
            4 => Self::Refused {
                id: f.move_identity()?,
                reason: f.text(1)?,
                detail: f.detail(2)?,
            },
            5 => Self::Verified {
                id: f.move_identity()?,
                checkpoint: f.pos(1)?,
            },
            6 => Self::VerifyFailed {
                id: f.move_identity()?,
                diffs: f.diffs(1)?,
                refs_mismatch: match map.get(&2) {
                    Some(Value::Bool(b)) => *b,
                    _ => return Err(PlaceWireError::Field(2)),
                },
            },
            7 => {
                let seal = f.bytes(1)?;
                if seal.len() != SIGNED_LEN {
                    return Err(PlaceWireError::Field(1));
                }
                Self::Commit {
                    id: f.move_identity()?,
                    seal,
                }
            }
            8 => Self::Abort {
                id: f.move_identity()?,
                reason: f.text(1)?,
            },
            kind => Self::decode_coordination_fields(&f, kind)?,
        })
    }

    fn decode_coordination_fields(f: &Fields<'_>, kind: u64) -> Result<Self, PlaceWireError> {
        Ok(match kind {
            9 => Self::ClaimRequest {
                log_id: LogId::from_bytes(f.bytes32(1)?),
                epoch: f.epoch(2)?,
                parent: f.pos(3)?,
                reason: match Reason::from_code(f.uint(4)?) {
                    Some(reason @ (Reason::Failover | Reason::Takeover)) => reason,
                    _ => return Err(PlaceWireError::Field(4)),
                },
            },
            10 => Self::ClaimVote {
                vote: SignedVote::from_value(f.get(1)?).map_err(|_| PlaceWireError::Field(1))?,
            },
            11 => Self::ClaimRefused { reason: f.text(1)? },
            kind @ (13 | 14) => f.check_message(kind)?,
            15 => {
                let Value::Bool(set) = f.get(2)? else {
                    return Err(PlaceWireError::Field(2));
                };
                Self::DrainRequest {
                    nonce: f.uint(1)?,
                    set: *set,
                }
            }
            16 => Self::DrainStatement {
                nonce: f.uint(1)?,
                held: f.uint(2)?,
                open: f.uint(3)?,
                unresolved: f.uint(4)?,
                membership_head: f.bytes32(5)?,
                gate_epoch: f.uint(6)?,
            },
            _ => Self::Fenced(FencedReport {
                log_id: LogId::from_bytes(f.bytes32(1)?),
                epoch: f.epoch(2)?,
                head: f.pos(3)?,
            }),
        })
    }
}

fn diff_value((path, expected, actual): &Diff) -> Value {
    Value::Array(vec![
        Value::Text(path.clone()),
        bytes(expected),
        actual.map_or(Value::Null, |a| bytes(&a)),
    ])
}

fn bytes(b: &[u8]) -> Value {
    Value::Bytes(b.to_vec())
}

fn valid_overflow_marker(last: Option<&Value>) -> bool {
    let Some(Value::Text(marker)) = last else {
        return false;
    };
    marker
        .strip_prefix("…+")
        .and_then(|n| n.parse::<u64>().ok())
        .is_some_and(|n| n > 0)
}

struct Fields<'a>(&'a BTreeMap<u64, Value>);

impl Fields<'_> {
    fn move_identity(&self) -> Result<MoveId, PlaceWireError> {
        Ok(MoveId {
            log_id: LogId::from_bytes(self.bytes32(6)?),
            proposed: self.epoch(7)?,
            attempt: self.uint(8)?,
        })
    }

    fn message_kind(&self) -> Result<u64, PlaceWireError> {
        let kind = self.uint(0)?;
        let allowed: u64 = match kind {
            1 | 4 | 6 | 15 => 2,
            16 => 6,
            2 => 5,
            3 | 5 | 7 | 8 | 10 | 11 => 1,
            9 | 13 => 4,
            12 | 14 => 3,
            other => return Err(PlaceWireError::UnknownType(other)),
        };
        if let Some(extra) = self.0.keys().find(|&&key| {
            let identity = (kind == 2 && matches!(key, 8 | 9))
                || ((3..=8).contains(&kind) && (6..=8).contains(&key));
            key > allowed && key < 64 && !identity
        }) {
            return Err(PlaceWireError::Field(*extra));
        }
        Ok(kind)
    }

    /// The A2 messages (types 13 and 14).
    fn check_message(&self, kind: u64) -> Result<PlaceMessage, PlaceWireError> {
        Ok(if kind == 13 {
            PlaceMessage::MoveCheck {
                log_id: LogId::from_bytes(self.bytes32(1)?),
                store_format: self.uint(2)?,
                runtime_parity: self.text(3)?,
                nonce: self.uint(4)?,
            }
        } else {
            PlaceMessage::MoveCheckResult {
                nonce: self.uint(1)?,
                reason: self.text(2)?,
                detail: self.detail(3)?,
            }
        })
    }

    fn get(&self, key: u64) -> Result<&Value, PlaceWireError> {
        self.0.get(&key).ok_or(PlaceWireError::Field(key))
    }

    fn uint(&self, key: u64) -> Result<u64, PlaceWireError> {
        match self.get(key)? {
            Value::Uint(n) => Ok(*n),
            _ => Err(PlaceWireError::Field(key)),
        }
    }

    fn text(&self, key: u64) -> Result<String, PlaceWireError> {
        match self.get(key)? {
            Value::Text(t) => Ok(t.clone()),
            _ => Err(PlaceWireError::Field(key)),
        }
    }

    fn detail(&self, key: u64) -> Result<Vec<String>, PlaceWireError> {
        let Some(value) = self.0.get(&key) else {
            return Ok(Vec::new());
        };
        let Value::Array(items) = value else {
            return Err(PlaceWireError::Field(key));
        };
        if items.is_empty() || items.len() > DETAIL_LIMIT + 1 {
            return Err(PlaceWireError::Field(key));
        }
        if items.len() > DETAIL_LIMIT && !valid_overflow_marker(items.last()) {
            return Err(PlaceWireError::Field(key));
        }
        items
            .iter()
            .map(|item| match item {
                Value::Text(text) => Ok(text.clone()),
                _ => Err(PlaceWireError::Field(key)),
            })
            .collect()
    }

    fn bytes(&self, key: u64) -> Result<Vec<u8>, PlaceWireError> {
        match self.get(key)? {
            Value::Bytes(b) => Ok(b.clone()),
            _ => Err(PlaceWireError::Field(key)),
        }
    }

    fn bytes32(&self, key: u64) -> Result<[u8; 32], PlaceWireError> {
        <[u8; 32]>::try_from(self.bytes(key)?.as_slice()).map_err(|_| PlaceWireError::Field(key))
    }

    fn epoch(&self, key: u64) -> Result<Epoch, PlaceWireError> {
        crate::vote::epoch(Some(self.get(key)?)).map_err(|_| PlaceWireError::Field(key))
    }

    fn pos(&self, key: u64) -> Result<Pos, PlaceWireError> {
        let Value::Map(pos) = self.get(key)? else {
            return Err(PlaceWireError::Field(key));
        };
        match (pos.get(&0), pos.get(&1), pos.len()) {
            (Some(Value::Uint(seq)), Some(Value::Bytes(hash)), 2) => Ok(Pos {
                seq: *seq,
                hash: EntryHash::from_bytes(
                    <[u8; 32]>::try_from(hash.as_slice())
                        .map_err(|_| PlaceWireError::Field(key))?,
                ),
            }),
            _ => Err(PlaceWireError::Field(key)),
        }
    }

    fn diffs(&self, key: u64) -> Result<Vec<Diff>, PlaceWireError> {
        let Value::Array(items) = self.get(key)? else {
            return Err(PlaceWireError::Field(key));
        };
        let sha = |v: &Value| match v {
            Value::Bytes(b) => <[u8; 32]>::try_from(b.as_slice()).ok(),
            _ => None,
        };
        items
            .iter()
            .map(|item| match item {
                Value::Array(parts) => match parts.as_slice() {
                    [Value::Text(path), expected, actual] => Ok((
                        path.clone(),
                        sha(expected).ok_or(PlaceWireError::Field(key))?,
                        match actual {
                            Value::Null => None,
                            other => Some(sha(other).ok_or(PlaceWireError::Field(key))?),
                        },
                    )),
                    _ => Err(PlaceWireError::Field(key)),
                },
                _ => Err(PlaceWireError::Field(key)),
            })
            .collect()
    }
}
