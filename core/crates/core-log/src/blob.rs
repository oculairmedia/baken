//! `baken/blob/1`: log payloads fetched by hash (log-v1 §9.8).
//!
//! An entry whose payload travelled as `0` (by hash) is stored with its payload missing. The
//! requester asks a peer for the bytes with `get`; the responder answers `blob` and chunks, or an
//! `error`. Everything here is pure: the responder's [`lookup`] and [`chunks`], the requester's
//! [`Assembly`] (bounds and the BLAKE3 check) and [`attach`]. The node runs the streams.
//!
//! Framing is [`crate::wire::frame_codec`]'s: a `u32 BE` length, then a BCBOR map whose key 0 is the
//! type, at most `MAX_FRAME` bytes.

use ::bytes::{Bytes, BytesMut};
use core_proto::bcbor::{self, Value};
use core_store::{BlobHash, LogId, LogStore, PayloadState, StoreError, StoredEntry};
use thiserror::Error;
use tokio_util::codec::Encoder as _;

use crate::agent_log::{AgentLog, Incoming, LogError, Received};
use crate::hashes::payload_hash;
use crate::header::SignedEntry;
use crate::judge::ClaimJudge;
use crate::value::{Fields, ShapeError, bytes, map, text, uint};
use crate::wire::{WireError, frame_codec};
use crate::{MAX_FRAME, MAX_PAYLOAD};

/// The largest `chunk`; a chunk frame stays well under `MAX_FRAME`.
pub const BLOB_CHUNK: usize = 768 * 1024;
/// Exchanges a responder serves at once (more are answered `busy`).
pub const BLOB_SERVES: usize = 4;
/// Fetches a requester runs at once.
pub const BLOB_FETCHES: usize = 4;
/// How long either side waits for each frame it reads, and for each frame it writes to be taken.
pub const BLOB_FRAME_TIMEOUT_MS: u64 = 30_000;

/// Message type numbers.
pub mod msg {
    /// `get`.
    pub const GET: u64 = 1;
    /// `blob`.
    pub const BLOB: u64 = 2;
    /// `chunk`.
    pub const CHUNK: u64 = 3;
    /// `error`.
    pub const ERROR: u64 = 4;
}

/// The codes an `error` carries.
pub mod code {
    /// The responder holds no stored payload with that hash.
    pub const NOT_FOUND: &str = "not_found";
    /// The responder is serving `BLOB_SERVES` exchanges already.
    pub const BUSY: &str = "busy";
    /// The first frame was not a `get`.
    pub const BAD_REQUEST: &str = "bad_request";
}

/// A `baken/blob/1` message.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum BlobMessage {
    /// Type 1: the requester asks for a payload.
    Get {
        /// The payload hash (`blake3(payload)`).
        hash: BlobHash,
    },
    /// Type 2: the responder has it; `len` bytes of chunks follow.
    Blob {
        /// The payload hash.
        hash: BlobHash,
        /// Its length.
        len: u64,
    },
    /// Type 3: the next bytes, 1 to `BLOB_CHUNK` of them.
    Chunk(Vec<u8>),
    /// Type 4: the exchange is refused.
    Error {
        /// One of [`code`].
        code: String,
    },
}

impl BlobMessage {
    fn to_value(&self) -> Value {
        match self {
            Self::Get { hash } => map([(0, uint(msg::GET)), (1, bytes(hash.as_bytes()))]),
            Self::Blob { hash, len } => map([
                (0, uint(msg::BLOB)),
                (1, bytes(hash.as_bytes())),
                (2, uint(*len)),
            ]),
            Self::Chunk(chunk) => map([(0, uint(msg::CHUNK)), (1, bytes(chunk))]),
            Self::Error { code } => map([(0, uint(msg::ERROR)), (1, text(code))]),
        }
    }

    /// The canonical BCBOR body (without the length prefix).
    #[must_use]
    pub fn encode_body(&self) -> Vec<u8> {
        bcbor::encode(&self.to_value())
    }

    /// The framed bytes: `u32 BE` length, then the body.
    ///
    /// # Panics
    ///
    /// When the body is longer than `MAX_FRAME`; a chunk of at most `BLOB_CHUNK` never is.
    #[must_use]
    pub fn encode_frame(&self) -> Vec<u8> {
        let mut out = BytesMut::new();
        frame_codec()
            .encode(Bytes::from(self.encode_body()), &mut out)
            .expect("a blob message body fits in MAX_FRAME");
        out.to_vec()
    }

    /// Decodes a body (without the length prefix).
    ///
    /// # Errors
    ///
    /// [`WireError`] for non-canonical BCBOR, a broken shape, a bound broken (`invalid`) or an
    /// unknown type.
    pub fn decode_body(body: &[u8]) -> Result<Self, WireError> {
        if body.len() > MAX_FRAME {
            return Err(WireError::TooLarge);
        }
        let value = bcbor::decode(body).map_err(ShapeError::from)?;
        let f = Fields::of(&value)?;
        let hash = |key| f.bytes32(key).map(BlobHash::from_bytes);
        Ok(match f.uint(0)? {
            msg::GET => Self::Get { hash: hash(1)? },
            msg::BLOB => Self::Blob {
                hash: hash(1)?,
                len: bounded_len(f.uint(2)?)?,
            },
            msg::CHUNK => Self::Chunk(bounded_chunk(f.bytes(1)?)?),
            msg::ERROR => Self::Error { code: f.text(1)? },
            other => return Err(WireError::UnknownType(other)),
        })
    }
}

fn bounded_len(len: u64) -> Result<u64, ShapeError> {
    if len > MAX_PAYLOAD {
        return Err(ShapeError::Invalid(format!(
            "blob len {len} above MAX_PAYLOAD"
        )));
    }
    Ok(len)
}

fn bounded_chunk(chunk: Vec<u8>) -> Result<Vec<u8>, ShapeError> {
    if chunk.is_empty() || chunk.len() > BLOB_CHUNK {
        return Err(ShapeError::Invalid(format!(
            "chunk of {} bytes",
            chunk.len()
        )));
    }
    Ok(chunk)
}

/// The responder's lookup (R-56): the bytes of `hash` while a stored entry holds them as its
/// payload, else `None` (`not_found`). No other blob is reachable.
///
/// # Errors
///
/// A [`StoreError`] from the backend.
pub fn lookup<S: LogStore + ?Sized>(
    store: &S,
    hash: &BlobHash,
) -> Result<Option<Vec<u8>>, StoreError> {
    if store.payload_refs(hash)? == 0 {
        return Ok(None);
    }
    store.blob(hash)
}

/// The `chunk` messages carrying `bytes`, in order, each at most `BLOB_CHUNK`.
pub fn chunks(bytes: &[u8]) -> impl Iterator<Item = BlobMessage> + '_ {
    bytes
        .chunks(BLOB_CHUNK)
        .map(|chunk| BlobMessage::Chunk(chunk.to_vec()))
}

/// Why a fetch got no payload.
#[derive(Clone, Debug, Error, PartialEq, Eq)]
pub enum FetchError {
    /// The responder answered `error` with this code.
    #[error("refused: {0}")]
    Refused(String),
    /// The responder broke the exchange (wrong hash or length, an extra chunk, a frame out of
    /// order).
    #[error("protocol")]
    Protocol,
    /// The bytes do not hash to the entry's payload hash; they were discarded.
    #[error("hash mismatch")]
    HashMismatch,
    /// A frame did not decode.
    #[error("wire: {0}")]
    Wire(#[from] WireError),
}

impl FetchError {
    /// The stable code (log-v1 §9.8).
    #[must_use]
    pub fn code(&self) -> String {
        match self {
            Self::Refused(code) => code.clone(),
            Self::Protocol => "protocol".into(),
            Self::HashMismatch => "hash_mismatch".into(),
            Self::Wire(wire) => wire.code(),
        }
    }
}

/// What [`Assembly::push`] needs next.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Step {
    /// More chunks.
    More,
    /// The whole payload, its length and hash verified.
    Done(Vec<u8>),
}

/// The requester's side of one exchange (R-58): checks the `blob` header against the entry,
/// gathers chunks up to its length and verifies the BLAKE3 hash.
#[derive(Debug)]
pub struct Assembly {
    hash: BlobHash,
    len: u64,
    bytes: Option<Vec<u8>>,
}

impl Assembly {
    /// An exchange for `entry`'s payload.
    #[must_use]
    pub const fn new(entry: &StoredEntry) -> Self {
        Self {
            hash: entry.payload_hash,
            len: entry.payload_len,
            bytes: None,
        }
    }

    /// The `get` to send.
    #[must_use]
    pub const fn request(&self) -> BlobMessage {
        BlobMessage::Get { hash: self.hash }
    }

    /// Takes the next message.
    ///
    /// # Errors
    ///
    /// [`FetchError`]; the exchange is over and nothing may be stored.
    pub fn push(&mut self, message: BlobMessage) -> Result<Step, FetchError> {
        match (self.bytes.is_some(), message) {
            (false, BlobMessage::Blob { hash, len }) => self.start(hash, len),
            (false, BlobMessage::Error { code }) => Err(FetchError::Refused(code)),
            (true, BlobMessage::Chunk(chunk)) => self.take(&chunk),
            _ => Err(FetchError::Protocol),
        }
    }

    fn start(&mut self, hash: BlobHash, len: u64) -> Result<Step, FetchError> {
        if hash != self.hash || len != self.len {
            return Err(FetchError::Protocol);
        }
        let capacity = usize::try_from(len).map_err(|_| FetchError::Protocol)?;
        self.bytes = Some(Vec::with_capacity(capacity));
        self.finish_if_complete()
    }

    fn take(&mut self, chunk: &[u8]) -> Result<Step, FetchError> {
        let bytes = self.bytes.as_mut().ok_or(FetchError::Protocol)?;
        if (bytes.len() + chunk.len()) as u64 > self.len {
            return Err(FetchError::Protocol);
        }
        bytes.extend_from_slice(chunk);
        self.finish_if_complete()
    }

    fn finish_if_complete(&mut self) -> Result<Step, FetchError> {
        let held = self.bytes.as_ref().map_or(0, Vec::len) as u64;
        if held < self.len {
            return Ok(Step::More);
        }
        let bytes = self.bytes.take().unwrap_or_default();
        if payload_hash(&bytes) != self.hash {
            return Err(FetchError::HashMismatch);
        }
        Ok(Step::Done(bytes))
    }
}

/// Attaches fetched bytes to `entry` exactly as an inline payload of the same entry would be
/// (V2, the payload decode, the segment's `complete_seq`), inside the caller's transaction.
///
/// # Errors
///
/// [`LogError`] when the stored header no longer verifies or the bytes are refused.
pub fn attach<S: LogStore + ?Sized, J: ClaimJudge + ?Sized>(
    log: &AgentLog<'_, J>,
    store: &mut S,
    entry: &StoredEntry,
    bytes: Vec<u8>,
) -> Result<Received, LogError> {
    let signed = SignedEntry::from_stored(entry)?;
    log.receive(store, &signed, &Incoming::Inline(bytes))
}

/// Every stored entry of `log_id` whose payload is missing (pruned ones are not), in epoch then
/// seq order.
///
/// # Errors
///
/// A [`StoreError`] from the backend.
pub fn missing_payloads<S: LogStore + ?Sized>(
    store: &S,
    log_id: &LogId,
) -> Result<Vec<StoredEntry>, StoreError> {
    let mut out = Vec::new();
    for segment in store.segments(log_id)? {
        let entries = store.segment_entries(log_id, &segment.epoch, 0, usize::MAX)?;
        out.extend(
            entries
                .into_iter()
                .filter(|entry| entry.payload_state == PayloadState::Missing),
        );
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry_for(payload: &[u8]) -> StoredEntry {
        StoredEntry {
            entry_hash: core_store::EntryHash::from_bytes([1; 32]),
            log_id: LogId::from_bytes([2; 32]),
            epoch: core_proto::Epoch {
                n: 1,
                claimant: core_proto::NodeId::from_bytes([3; 32]),
            },
            seq: 1,
            prev: core_store::EntryHash::from_bytes([4; 32]),
            kind: 0x0100,
            flags: 0,
            header: vec![0; 168],
            signature: [0; 64],
            payload_hash: payload_hash(payload),
            payload_len: payload.len() as u64,
            payload_state: PayloadState::Missing,
        }
    }

    fn run(entry: &StoredEntry, messages: Vec<BlobMessage>) -> Result<Step, FetchError> {
        let mut assembly = Assembly::new(entry);
        let mut last = Ok(Step::More);
        for message in messages {
            last = assembly.push(message);
            if last != Ok(Step::More) {
                break;
            }
        }
        last
    }

    #[test]
    fn a_chunked_payload_assembles_and_verifies() {
        let payload = vec![7_u8; BLOB_CHUNK * 2 + 5];
        let entry = entry_for(&payload);
        let mut messages = vec![BlobMessage::Blob {
            hash: entry.payload_hash,
            len: entry.payload_len,
        }];
        messages.extend(chunks(&payload));
        assert_eq!(messages.len(), 4);
        assert_eq!(run(&entry, messages), Ok(Step::Done(payload)));
    }

    #[test]
    fn bytes_that_do_not_hash_to_the_entry_are_refused() {
        let payload = vec![7_u8; 1_000];
        let entry = entry_for(&payload);
        let mut forged = payload;
        forged[10] ^= 1;
        let mut messages = vec![BlobMessage::Blob {
            hash: entry.payload_hash,
            len: entry.payload_len,
        }];
        messages.extend(chunks(&forged));
        assert_eq!(run(&entry, messages), Err(FetchError::HashMismatch));
    }

    #[test]
    fn a_wrong_header_an_extra_chunk_or_an_error_ends_the_exchange() {
        let payload = vec![1_u8; 10];
        let entry = entry_for(&payload);
        let wrong_len = vec![BlobMessage::Blob {
            hash: entry.payload_hash,
            len: 11,
        }];
        assert_eq!(run(&entry, wrong_len), Err(FetchError::Protocol));
        let too_much = vec![
            BlobMessage::Blob {
                hash: entry.payload_hash,
                len: 10,
            },
            BlobMessage::Chunk(vec![1; 11]),
        ];
        assert_eq!(run(&entry, too_much), Err(FetchError::Protocol));
        let chunk_first = vec![BlobMessage::Chunk(vec![1; 10])];
        assert_eq!(run(&entry, chunk_first), Err(FetchError::Protocol));
        let refused = vec![BlobMessage::Error {
            code: code::NOT_FOUND.into(),
        }];
        assert_eq!(
            run(&entry, refused).map_err(|e| e.code()),
            Err("not_found".into())
        );
    }

    #[test]
    fn bounds_are_checked_on_decode() {
        let big = map([
            (0, uint(msg::BLOB)),
            (1, bytes(&[0; 32])),
            (2, uint(MAX_PAYLOAD + 1)),
        ]);
        let empty = map([(0, uint(msg::CHUNK)), (1, bytes(&[]))]);
        let oversize = map([(0, uint(msg::CHUNK)), (1, bytes(&vec![0; BLOB_CHUNK + 1]))]);
        for body in [big, empty, oversize] {
            let err = BlobMessage::decode_body(&bcbor::encode(&body)).expect_err("bound");
            assert_eq!(err.code(), "invalid");
        }
    }
}
