//! `baken/blob/1` between two nodes on the in-process carrier (log-v1 §9.8, node-v1 N-7a): node A
//! holds a log whose `file_put` is too large to travel inline; node B replicates the log over
//! `baken/log/1`, gets the put by hash, fetches the payload from A, verifies it and stores it. A
//! payload whose bytes on A do not hash to the entry's payload hash is refused and stays missing.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use bytes::Bytes;
use core_carrier::in_process::{InProcessCarrier, InProcessNetwork};
use core_carrier::{
    ByteStream, Carrier, CarrierError, DialedLink, NodeAddr, StreamLink, VerifiedPeer,
};
use core_log::blob::{BLOB_SERVES, BlobMessage};
use core_log::payload::Payload;
use core_log::wire::frame_codec;
use core_log::{
    AgentLog, EpochOpen, Incoming, LogError, MAX_INLINE_PAYLOAD, Reason, SignedEntry,
    StructuralJudge,
};
use core_membership::{CatalogRoot, Op, OpHeader, OpPayload, Preset, SignedOp};
use core_node::wire::{BLOB_ALPN, LOG_ALPN};
use core_node::{
    AgentRuntime, AppServerEndpoint, Node, NodeConfig, NodeError, Quiesce, RuntimeError,
    RuntimeHost, RuntimeInfo,
};
use core_proto::crypto::NodeKey;
use core_proto::{AgentId, NodeId};
use core_store::{
    BlobHash, EntryHash, LogId, MemoryStore, PayloadState, Store, StoreError, StoredEntry,
};
use futures::{SinkExt as _, StreamExt as _};
use tokio::sync::Notify;
use tokio_util::codec::{Framed, LengthDelimitedCodec};

struct IdleHost;

#[async_trait]
impl RuntimeHost for IdleHost {
    fn info(&self) -> RuntimeInfo {
        RuntimeInfo::default()
    }
    async fn start(&self, _: &AgentRuntime) -> Result<AppServerEndpoint, RuntimeError> {
        Err(RuntimeError::NotRunning)
    }
    async fn stop(&self, _: &AgentId) -> Result<(), RuntimeError> {
        Ok(())
    }
    async fn quiesce(&self, _: &AgentId, _: Duration) -> Result<Quiesce, RuntimeError> {
        Ok(Quiesce::Idle)
    }
    async fn checkpoint(&self, _: &AgentId) -> Result<(), RuntimeError> {
        Ok(())
    }
    async fn abort_turn(&self, _: &AgentId) -> Result<(), RuntimeError> {
        Ok(())
    }
    fn endpoint(&self) -> Option<AppServerEndpoint> {
        None
    }
}

fn key(n: u8) -> NodeKey {
    NodeKey::from_seed(&[n; 32])
}

fn sign(op: &Op) -> SignedOp {
    SignedOp::sign(op, &key(1)).expect("op")
}

/// Node 1 founds the constellation; nodes 2 and 3 join as desktop nodes.
fn membership() -> (core_membership::OpId, Vec<SignedOp>) {
    let genesis = sign(&Op {
        header: OpHeader {
            constellation: None,
            issuer: key(1).node_id(),
            parents: BTreeSet::new(),
            ts_ms: 1,
        },
        payload: OpPayload::Genesis {
            caps: Preset::FirstDevice.capabilities(),
            name: None,
            label: None,
            catalog_root: CatalogRoot([0; 16]),
        },
        extensions: BTreeMap::new(),
    });
    let constellation = genesis.id();
    let add = sign(&Op {
        header: OpHeader {
            constellation: Some(constellation),
            issuer: key(1).node_id(),
            parents: BTreeSet::from([constellation]),
            ts_ms: 2,
        },
        payload: OpPayload::Add {
            subject: key(2).node_id(),
            caps: Preset::DesktopNode.capabilities(),
            name: None,
        },
        extensions: BTreeMap::new(),
    });
    let add_third = sign(&Op {
        header: OpHeader {
            constellation: Some(constellation),
            issuer: key(1).node_id(),
            parents: BTreeSet::from([add.id()]),
            ts_ms: 3,
        },
        payload: OpPayload::Add {
            subject: key(3).node_id(),
            caps: Preset::DesktopNode.capabilities(),
            name: None,
        },
        extensions: BTreeMap::new(),
    });
    (constellation, vec![genesis, add, add_third])
}

async fn start_node(
    n: u8,
    root: &std::path::Path,
    network: &InProcessNetwork,
    ops: &(core_membership::OpId, Vec<SignedOp>),
) -> Node<MemoryStore> {
    let carrier = network.carrier(VerifiedPeer::Node(key(n).node_id()));
    start_with_carrier(n, root, network, ops, Arc::new(carrier)).await
}

async fn start_with_carrier(
    n: u8,
    root: &std::path::Path,
    network: &InProcessNetwork,
    ops: &(core_membership::OpId, Vec<SignedOp>),
    carrier: Arc<dyn Carrier>,
) -> Node<MemoryStore> {
    let dir = root.join(format!("node{n}"));
    let config = NodeConfig::new(
        Arc::new(key(n)),
        dir.join("backend"),
        dir.join("data"),
        ops.0,
        ops.1.clone(),
    );
    let id = key(n).node_id();
    let node = Node::start(
        config,
        Arc::new(MemoryStore::new()),
        carrier,
        Arc::new(IdleHost),
    )
    .await
    .expect("start node");
    network.serve(id, node.protocols());
    node
}

fn big_put(fill: u8, size: usize) -> Payload {
    let content = vec![fill; size];
    Payload::FilePut {
        path: "conversations/conv-1/blobs/big.png".into(),
        sha256: core_log::hashes::sha256(&content),
        content,
        exec: false,
    }
}

/// Writes `agent`'s log on node 1's store directly: a genesis and one large `file_put`. With
/// `forge`, the blob area already holds other bytes of the same length under the put's hash (a
/// corrupted disk); the append keeps them. Returns the put's entry hash and payload bytes.
fn write_log(store: &MemoryStore, agent: &str, fill: u8, forge: bool) -> (EntryHash, Vec<u8>) {
    write_put(
        store,
        agent,
        &big_put(fill, MAX_INLINE_PAYLOAD + 8_192),
        forge,
    )
}

fn write_put(store: &MemoryStore, agent: &str, put: &Payload, forge: bool) -> (EntryHash, Vec<u8>) {
    let agent = AgentId::new(agent);
    let judge = StructuralJudge;
    let log = AgentLog::new(core_log::hashes::log_id(&agent), &judge);
    let bytes = put.encode();
    let entry = store
        .write(|txn| {
            if forge {
                let mut forged = bytes.clone();
                forged[64] ^= 0xff;
                txn.put_blob(&core_log::hashes::payload_hash(&bytes), &forged)?;
            }
            let open = EpochOpen {
                agent_id: Some(agent.clone()),
                reason: Reason::Genesis,
                prior_epoch: None,
                votes: Vec::new(),
                store_format: 1,
                runtime_parity: None,
                prior_head_seen: None,
                uncertain: Vec::new(),
            };
            log.genesis(txn, &key(1), open, 1_000)?;
            log.append(txn, &key(1), put, 1_001)
        })
        .expect("write log");
    (entry.hash(), bytes)
}

/// Every entry of `log_id` on `store`, with its payload when the store holds it.
fn entries_with_payloads(
    store: &MemoryStore,
    log_id: &LogId,
) -> Vec<(StoredEntry, Option<Vec<u8>>)> {
    store
        .read(|txn| {
            let mut out = Vec::new();
            for segment in txn.segments(log_id)? {
                for entry in txn.segment_entries(log_id, &segment.epoch, 0, usize::MAX)? {
                    let payload = txn.blob(&entry.payload_hash)?;
                    out.push((entry, payload));
                }
            }
            Ok::<_, StoreError>(out)
        })
        .expect("read log")
}

/// How replication delivers `entry`: by hash above `MAX_INLINE_PAYLOAD`, else inline.
fn as_replicated(entry: &StoredEntry, payload: Option<&[u8]>) -> Incoming {
    if entry.payload_len > MAX_INLINE_PAYLOAD as u64 {
        return Incoming::ByHash;
    }
    Incoming::Inline(payload.expect("payload").to_vec())
}

/// Copies `agent`'s log from `from` into `to` the way replication delivers it, every payload above
/// `MAX_INLINE_PAYLOAD` by hash: `to` holds the entries and lacks those payloads.
fn copy_by_hash(from: &MemoryStore, to: &MemoryStore, agent: &str) {
    let log_id = core_log::hashes::log_id(&AgentId::new(agent));
    let entries = entries_with_payloads(from, &log_id);
    let judge = StructuralJudge;
    let log = AgentLog::new(log_id, &judge);
    to.write(|txn| {
        for (entry, payload) in &entries {
            let signed = SignedEntry::from_stored(entry).expect("header");
            log.receive(txn, &signed, &as_replicated(entry, payload.as_deref()))?;
        }
        Ok::<_, LogError>(())
    })
    .expect("copy log");
}

type Frames = Framed<Box<dyn ByteStream>, LengthDelimitedCodec>;

/// A raw `baken/blob/1` stream from node `from`'s identity to `to`.
async fn open_blob(network: &InProcessNetwork, from: u8, to: NodeId) -> Frames {
    let carrier = network.carrier(VerifiedPeer::Node(key(from).node_id()));
    let link = carrier
        .dial_stream(&NodeAddr::new(to), BLOB_ALPN)
        .await
        .expect("dial blob");
    Framed::new(link.stream, frame_codec())
}

async fn send(frames: &mut Frames, message: &BlobMessage) {
    frames
        .send(Bytes::from(message.encode_body()))
        .await
        .expect("send");
}

async fn recv(frames: &mut Frames) -> BlobMessage {
    let body = tokio::time::timeout(Duration::from_secs(10), frames.next())
        .await
        .expect("a frame in time")
        .expect("a frame")
        .expect("a readable frame");
    BlobMessage::decode_body(&body).expect("decode")
}

fn refused(code: &str) -> BlobMessage {
    BlobMessage::Error { code: code.into() }
}

fn payload_state(node: &Node<MemoryStore>, hash: &EntryHash) -> Option<PayloadState> {
    stored(node, hash).map(|e| e.payload_state)
}

fn stored(node: &Node<MemoryStore>, hash: &EntryHash) -> Option<StoredEntry> {
    node.store().read(|txn| txn.entry(hash)).expect("read")
}

async fn eventually(what: &str, mut check: impl FnMut() -> bool) {
    for _ in 0..300 {
        if check() {
            return;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("timed out waiting for {what}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_replica_fetches_a_payload_by_hash_and_refuses_one_that_does_not_match() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let ops = membership();
    let a = start_node(1, temp.path(), &network, &ops).await;
    let b = start_node(2, temp.path(), &network, &ops).await;
    let (good, good_bytes) = write_log(a.store(), "agent-big", 0x5a, false);
    let (bad, _) = write_log(a.store(), "agent-corrupt", 0x3c, true);

    b.connect(NodeAddr::new(a.id())).await.expect("connect");

    // The put travelled by hash; B fetched it from A, verified it and stored it.
    eventually("the payload fetched by hash", || {
        stored(&b, &good).is_some_and(|e| e.payload_state == PayloadState::Stored)
    })
    .await;
    let entry = stored(&b, &good).expect("entry");
    let held = b
        .store()
        .read(|txn| txn.blob(&entry.payload_hash))
        .expect("read");
    assert_eq!(held, Some(good_bytes));

    // A's bytes for the other put do not hash to the entry: refused, nothing stored.
    eventually("the corrupt entry replicated", || {
        stored(&b, &bad).is_some()
    })
    .await;
    let refused = b.fetch_payload(a.id(), bad).await;
    assert_eq!(refused, Err(NodeError::Refused("hash_mismatch".into())));
    let entry = stored(&b, &bad).expect("entry");
    assert_eq!(entry.payload_state, PayloadState::Missing);
    assert_eq!(
        b.store()
            .read(|txn| txn.blob(&entry.payload_hash))
            .expect("read"),
        None
    );

    // An entry B already holds is a no-op.
    assert_eq!(b.fetch_payload(a.id(), good).await, Ok(()));
    b.shutdown().await;
    a.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_responder_answers_bad_request_not_found_and_busy_over_the_wire() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let ops = membership();
    let a = start_node(1, temp.path(), &network, &ops).await;
    // Far larger than the stream buffers, so a reader that stops reading stalls the responder.
    let huge = big_put(0x11, 4 * 1024 * 1024);
    let (_, bytes) = write_put(a.store(), "agent-huge", &huge, false);
    let hash = core_log::hashes::payload_hash(&bytes);
    let len = bytes.len() as u64;

    let mut stream = open_blob(&network, 2, a.id()).await;
    send(&mut stream, &BlobMessage::Chunk(vec![1])).await;
    assert_eq!(recv(&mut stream).await, refused("bad_request"));

    let mut stream = open_blob(&network, 2, a.id()).await;
    let unknown = BlobHash::from_bytes([9; 32]);
    send(&mut stream, &BlobMessage::Get { hash: unknown }).await;
    assert_eq!(recv(&mut stream).await, refused("not_found"));

    // A full exchange crosses several ranges and finishes with a short tail.
    let mut stream = open_blob(&network, 2, a.id()).await;
    send(&mut stream, &BlobMessage::Get { hash }).await;
    assert_eq!(recv(&mut stream).await, BlobMessage::Blob { hash, len });
    for slice in bytes.chunks(core_log::blob::BLOB_CHUNK) {
        assert_eq!(recv(&mut stream).await, BlobMessage::Chunk(slice.to_vec()));
    }
    drop(stream);

    // Readers that take the header and then stop reading hold every serve slot.
    let mut stalled = Vec::new();
    for _ in 0..BLOB_SERVES {
        let mut stream = open_blob(&network, 2, a.id()).await;
        send(&mut stream, &BlobMessage::Get { hash }).await;
        assert_eq!(recv(&mut stream).await, BlobMessage::Blob { hash, len });
        stalled.push(stream);
    }
    let mut stream = open_blob(&network, 2, a.id()).await;
    send(&mut stream, &BlobMessage::Get { hash }).await;
    assert_eq!(recv(&mut stream).await, refused("busy"));

    drop(stalled);
    a.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn entries_that_share_a_payload_hash_all_get_the_payload() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let ops = membership();
    let a = start_node(1, temp.path(), &network, &ops).await;
    let b = start_node(2, temp.path(), &network, &ops).await;
    let (first, bytes) = write_log(a.store(), "agent-one", 0x42, false);
    let (second, same) = write_log(a.store(), "agent-two", 0x42, false);
    assert_eq!(bytes, same);

    b.connect(NodeAddr::new(a.id())).await.expect("connect");

    eventually("both entries hold the shared payload", || {
        payload_state(&b, &first) == Some(PayloadState::Stored)
            && payload_state(&b, &second) == Some(PayloadState::Stored)
    })
    .await;
    b.shutdown().await;
    a.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_payload_left_missing_is_fetched_when_a_later_session_starts() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let ops = membership();
    let a = start_node(1, temp.path(), &network, &ops).await;
    let b = start_node(2, temp.path(), &network, &ops).await;
    let p = start_node(3, temp.path(), &network, &ops).await;
    let (put, _) = write_log(a.store(), "agent-swept", 0x77, false);
    copy_by_hash(a.store(), p.store(), "agent-swept");
    assert_eq!(payload_state(&p, &put), Some(PayloadState::Missing));

    // B gets the entry from P, which lacks the payload; A, the only holder, is unreachable.
    network.stop(&a.id());
    b.connect(NodeAddr::new(p.id())).await.expect("connect P");
    eventually("the entry replicated from P", || stored(&b, &put).is_some()).await;
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert_eq!(payload_state(&b, &put), Some(PayloadState::Missing));

    // A session with A starts: the sweep asks A for every payload B lacks.
    network.serve(a.id(), a.protocols());
    b.connect(NodeAddr::new(a.id())).await.expect("connect A");
    eventually("the swept payload", || {
        payload_state(&b, &put) == Some(PayloadState::Stored)
    })
    .await;
    p.shutdown().await;
    b.shutdown().await;
    a.shutdown().await;
}

#[derive(Clone, Copy)]
enum Pause {
    Dial,
    Reply,
}

/// Hold only the first relay's blob exchange. Every exchange still goes through
/// the in-process carrier and the real node's membership and blob handlers.
struct BlockedRelay {
    inner: InProcessCarrier,
    relay: NodeId,
    pause: Pause,
    started: Arc<Notify>,
    release: Notify,
    log_dials: Mutex<Vec<NodeId>>,
    blob_dials: Mutex<Vec<NodeId>>,
}

impl BlockedRelay {
    fn new(network: &InProcessNetwork, relay: NodeId, pause: Pause) -> Arc<Self> {
        Arc::new(Self {
            inner: network.carrier(VerifiedPeer::Node(key(2).node_id())),
            relay,
            pause,
            started: Arc::default(),
            release: Notify::new(),
            log_dials: Mutex::default(),
            blob_dials: Mutex::default(),
        })
    }

    /// Forward the real get, then withhold the response until the requester
    /// closes the connection. The source still performs its own checks.
    fn hold_reply(&self, link: StreamLink) -> StreamLink {
        let (client, bridge) = tokio::io::duplex(4096);
        let control = Arc::clone(&link.control);
        let started = Arc::clone(&self.started);
        tokio::spawn(async move {
            let mut caller = Framed::new(Box::new(bridge) as Box<dyn ByteStream>, frame_codec());
            let mut source = Framed::new(link.stream, frame_codec());
            let get = recv(&mut caller).await;
            assert!(matches!(get, BlobMessage::Get { .. }));
            send(&mut source, &get).await;
            assert!(matches!(recv(&mut source).await, BlobMessage::Blob { .. }));
            started.notify_one();
            let _ = tokio::time::timeout(Duration::from_secs(10), control.closed()).await;
        });
        StreamLink {
            control: link.control,
            stream: Box::new(client),
        }
    }
}

#[async_trait]
impl Carrier for BlockedRelay {
    fn local(&self) -> VerifiedPeer {
        self.inner.local()
    }

    async fn dial(&self, target: &NodeAddr, alpn: &[u8]) -> Result<DialedLink, CarrierError> {
        self.inner.dial(target, alpn).await
    }

    async fn dial_stream(
        &self,
        target: &NodeAddr,
        alpn: &[u8],
    ) -> Result<StreamLink, CarrierError> {
        if alpn == LOG_ALPN {
            self.log_dials.lock().expect("log dials").push(target.id);
        }
        if alpn == BLOB_ALPN {
            self.blob_dials.lock().expect("blob dials").push(target.id);
            if target.id == self.relay {
                match self.pause {
                    Pause::Dial => {
                        self.started.notify_one();
                        self.release.notified().await;
                    }
                    Pause::Reply => {
                        return Ok(self.hold_reply(self.inner.dial_stream(target, alpn).await?));
                    }
                }
            }
        }
        self.inner.dial_stream(target, alpn).await
    }
}

fn with_revocable_peer() -> ((core_membership::OpId, Vec<SignedOp>), SignedOp) {
    let mut ops = membership();
    let subject = key(4).node_id();
    let mut header = OpHeader {
        constellation: Some(ops.0),
        issuer: key(1).node_id(),
        parents: BTreeSet::from([ops.1.last().expect("third").id()]),
        ts_ms: 4,
    };
    let add = sign(&Op {
        header: header.clone(),
        payload: OpPayload::Add {
            subject,
            caps: Preset::DesktopNode.capabilities(),
            name: None,
        },
        extensions: BTreeMap::new(),
    });
    header.parents = BTreeSet::from([add.id()]);
    header.ts_ms = 5;
    ops.1.push(add);
    let revoke = sign(&Op {
        header,
        payload: OpPayload::Revoke {
            subject,
            reason: None,
        },
        extensions: BTreeMap::new(),
    });
    (ops, revoke)
}

async fn sweep_until_marker(
    receiver: &Node<MemoryStore>,
    source: &Node<MemoryStore>,
    name: &str,
    fill: u8,
) {
    let (marker, _) = write_log(source.store(), name, fill, false);
    copy_by_hash(source.store(), receiver.store(), name);
    receiver
        .connect(NodeAddr::new(source.id()))
        .await
        .expect("connect source");
    eventually("later sweep passed the blocked hash", || {
        payload_state(receiver, &marker) == Some(PayloadState::Stored)
    })
    .await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn overlapping_sweeps_recover_from_a_missing_relay_and_skip_a_revoked_source() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (ops, removal) = with_revocable_peer();
    let source = start_node(1, temp.path(), &network, &ops).await;
    let relay = start_node(3, temp.path(), &network, &ops).await;
    let revoked = start_node(4, temp.path(), &network, &ops).await;
    let gate = BlockedRelay::new(&network, relay.id(), Pause::Dial);
    let receiver = start_with_carrier(2, temp.path(), &network, &ops, gate.clone()).await;

    // MemoryStore enumerates logs by id. Each marker is created after the last
    // sweep began, so its arrival proves that the new sweep offered the first
    // hash to the running worker. No sleep or reconnect orders these events.
    let mut names = ["agent-a", "agent-b", "agent-c"];
    names.sort_by_key(|name| core_log::hashes::log_id(&AgentId::new(*name)));
    let [target, first_marker, second_marker] = names;
    let (put, expected) = write_log(source.store(), target, 1, false);
    copy_by_hash(source.store(), receiver.store(), target);
    copy_by_hash(source.store(), relay.store(), target);
    copy_by_hash(source.store(), revoked.store(), target);
    receiver
        .connect(NodeAddr::new(relay.id()))
        .await
        .expect("connect relay");
    tokio::time::timeout(Duration::from_secs(10), gate.started.notified())
        .await
        .expect("relay dial");

    sweep_until_marker(&receiver, &revoked, first_marker, 2).await;
    sweep_until_marker(&receiver, &source, second_marker, 3).await;
    assert_eq!(payload_state(&receiver, &put), Some(PayloadState::Missing));
    receiver
        .add_membership_ops(vec![removal])
        .await
        .expect("revoke");
    assert!(!receiver.membership().view().is_member(&revoked.id()));
    gate.release.notify_one();
    eventually("overlapping source supplied payload", || {
        payload_state(&receiver, &put) == Some(PayloadState::Stored)
    })
    .await;
    let entry = stored(&receiver, &put).expect("entry");
    let bytes = receiver
        .store()
        .read(|txn| txn.blob(&entry.payload_hash))
        .expect("read");
    assert!(
        bytes.as_ref() == Some(&expected),
        "payload bytes match the source"
    );
    assert_eq!(
        *gate.log_dials.lock().expect("log dials"),
        [relay.id(), revoked.id(), source.id()]
    );
    assert_eq!(
        *gate.blob_dials.lock().expect("blob dials"),
        [relay.id(), revoked.id(), source.id(), source.id()]
    );
    for node in [receiver, source, relay, revoked] {
        node.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn revocation_cancels_an_outbound_dial_and_an_in_flight_get() {
    for pause in [Pause::Dial, Pause::Reply] {
        let temp = tempfile::tempdir().expect("tempdir");
        let network = InProcessNetwork::new();
        let (ops, removal) = with_revocable_peer();
        let source = start_node(4, temp.path(), &network, &ops).await;
        let gate = BlockedRelay::new(&network, source.id(), pause);
        let receiver = start_with_carrier(2, temp.path(), &network, &ops, gate.clone()).await;
        let (put, _) = write_log(source.store(), "agent-revoke", 7, false);
        copy_by_hash(source.store(), receiver.store(), "agent-revoke");

        let (result, ()) = tokio::time::timeout(Duration::from_secs(8), async {
            tokio::join!(receiver.fetch_payload(source.id(), put), async {
                gate.started.notified().await;
                receiver
                    .add_membership_ops(vec![removal])
                    .await
                    .expect("revoke");
            })
        })
        .await
        .expect("revocation must interrupt the exchange before the frame timeout");
        assert_eq!(result, Err(NodeError::Refused("peer_not_allowed".into())));
        assert_eq!(payload_state(&receiver, &put), Some(PayloadState::Missing));
        assert_eq!(*gate.blob_dials.lock().expect("blob dials"), [source.id()]);
        receiver.shutdown().await;
        source.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn pruning_the_selected_entry_keeps_the_next_source_for_another_waiter() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let ops = membership();
    let source = start_node(1, temp.path(), &network, &ops).await;
    let other = start_node(3, temp.path(), &network, &ops).await;
    let gate = BlockedRelay::new(&network, source.id(), Pause::Dial);
    let receiver = start_with_carrier(2, temp.path(), &network, &ops, gate.clone()).await;
    let mut names = ["agent-a", "agent-b", "agent-c"];
    names.sort_by_key(|name| core_log::hashes::log_id(&AgentId::new(*name)));
    let [target, waiter, marker] = names;
    let (selected, _) = write_log(source.store(), target, 9, false);
    copy_by_hash(source.store(), receiver.store(), target);
    receiver
        .connect(NodeAddr::new(source.id()))
        .await
        .expect("connect");
    tokio::time::timeout(Duration::from_secs(10), gate.started.notified())
        .await
        .expect("first dial");
    // Same payload hash, different signed log entry. The active request still
    // targets the first entry when it becomes pruned.
    let (needed, _) = write_log(other.store(), waiter, 9, false);
    copy_by_hash(other.store(), receiver.store(), waiter);
    sweep_until_marker(&receiver, &other, marker, 10).await;
    receiver
        .store()
        .write(|txn| txn.set_payload_state(&selected, PayloadState::Pruned))
        .expect("prune selected entry");
    gate.release.notify_one();
    eventually("the other entry has a stored payload", || {
        payload_state(&receiver, &needed) == Some(PayloadState::Stored)
    })
    .await;
    assert_eq!(
        payload_state(&receiver, &selected),
        Some(PayloadState::Pruned)
    );
    assert_eq!(
        *gate.blob_dials.lock().expect("blob dials"),
        [source.id(), other.id(), other.id()]
    );
    for node in [receiver, source, other] {
        node.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_stored_entry_falls_back_to_another_known_peer() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let ops = membership();
    let a = start_node(1, temp.path(), &network, &ops).await;
    let b = start_node(2, temp.path(), &network, &ops).await;
    let p = start_node(3, temp.path(), &network, &ops).await;

    // B knows A, and their session is up before A holds the log.
    b.connect(NodeAddr::new(a.id())).await.expect("connect A");
    tokio::time::sleep(Duration::from_millis(500)).await;
    let (put, _) = write_log(a.store(), "agent-fallback", 0x19, false);
    copy_by_hash(a.store(), p.store(), "agent-fallback");

    // P stores the entry on B but answers `not_found`; B then asks A.
    b.connect(NodeAddr::new(p.id())).await.expect("connect P");
    eventually("the payload from the fallback peer", || {
        payload_state(&b, &put) == Some(PayloadState::Stored)
    })
    .await;
    p.shutdown().await;
    b.shutdown().await;
    a.shutdown().await;
}
