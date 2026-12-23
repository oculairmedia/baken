//! `baken/blob/1` on the node (node-v1 N-7a; the exchange is log-v1 §9.8).
//!
//! The responder ([`BlobHandler`]) serves payloads it holds, at most `BLOB_SERVES` at once; every
//! frame it writes, like every frame either side reads, has `BLOB_FRAME_TIMEOUT_MS`. The requester
//! fetches every payload a log session leaves missing: entries a session stores (from that peer
//! first, then from every other peer the node knows) and, when a session starts, every missing
//! payload the node holds (from that peer; the store scan runs on a blocking thread). At most
//! `BLOB_FETCHES` fetches run at once and one per payload hash: entries that share the hash wait on
//! that fetch and take the bytes from the local copy once it is attached, and an entry whose hash
//! the node already holds is attached from the local copy without a fetch. Bytes are verified by
//! `core_log::blob::Assembly` and attached in one transaction; the log's actor then re-evaluates.

use std::collections::btree_map::Entry as Slot;
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::ops::Range;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use async_trait::async_trait;
use bytes::Bytes;
use core_carrier::{ByteStream, StreamHandler, StreamLink};
use core_log::blob::{
    self, Assembly, BLOB_FETCHES, BLOB_FRAME_TIMEOUT_MS, BLOB_SERVES, BlobMessage, Step, code,
};
use core_log::wire::frame_codec;
use core_log::{AgentLog, LogError, SessionEvent};
use core_placement::MembershipJudge;
use core_proto::NodeId;
use core_proto::closure::Closure;
use core_store::log::MissingCursor;
use core_store::{BlobHash, EntryHash, LogId, PayloadState, Store, StoredEntry};
use futures::{SinkExt as _, StreamExt as _};
use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};
use tokio::sync::{Semaphore, watch};
use tokio_util::codec::{Framed, LengthDelimitedCodec};

use crate::actor::Command;
use crate::node::{Inner, Node, NodeError};
use crate::wire::BLOB_ALPN;

type Frames = Framed<Box<dyn ByteStream>, LengthDelimitedCodec>;

/// Claims are per hash, including overlapping session sweeps. Each distinct source
/// gets at most one attempt in a flight, in the order in which it was offered.
#[derive(Default)]
struct Flight {
    entries: BTreeSet<EntryHash>,
    seen: BTreeSet<NodeId>,
    pending: VecDeque<NodeId>,
}

type Flights = Arc<Mutex<BTreeMap<BlobHash, Flight>>>;

/// The single background worker for a hash. Dropping the worker, including before
/// its first poll, must leave a later session free to retry.
struct Fetch {
    flights: Flights,
    hash: Option<BlobHash>,
}

impl Fetch {
    fn next(&mut self) -> Option<(NodeId, Vec<EntryHash>)> {
        let hash = self.hash?;
        let mut flights = self.flights.lock().unwrap_or_else(PoisonError::into_inner);
        let flight = flights.get_mut(&hash)?;
        if let Some(peer) = flight.pending.pop_front() {
            return Some((peer, flight.entries.iter().copied().collect()));
        }
        // Retire under the same lock as the empty check. A concurrent sweep either
        // supplies another peer above or owns the next worker, never falls between.
        flights.remove(&hash);
        self.hash = None;
        None
    }

    /// The entry set only grows. Finish under the claim lock once all entries in
    /// the latest snapshot have been handled, otherwise include the late arrivals.
    fn waiters(&mut self, handled: usize) -> Option<Vec<EntryHash>> {
        let hash = self.hash?;
        let mut flights = self.flights.lock().unwrap_or_else(PoisonError::into_inner);
        let flight = flights.get(&hash)?;
        if flight.entries.len() > handled {
            return Some(flight.entries.iter().copied().collect());
        }
        flights.remove(&hash);
        self.hash = None;
        None
    }
}

impl Drop for Fetch {
    fn drop(&mut self) {
        if let Some(hash) = self.hash.take() {
            self.flights
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .remove(&hash);
        }
    }
}

const MISSING_PAGE_SIZE: usize = 128;
type MissingPage = Arc<Vec<StoredEntry>>;
type MissingPages = Mutex<BTreeMap<Option<MissingCursor>, watch::Receiver<Option<MissingPage>>>>;

pub(crate) struct Blobs {
    serving: Arc<Semaphore>,
    fetching: Arc<Semaphore>,
    in_flight: Flights,
    missing_pages: MissingPages,
}

impl Blobs {
    pub(crate) fn new() -> Self {
        Self {
            serving: Arc::new(Semaphore::new(BLOB_SERVES)),
            fetching: Arc::new(Semaphore::new(BLOB_FETCHES)),
            in_flight: Flights::default(),
            missing_pages: MissingPages::default(),
        }
    }

    fn claim(
        &self,
        entry: &StoredEntry,
        sources: impl IntoIterator<Item = NodeId>,
    ) -> Option<Fetch> {
        let mut flights = self
            .in_flight
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        let (flight, owner) = match flights.entry(entry.payload_hash) {
            Slot::Vacant(slot) => (slot.insert(Flight::default()), true),
            Slot::Occupied(slot) => (slot.into_mut(), false),
        };
        flight.entries.insert(entry.entry_hash);
        for peer in sources {
            if flight.seen.insert(peer) {
                flight.pending.push_back(peer);
            }
        }
        owner.then(|| Fetch {
            flights: Arc::clone(&self.in_flight),
            hash: Some(entry.payload_hash),
        })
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

/// Writes one frame. A peer that does not take it within the frame timeout (it stopped reading)
/// ends the exchange with `timeout`, so it cannot hold a serve slot for ever.
async fn send(frames: &mut Frames, message: &BlobMessage) -> Result<(), String> {
    let body = Bytes::from(message.encode_body());
    match tokio::time::timeout(frame_timeout(), frames.send(body)).await {
        Err(_) => Err("timeout".into()),
        Ok(Err(_)) => Err("closed".into()),
        Ok(Ok(())) => Ok(()),
    }
}

/// Ends our side of the exchange and waits (at most a frame timeout) for the other side to close,
/// so nothing written is lost to a reset.
async fn finish(frames: Frames) {
    let mut stream = frames.into_inner();
    let _ = tokio::time::timeout(frame_timeout(), async {
        let _ = stream.shutdown().await;
        let mut sink = Vec::new();
        let _ = stream.read_to_end(&mut sink).await;
    })
    .await;
}

/// The responder's side of one exchange (R-55 to R-57): reads the first frame, answers `busy` when
/// every serve slot is taken, else writes `answer`'s header and chunks while holding a slot.
async fn respond<F: Future<Output = Option<Vec<u8>>>>(
    frames: &mut Frames,
    serving: &Arc<Semaphore>,
    answer: impl FnOnce(Result<Bytes, String>) -> BlobMessage,
    mut read: impl FnMut(BlobHash, Range<usize>) -> F,
) -> Result<(), String> {
    let body = next_body(frames).await;
    let Ok(_permit) = Arc::clone(serving).try_acquire_owned() else {
        let busy = BlobMessage::Error {
            code: code::BUSY.into(),
        };
        return send(frames, &busy).await;
    };
    let head = answer(body);
    send(frames, &head).await?;
    let BlobMessage::Blob { hash, len } = head else {
        return Ok(());
    };
    let len = usize::try_from(len).map_err(|_| code::NOT_FOUND.to_owned())?;
    for start in (0..len).step_by(blob::BLOB_CHUNK) {
        let end = start.saturating_add(blob::BLOB_CHUNK).min(len);
        let chunk = read(hash, start..end)
            .await
            .ok_or_else(|| code::NOT_FOUND.to_owned())?;
        send(frames, &BlobMessage::Chunk(chunk)).await?;
    }
    Ok(())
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
            drop(self.spawn_fetch(&entry, peer, true));
        }
    }

    /// A log session started: register this peer as a source for each missing payload.
    /// Each page releases the store snapshot before scheduling fetches. On failure the next
    /// session starts from the beginning, not from a shared checkpoint.
    pub(crate) fn sweep_missing(self: &Arc<Self>, peer: NodeId) {
        let inner = Arc::clone(self);
        let mut presence = self.presence.subscribe();
        self.runtime.spawn(async move {
            let offline =
                presence.wait_for(|view| !view.iter().any(|p| p.node == peer && p.online));
            tokio::select! {
                biased;
                _ = offline => {},
                () = inner.sweep_missing_pages(peer) => {},
            }
        });
    }

    async fn sweep_missing_pages(self: &Arc<Self>, peer: NodeId) {
        let mut after = None;
        loop {
            let mut query = self.missing_page(after);
            let page = {
                let Ok(page) = query.wait_for(Option::is_some).await else {
                    return;
                };
                page.clone()
            };
            let Some(page) = page else { return };
            let fetches: Vec<_> = page
                .iter()
                .filter_map(|entry| self.spawn_fetch(entry, peer, false))
                .collect();
            if page.len() < MISSING_PAGE_SIZE {
                return;
            }
            after = page.last().map(StoredEntry::missing_cursor);
            // Backpressure only this sweep's new fetches, not another peer's existing claims.
            for fetch in fetches {
                let _ = fetch.await;
            }
        }
    }

    // Share only overlapping reads at the same cursor. A peer joining late still starts at
    // the beginning, and every waiter contributes its peer to the per-payload fetch claim.
    fn missing_page(
        self: &Arc<Self>,
        after: Option<MissingCursor>,
    ) -> watch::Receiver<Option<MissingPage>> {
        let mut pages = self
            .blobs
            .missing_pages
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        if let Some(query) = pages.get(&after) {
            return query.clone();
        }
        let (result, query) = watch::channel(None);
        pages.insert(after, query.clone());
        let inner = Arc::clone(self);
        self.runtime.spawn(async move {
            let scan = Arc::clone(&inner);
            let page = tokio::task::spawn_blocking(move || {
                scan.store
                    .read(|txn| txn.missing_entries(None, after, MISSING_PAGE_SIZE))
            })
            .await;
            inner
                .blobs
                .missing_pages
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .remove(&after);
            if let Ok(Ok(page)) = page {
                result.send_replace(Some(Arc::new(page)));
            }
        });
        query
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

    /// Register the session's source even if another peer is already serving the
    /// same hash. A stored-entry trigger also contributes the known fallback peers.
    fn spawn_fetch(
        self: &Arc<Self>,
        entry: &StoredEntry,
        first: NodeId,
        fallback: bool,
    ) -> Option<tokio::task::JoinHandle<()>> {
        let peers = if fallback {
            self.known_peers()
        } else {
            Vec::new()
        };
        let view = self.membership.view();
        let sources = std::iter::once(first)
            .chain(peers)
            .filter(|peer| self.can_replicate(&view, peer));
        self.blobs.claim(entry, sources).map(|fetch| {
            let inner = Arc::clone(self);
            self.runtime
                .spawn(async move { inner.fetch_any(fetch).await })
        })
    }

    async fn fetch_any(self: &Arc<Self>, mut fetch: Fetch) {
        while let Ok(_permit) = self.blobs.fetching.acquire().await {
            let Some((peer, hashes)) = fetch.next() else {
                return;
            };
            // A queued entry may have been pruned or filled, and either endpoint
            // may have lost its replication grant while the previous dial ran.
            let Some(entry) = self.missing_among(&hashes).into_iter().next() else {
                continue;
            };
            if self.try_source(peer, &entry).await
                && self.share_payload(&mut fetch, &entry.payload_hash)
            {
                return;
            }
        }
    }

    /// A concurrent prune can turn attach into a duplicate without storing the
    /// bytes. Keep the remaining sources until every waiter can use a real copy.
    fn share_payload(self: &Arc<Self>, fetch: &mut Fetch, hash: &BlobHash) -> bool {
        let mut handled = 0;
        while let Some(entries) = fetch.waiters(handled) {
            if self.held_len(hash).is_none() {
                return false;
            }
            for entry in self.missing_among(&entries) {
                if !self.attach_local(&entry) {
                    return false;
                }
            }
            handled = entries.len();
        }
        true
    }

    async fn try_source(self: &Arc<Self>, peer: NodeId, entry: &StoredEntry) -> bool {
        if self.attach_local(entry) {
            return true;
        }
        self.download(peer, entry).await.is_ok()
    }

    /// Attaches `entry`'s payload from the local copy another stored entry holds (R-56's
    /// `payload_refs > 0`), through the same checks as a fetched payload. `true` when the entry's
    /// payload is held afterwards, whether by this call or before it.
    fn attach_local(self: &Arc<Self>, entry: &StoredEntry) -> bool {
        match self.local_copy(entry) {
            Ok(Local::Held) => true,
            Ok(Local::Copy(bytes)) => self.attach_and_notify(entry, bytes),
            Ok(Local::Absent) | Err(_) => false,
        }
    }

    /// What the store holds for `entry`'s payload.
    fn local_copy(&self, entry: &StoredEntry) -> Result<Local, core_store::StoreError> {
        self.store.read(|txn| {
            let Some(current) = txn.entry(&entry.entry_hash)? else {
                return Ok(Local::Absent);
            };
            if current.payload_state != PayloadState::Missing {
                return Ok(Local::Held);
            }
            Ok(blob::lookup(txn, &entry.payload_hash)?.map_or(Local::Absent, Local::Copy))
        })
    }

    /// Attaches `bytes` as `entry`'s payload; on success the log's actor re-evaluates.
    fn attach_and_notify(self: &Arc<Self>, entry: &StoredEntry, bytes: Vec<u8>) -> bool {
        let attached = self.attach_fetched(entry, bytes, None).is_ok();
        if attached {
            self.notify_log(entry.log_id);
        }
        attached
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
        self.download(peer, entry).await
    }

    async fn download(self: &Arc<Self>, peer: NodeId, entry: &StoredEntry) -> Result<(), String> {
        let mut view = self.membership.subscribe();
        let target = self.addr(peer);
        let denial = Closure::PEER_NOT_ALLOWED.reason;
        let StreamLink { control, stream } = tokio::select! {
            biased;
            _ = view.wait_for(|members| !self.can_replicate(members, &peer)) => {
                return Err(denial.to_owned());
            }
            dial = tokio::time::timeout(frame_timeout(), self.carrier.dial_stream(&target, BLOB_ALPN)) => {
                dial.map_err(|_| "timeout".to_owned())?.map_err(|_| "unreachable".to_owned())?
            }
        };
        let mut response = Err(denial.to_owned());
        self.while_replicating(peer, control.as_ref(), async {
            response = request(stream, entry).await;
        })
        .await;
        self.attach_fetched(entry, response?, Some(peer))?;
        let members = view.borrow();
        if self.can_replicate(&members, &peer) {
            self.heard(peer);
        }
        drop(members);
        self.notify_log(entry.log_id);
        Ok(())
    }

    fn attach_fetched(
        &self,
        entry: &StoredEntry,
        bytes: Vec<u8>,
        peer: Option<NodeId>,
    ) -> Result<(), String> {
        let view = self.membership.subscribe();
        // A writer can have waited on the database after the last frame. Check
        // inside the transaction and use this same view for claim validation.
        let accepted = self
            .store
            .write(|txn| -> Result<bool, LogError> {
                let members = view.borrow();
                if peer.is_some_and(|id| !self.can_replicate(&members, &id)) {
                    return Ok(false);
                }
                let judge = MembershipJudge::new(&members, None);
                let log = AgentLog::new(entry.log_id, &judge);
                blob::attach(&log, txn, entry, bytes)?;
                Ok(true)
            })
            .map_err(|error| NodeError::from(error).to_string())?;
        if !accepted {
            return Err(Closure::PEER_NOT_ALLOWED.reason.to_owned());
        }
        Ok(())
    }

    fn notify_log(self: &Arc<Self>, log_id: LogId) {
        self.actor(log_id).send(Command::LogChanged);
    }

    /// The responder's answer to the first frame of an exchange (R-55, R-56).
    fn answer(&self, body: Result<Bytes, String>) -> BlobMessage {
        let Ok(Ok(BlobMessage::Get { hash })) = body.map(|b| BlobMessage::decode_body(&b)) else {
            return BlobMessage::Error {
                code: code::BAD_REQUEST.into(),
            };
        };
        match self.held_len(&hash) {
            Some(len) => BlobMessage::Blob { hash, len },
            None => BlobMessage::Error {
                code: code::NOT_FOUND.into(),
            },
        }
    }

    fn held_len(&self, hash: &BlobHash) -> Option<u64> {
        self.store
            .read(|txn| {
                if txn.payload_refs(hash)? == 0 {
                    return Ok(None);
                }
                txn.blob_len(hash)
            })
            .ok()
            .flatten()
    }

    /// Recheck the reference in each read transaction. Pruning after the header closes the
    /// stream before another chunk can be sent. Never hold the store lock across a socket write.
    async fn read_chunk(&self, hash: BlobHash, range: Range<usize>) -> Option<Vec<u8>> {
        let store = Arc::clone(&self.store);
        tokio::task::spawn_blocking(move || {
            store.read(|txn| {
                if txn.payload_refs(&hash)? == 0 {
                    return Ok(None);
                }
                txn.blob_range(&hash, range)
            })
        })
        .await
        .ok()?
        .ok()?
    }
}

/// What [`Inner::attach_local`] found.
enum Local {
    /// The entry's payload is no longer missing.
    Held,
    /// Another stored entry holds the payload: these bytes.
    Copy(Vec<u8>),
    /// No local copy (or no such entry).
    Absent,
}

/// Serves `baken/blob/1` (members only, through the node's access hook).
pub(crate) struct BlobHandler<S> {
    pub(crate) inner: Arc<Inner<S>>,
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for BlobHandler<S> {
    async fn serve(&self, link: StreamLink) {
        let Some(peer) = link.control.remote().node_id().copied() else {
            return;
        };
        self.inner
            .while_replicating(peer, link.control.as_ref(), self.serve_payload(link.stream))
            .await;
    }
}

impl<S: Store + 'static> BlobHandler<S> {
    async fn serve_payload(&self, stream: Box<dyn ByteStream>) {
        let mut frames = Framed::new(stream, frame_codec());
        let inner = &self.inner;
        let served = respond(
            &mut frames,
            &inner.blobs.serving,
            |body| inner.answer(body),
            |hash, range| inner.read_chunk(hash, range),
        )
        .await;
        if served.is_ok() {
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

#[cfg(test)]
mod tests {
    use super::*;
    use core_store::LogId;

    fn entry(n: u8, payload: u8) -> StoredEntry {
        StoredEntry {
            entry_hash: EntryHash::from_bytes([n; 32]),
            log_id: LogId::from_bytes([n; 32]),
            epoch: core_proto::Epoch {
                n: 1,
                claimant: NodeId::from_bytes([3; 32]),
            },
            seq: 1,
            prev: EntryHash::from_bytes([0; 32]),
            kind: 0x0100,
            flags: 0,
            header: vec![0; 168],
            signature: [0; 64],
            payload_hash: BlobHash::from_bytes([payload; 32]),
            payload_len: 10,
            payload_state: PayloadState::Missing,
        }
    }

    #[test]
    fn an_entry_sharing_a_hash_in_flight_waits_on_that_fetch() {
        let blobs = Blobs::new();
        let (first, second, other) = (entry(1, 7), entry(2, 7), entry(3, 8));
        let peer = NodeId::from_bytes([1; 32]);
        let mut fetch = blobs.claim(&first, [peer]).expect("first worker");
        assert!(blobs.claim(&second, [peer]).is_none());
        assert!(blobs.claim(&second, [peer]).is_none());
        assert!(blobs.claim(&other, [peer]).is_some());
        assert_eq!(
            fetch.waiters(1),
            Some(vec![first.entry_hash, second.entry_hash])
        );
        assert_eq!(fetch.waiters(2), None);
        // Once released, the next entry with that hash starts a fetch of its own.
        let mut next = blobs.claim(&second, [peer]).expect("new worker");
        assert_eq!(next.waiters(0), Some(vec![second.entry_hash]));
        assert_eq!(next.waiters(1), None);
    }

    #[test]
    fn a_failed_fetch_tries_each_overlapping_source_once_and_releases_its_claim() {
        let blobs = Blobs::new();
        let item = entry(1, 7);
        let [p, a, b] = [1, 2, 3].map(|n| NodeId::from_bytes([n; 32]));
        let mut fetch = blobs.claim(&item, [p]).expect("sweep");
        assert_eq!(fetch.next(), Some((p, vec![item.entry_hash])));
        assert!(blobs.claim(&item, [p, a, b]).is_none());
        assert!(blobs.claim(&item, [a]).is_none());
        assert_eq!(fetch.next(), Some((a, vec![item.entry_hash])));
        assert_eq!(fetch.next(), Some((b, vec![item.entry_hash])));
        assert_eq!(fetch.next(), None);

        let later = blobs.claim(&item, [p]).expect("retry after exhaustion");
        drop(fetch);
        assert!(blobs.claim(&item, [a]).is_none());
        drop(later);
        assert!(
            blobs.claim(&item, [a]).is_some(),
            "retry after cancellation"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn a_reader_that_stops_reading_releases_the_serve_slot() {
        let (client, server) = tokio::io::duplex(1024);
        let mut client = Framed::new(client, frame_codec());
        let hash = BlobHash::from_bytes([5; 32]);
        let get = BlobMessage::Get { hash };
        client
            .send(Bytes::from(get.encode_body()))
            .await
            .expect("send get");
        let serving = Arc::new(Semaphore::new(BLOB_SERVES));
        let stream: Box<dyn core_carrier::ByteStream> = Box::new(server);
        let mut frames = Framed::new(stream, frame_codec());
        let len = (4 * blob::BLOB_CHUNK) as u64;
        let mut reads = Vec::new();
        let outcome = tokio::time::timeout(
            Duration::from_millis(4 * BLOB_FRAME_TIMEOUT_MS),
            respond(
                &mut frames,
                &serving,
                |_| BlobMessage::Blob { hash, len },
                |_, range| {
                    let bytes = vec![0; range.len()];
                    reads.push(range);
                    std::future::ready(Some(bytes))
                },
            ),
        )
        .await;
        assert_eq!(outcome, Ok(Err("timeout".to_owned())));
        assert_eq!(reads.len(), 1, "no read ahead");
        assert_eq!(reads[0], 0..blob::BLOB_CHUNK);
        assert_eq!(serving.available_permits(), BLOB_SERVES);
        drop(client);
    }
}
