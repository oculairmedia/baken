//! `baken/blob/1` on the node (node-v1 N-7a; the exchange is log-v1 §9.8).
//!
//! The responder ([`BlobHandler`]) serves payloads it holds, at most `BLOB_SERVES` at once. The
//! requester fetches every payload a log session leaves missing: entries a session stores (from
//! that peer first, then from every other peer the node knows) and, when a session starts, every
//! missing payload the node holds (from that peer). At most `BLOB_FETCHES` fetches run at once and
//! one per payload hash. Bytes are verified by `core_log::blob::Assembly` and attached in one
//! transaction; the log's actor then re-evaluates.

use std::collections::BTreeSet;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use async_trait::async_trait;
use bytes::Bytes;
use core_carrier::{ByteStream, StreamHandler, StreamLink};
use core_log::blob::{
    self, Assembly, BLOB_FETCHES, BLOB_FRAME_TIMEOUT_MS, BLOB_SERVES, BlobMessage, Step, code,
};
use core_log::wire::frame_codec;
use core_log::{AgentLog, SessionEvent};
use core_proto::NodeId;
use core_store::{BlobHash, EntryHash, LogId, PayloadState, Store, StoredEntry};
use futures::{SinkExt as _, StreamExt as _};
use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};
use tokio::sync::Semaphore;
use tokio_util::codec::{Framed, LengthDelimitedCodec};

use crate::actor::Command;
use crate::node::{Inner, Node, NodeError};
use crate::wire::BLOB_ALPN;

type Frames = Framed<Box<dyn ByteStream>, LengthDelimitedCodec>;

/// The node's blob state: the two bounds and the payload hashes being fetched.
pub(crate) struct Blobs {
    serving: Arc<Semaphore>,
    fetching: Arc<Semaphore>,
    in_flight: Mutex<BTreeSet<BlobHash>>,
}

impl Blobs {
    pub(crate) fn new() -> Self {
        Self {
            serving: Arc::new(Semaphore::new(BLOB_SERVES)),
            fetching: Arc::new(Semaphore::new(BLOB_FETCHES)),
            in_flight: Mutex::new(BTreeSet::new()),
        }
    }

    /// Marks `hash` in flight; `false` when it already was.
    fn claim(&self, hash: BlobHash) -> bool {
        self.in_flight
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(hash)
    }

    fn release(&self, hash: &BlobHash) {
        self.in_flight
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .remove(hash);
    }
}

fn frame_timeout() -> Duration {
    Duration::from_millis(BLOB_FRAME_TIMEOUT_MS)
}

/// The next frame body, or the code of why there is none.
async fn next_body(frames: &mut Frames) -> Result<Bytes, String> {
    match tokio::time::timeout(frame_timeout(), frames.next()).await {
        Err(_) => Err("timeout".into()),
        Ok(None) => Err("closed".into()),
        Ok(Some(Err(_))) => Err("too_large".into()),
        Ok(Some(Ok(body))) => Ok(body.freeze()),
    }
}

async fn send(frames: &mut Frames, message: &BlobMessage) -> Result<(), String> {
    frames
        .send(Bytes::from(message.encode_body()))
        .await
        .map_err(|_| "closed".to_owned())
}

/// Ends our side of the exchange and waits for the other side to close, so nothing written is
/// lost to a reset.
async fn finish(frames: Frames) {
    let mut stream = frames.into_inner();
    let _ = stream.shutdown().await;
    let mut sink = Vec::new();
    let _ = tokio::time::timeout(frame_timeout(), stream.read_to_end(&mut sink)).await;
}

/// One requester exchange over `stream`: `get`, then the verified payload.
async fn request(stream: Box<dyn ByteStream>, entry: &StoredEntry) -> Result<Vec<u8>, String> {
    let mut assembly = Assembly::new(entry);
    let mut frames = Framed::new(stream, frame_codec());
    send(&mut frames, &assembly.request()).await?;
    loop {
        let body = next_body(&mut frames).await?;
        let message = BlobMessage::decode_body(&body).map_err(|e| e.code())?;
        if let Step::Done(bytes) = assembly.push(message).map_err(|e| e.code())? {
            finish(frames).await;
            return Ok(bytes);
        }
    }
}

impl<S: Store + 'static> Inner<S> {
    /// A log session's event: fetch the missing payloads of the entries it stored (R-59).
    pub(crate) fn on_blob_event(self: &Arc<Self>, peer: NodeId, event: &SessionEvent) {
        let SessionEvent::Stored { entries, .. } = event else {
            return;
        };
        for entry in self.missing_among(entries) {
            self.spawn_fetch(entry, peer, true);
        }
    }

    /// A log session with `peer` started: ask it for every payload this node lacks (R-59).
    pub(crate) fn sweep_missing(self: &Arc<Self>, peer: NodeId) {
        let missing = self.store.read(|txn| {
            let mut out = Vec::new();
            for log_id in txn.logs()? {
                out.extend(blob::missing_payloads(txn, &log_id)?);
            }
            Ok::<_, core_store::StoreError>(out)
        });
        for entry in missing.unwrap_or_default() {
            self.spawn_fetch(entry, peer, false);
        }
    }

    fn missing_among(&self, hashes: &[EntryHash]) -> Vec<StoredEntry> {
        self.store
            .read(|txn| {
                let mut out = Vec::new();
                for hash in hashes {
                    if let Some(entry) = txn.entry(hash)?
                        && entry.payload_state == PayloadState::Missing
                    {
                        out.push(entry);
                    }
                }
                Ok::<_, core_store::StoreError>(out)
            })
            .unwrap_or_default()
    }

    /// Fetches `entry`'s payload in the background: from `first`, then (with `fallback`) from
    /// every other peer the node knows, until one serves it.
    fn spawn_fetch(self: &Arc<Self>, entry: StoredEntry, first: NodeId, fallback: bool) {
        if !self.blobs.claim(entry.payload_hash) {
            return;
        }
        let inner = Arc::clone(self);
        tokio::spawn(async move {
            let mut candidates = vec![first];
            if fallback {
                candidates.extend(inner.known_peers().into_iter().filter(|p| *p != first));
            }
            for peer in candidates {
                if inner.fetch_from(peer, &entry).await.is_ok() {
                    break;
                }
            }
            inner.blobs.release(&entry.payload_hash);
        });
    }

    fn known_peers(&self) -> Vec<NodeId> {
        let mut peers: BTreeSet<NodeId> = self.peer_ids().into_iter().collect();
        peers.remove(&self.id);
        peers.into_iter().collect()
    }

    /// Fetches `entry`'s payload from `peer`, verifies and attaches it. The error is the
    /// exchange's code (`not_found`, `hash_mismatch`, `protocol`, `timeout`, ...).
    pub(crate) async fn fetch_from(
        self: &Arc<Self>,
        peer: NodeId,
        entry: &StoredEntry,
    ) -> Result<(), String> {
        let _permit = self
            .blobs
            .fetching
            .acquire()
            .await
            .map_err(|_| "stopped".to_owned())?;
        let link = self
            .carrier
            .dial_stream(&self.addr(peer), BLOB_ALPN)
            .await
            .map_err(|_| "unreachable".to_owned())?;
        let bytes = request(link.stream, entry).await?;
        self.attach_fetched(entry, bytes)
            .map_err(|e| e.to_string())?;
        self.heard(peer);
        self.notify_log(entry.log_id);
        Ok(())
    }

    fn attach_fetched(&self, entry: &StoredEntry, bytes: Vec<u8>) -> Result<(), NodeError> {
        let judge = self.judge();
        let log = AgentLog::new(entry.log_id, &judge);
        self.store
            .write(|txn| blob::attach(&log, txn, entry, bytes))?;
        Ok(())
    }

    fn notify_log(self: &Arc<Self>, log_id: LogId) {
        self.actor(log_id).send(Command::LogChanged);
    }

    /// The responder's answer to the first frame of an exchange (R-55, R-56).
    fn answer(&self, body: Result<Bytes, String>) -> (BlobMessage, Option<Vec<u8>>) {
        let error = |code: &str| {
            (
                BlobMessage::Error {
                    code: code.to_owned(),
                },
                None,
            )
        };
        let Ok(Ok(BlobMessage::Get { hash })) = body.map(|b| BlobMessage::decode_body(&b)) else {
            return error(code::BAD_REQUEST);
        };
        match self.store.read(|txn| blob::lookup(txn, &hash)) {
            Ok(Some(bytes)) => (
                BlobMessage::Blob {
                    hash,
                    len: bytes.len() as u64,
                },
                Some(bytes),
            ),
            _ => error(code::NOT_FOUND),
        }
    }
}

/// Serves `baken/blob/1` (members only, through the node's access hook).
pub(crate) struct BlobHandler<S> {
    pub(crate) inner: Arc<Inner<S>>,
}

impl<S: Store + 'static> BlobHandler<S> {
    async fn respond(&self, frames: &mut Frames) -> Result<(), String> {
        let body = next_body(frames).await;
        let Ok(_permit) = Arc::clone(&self.inner.blobs.serving).try_acquire_owned() else {
            let busy = BlobMessage::Error {
                code: code::BUSY.into(),
            };
            return send(frames, &busy).await;
        };
        let (head, bytes) = self.inner.answer(body);
        send(frames, &head).await?;
        for chunk in blob::chunks(bytes.as_deref().unwrap_or_default()) {
            send(frames, &chunk).await?;
        }
        Ok(())
    }
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for BlobHandler<S> {
    async fn serve(&self, link: StreamLink) {
        let mut frames = Framed::new(link.stream, frame_codec());
        if self.respond(&mut frames).await.is_ok() {
            finish(frames).await;
        }
    }
}

impl<S: Store + 'static> Node<S> {
    /// Fetches the payload of the stored entry `entry` from `peer` over `baken/blob/1`, verifies
    /// it and attaches it (log-v1 §9.8). A payload already held is a no-op.
    ///
    /// # Errors
    ///
    /// [`NodeError::Refused`] with the exchange's code (`not_found`, `busy`, `hash_mismatch`,
    /// `protocol`, `timeout`, `unreachable`, ...); [`NodeError::Stopped`] when the node stopped.
    pub async fn fetch_payload(&self, peer: NodeId, entry: EntryHash) -> Result<(), NodeError> {
        let inner = Arc::clone(&self.inner);
        let stored = inner
            .store
            .read(|txn| txn.entry(&entry))?
            .ok_or_else(|| NodeError::Refused("unknown entry".into()))?;
        if stored.payload_state != PayloadState::Missing {
            return Ok(());
        }
        self.runtime()
            .spawn(async move { inner.fetch_from(peer, &stored).await })
            .await
            .map_err(|_| NodeError::Stopped)?
            .map_err(NodeError::Refused)
    }
}
