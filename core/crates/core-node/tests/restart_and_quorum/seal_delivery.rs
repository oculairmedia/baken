//! A verified receiver can lose the control message after the source publishes the seal.
use std::collections::BTreeSet;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::InProcessCarrier;
use core_carrier::{
    AppClose, Carrier, CarrierError, DialedLink, LinkClosure, NodeAddr, StreamLink, VerifiedPeer,
};
use core_log::{SignedEntry, payload::kind};
use core_membership::{Capability, OpPayload};
use core_node::{FeedEntry, MoveOptions, NodeError, wire};
use core_placement::{Gate, PlaceMessage};
use core_proto::{AgentId, ConversationId, Epoch};
use core_store::{EntryHash, PayloadState, Store};
use tokio::io::AsyncWriteExt as _;
use tokio::sync::mpsc;
use tokio::time::timeout;

use super::{
    Cluster, FakeHost, TestNode, connect, create_on, eventually, fixture, id, op, pending_install,
    record, tip,
};

const WAIT: Duration = Duration::from_secs(30);

/// Capture both sides of the control exchange. Replication runs independently,
/// so the seal reaches B through the real log session while Commit stays here.
struct HoldPlace {
    inner: InProcessCarrier,
    hold_blobs: AtomicBool,
    held: mpsc::UnboundedSender<Vec<u8>>,
}

#[async_trait]
impl Carrier for HoldPlace {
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
        if alpn == wire::BLOB_ALPN && self.hold_blobs.load(Ordering::SeqCst) {
            return Err(CarrierError::Unreachable("payload withheld".into()));
        }
        let mut link = self.inner.dial_stream(target, alpn).await?;
        if alpn == wire::PLACE_ALPN {
            let (sender, receiver) = tokio::io::duplex(1024);
            let held = self.held.clone();
            tokio::spawn(async move {
                if let Some(frame) = wire::read_one(Box::new(receiver)).await {
                    let _ = held.send(frame);
                }
            });
            link.stream = Box::new(sender);
        }
        Ok(link)
    }
}

struct Exchange {
    carrier: Arc<HoldPlace>,
    frames: mpsc::UnboundedReceiver<Vec<u8>>,
}

impl Exchange {
    async fn start(cluster: &Cluster, n: u8) -> (TestNode, Self) {
        let (held, frames) = mpsc::unbounded_channel();
        let carrier = Arc::new(HoldPlace {
            inner: cluster.network.carrier(VerifiedPeer::Node(id(n))),
            hold_blobs: AtomicBool::new(false),
            held,
        });
        let node = cluster
            .start_with_carrier(n, None, Arc::new(FakeHost::default()), carrier.clone())
            .await;
        (node, Self { carrier, frames })
    }

    async fn next(&mut self) -> PlaceMessage {
        let body = timeout(WAIT, self.frames.recv())
            .await
            .expect("frame deadline")
            .expect("frame");
        let message = PlaceMessage::decode_body(&body).expect("place message");
        assert_eq!(wire::encode_place(&message), body);
        message
    }

    /// Stream EOF may precede on_place. The in-process router closes the link
    /// only after PlaceHandler returns, with its command already in the actor queue.
    async fn deliver(&self, to: &TestNode, message: &PlaceMessage) {
        let mut link = self
            .carrier
            .inner
            .dial_stream(&NodeAddr::new(to.node.id()), wire::PLACE_ALPN)
            .await
            .expect("place link");
        let body = wire::encode_place(message);
        link.stream
            .write_u32(u32::try_from(body.len()).expect("length"))
            .await
            .expect("frame size");
        link.stream.write_all(&body).await.expect("body");
        link.stream.shutdown().await.expect("finish frame");
        assert_eq!(
            timeout(WAIT, link.control.closed())
                .await
                .expect("handler completed"),
            LinkClosure::App(AppClose::closed())
        );
    }
}

enum Delivery {
    RepeatPrepare,
    MissingFeed,
    StalePrepare,
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_verified_receiver_opens_from_the_replicated_seal_before_commit_arrives() {
    move_without_commit(Delivery::RepeatPrepare).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_seal_notification_cannot_consume_the_new_opens_missing_blob_wait() {
    move_without_commit(Delivery::MissingFeed).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_stale_preparation_cannot_block_recovery_from_the_signed_seal() {
    move_without_commit(Delivery::StalePrepare).await;
}

fn start_move(a: &TestNode, agent: &AgentId) -> tokio::task::JoinHandle<Result<Epoch, NodeError>> {
    let writer = a.node.agent(agent);
    tokio::spawn(async move {
        writer
            .move_to_epoch(
                id(2),
                MoveOptions {
                    quiesce_timeout_ms: 10_000,
                    stop_turn: false,
                },
            )
            .await
    })
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn delayed_verified_cannot_seal_to_a_target_that_lost_execution() {
    target_lost_grant(Capability::NODE_EXECUTE).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn delayed_verified_cannot_seal_to_a_target_that_lost_storage() {
    target_lost_grant(Capability::STORE).await;
}

async fn target_lost_grant(removed: &str) {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let (a, mut source) = Exchange::start(&cluster, 1).await;
    let (b, mut target) = Exchange::start(&cluster, 2).await;
    let agent = create_on(&a, &fixture()).await;
    let before = record(&a, &agent).expect("holder");
    connect(&a, &b).await;
    eventually("replica", || tip(&b, &agent) == Some(before.tip)).await;
    let moving = start_move(&a, &agent);
    prepare_receiver(&mut source, &a, &mut target, &b).await;
    let verified = target.next().await;
    let PlaceMessage::Verified { checkpoint, .. } = verified else {
        panic!("expected verified");
    };
    assert_eq!(tip(&a, &agent), Some(checkpoint));
    assert_eq!(a.node.gate(&agent).expect("admission"), Gate::Moving);

    // B really verified the checkpoint. It remains an authenticated member, but
    // A has learned that B is no longer an eligible move destination.
    let removal = op(
        OpPayload::Grant {
            subject: id(2),
            caps_add: BTreeSet::new(),
            caps_remove: BTreeSet::from([Capability::new(removed).expect("capability")]),
        },
        BTreeSet::from([cluster.ops.last().expect("head").id()]),
        Some(cluster.constellation),
        4,
    );
    let members = a.node.membership();
    assert!(members.insert([removal]).expect("withdraw grant"));
    let view = members.view();
    assert!(view.is_member(&id(2)));
    assert!(!view.has_capability(&id(2), removed));
    target.deliver(&a, &verified).await;

    let abort = source.next().await;
    assert_eq!(
        abort,
        PlaceMessage::Abort {
            id: verified.move_id().expect("move"),
            reason: "checkpoint_failed".into(),
        }
    );
    source.deliver(&b, &abort).await;
    assert_eq!(
        timeout(WAIT, moving)
            .await
            .expect("abort")
            .expect("move task"),
        Err(NodeError::MoveAborted {
            reason: "checkpoint_failed".into(),
            refusal: None,
            detail: Vec::new(),
        })
    );
    let after = record(&a, &agent).expect("source retained");
    assert_eq!(after.epoch, before.epoch);
    assert_eq!(after.tip, checkpoint);
    assert_eq!(a.node.gate(&agent).expect("admission"), Gate::Active);
    assert!(!b.host.started());
    a.node.shutdown().await;
    b.node.shutdown().await;
}

async fn move_without_commit(delivery: Delivery) {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let (a, mut source) = Exchange::start(&cluster, 1).await;
    let (b, mut target) = Exchange::start(&cluster, 2).await;
    let agent = create_on(&a, &fixture()).await;
    connect(&a, &b).await;
    eventually("replica", || tip(&b, &agent) == tip(&a, &agent)).await;
    let missing = if matches!(delivery, Delivery::MissingFeed) {
        Some(replicated_feed(&a, &b, &agent).await)
    } else {
        None
    };
    let moving = start_move(&a, &agent);
    verify_receiver(delivery, &mut source, &a, &mut target, &b, missing).await;
    let commit = source.next().await;
    let PlaceMessage::Commit { seal, .. } = &commit else {
        panic!("expected commit");
    };
    let opened = timeout(WAIT, moving)
        .await
        .expect("open without commit")
        .expect("move task")
        .expect("move");
    assert_eq!(opened.claimant, id(2));
    assert_eq!(a.node.gate(&agent).expect("former holder"), Gate::NotHolder);
    assert!(a.node.agent(&agent).flush().await.is_err());
    assert_open_parent(&b, &agent, opened, seal);
    if let Some(entry) = missing {
        // Serialize behind the installation attempt, then deliver just the missing bytes.
        assert!(b.node.agent(&agent).flush().await.is_err());
        assert!(pending_install(&b, &agent).is_some());
        assert_eq!(b.node.gate(&agent).expect("waiting"), Gate::Moving);
        assert!(!b.host.started());
        target.carrier.hold_blobs.store(false, Ordering::SeqCst);
        b.node
            .fetch_payload(id(1), entry)
            .await
            .expect("fetch missing feed");
    }
    eventually("B to serve without the commit frame", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    assert!(pending_install(&b, &agent).is_none());

    let before = record(&b, &agent).expect("serving");
    source.deliver(&b, &commit).await;
    b.node.agent(&agent).flush().await.expect("still serving");
    assert_eq!(record(&b, &agent), Some(before));
    let starts = b
        .host
        .calls
        .lock()
        .expect("calls")
        .iter()
        .filter(|call| call.starts_with("start "))
        .count();
    assert_eq!(starts, 1);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

async fn prepare_receiver(
    source: &mut Exchange,
    a: &TestNode,
    target: &mut Exchange,
    b: &TestNode,
) -> (PlaceMessage, PlaceMessage) {
    let prepare = source.next().await;
    assert!(matches!(prepare, PlaceMessage::Prepare { .. }));
    reject_wrong_epoch(source, b, target, &prepare).await;
    source.deliver(b, &prepare).await;
    let prepared = target.next().await;
    assert!(matches!(prepared, PlaceMessage::Prepared { .. }));
    target.deliver(a, &prepared).await;
    (prepare, prepared)
}

async fn verify_receiver(
    delivery: Delivery,
    source: &mut Exchange,
    a: &TestNode,
    target: &mut Exchange,
    b: &TestNode,
    missing: Option<EntryHash>,
) {
    let (prepare, prepared) = prepare_receiver(source, a, target, b).await;
    let verified = target.next().await;
    let PlaceMessage::Verified { checkpoint, .. } = verified else {
        panic!("expected verified");
    };
    match delivery {
        Delivery::RepeatPrepare => {
            source.deliver(b, &prepare).await;
            assert_eq!(target.next().await, prepared, "original prepare receipt");
        }
        Delivery::MissingFeed => {
            target.carrier.hold_blobs.store(true, Ordering::SeqCst);
            withhold_feed(b, missing.expect("feed"));
        }
        Delivery::StalePrepare => {
            // B discarded staging, then received a delayed prepare after the
            // checkpoint. The original Verified can still reach A and commit.
            source
                .deliver(
                    b,
                    &PlaceMessage::Abort {
                        id: verified.move_id().expect("move"),
                        reason: "delayed".into(),
                    },
                )
                .await;
            source.deliver(b, &prepare).await;
            assert_eq!(
                target.next().await,
                PlaceMessage::Prepared {
                    id: verified.move_id().expect("move"),
                    complete: checkpoint
                }
            );
        }
    }
    target.deliver(a, &verified).await;
}

/// The authenticated peer is the right node, but it is claiming the wrong epoch.
async fn reject_wrong_epoch(
    source: &Exchange,
    b: &TestNode,
    target: &mut Exchange,
    prepare: &PlaceMessage,
) {
    let mut stale = prepare.clone();
    let PlaceMessage::Prepare { from, proposed, .. } = &mut stale else {
        panic!("expected prepare");
    };
    from.n += 1;
    proposed.n += 1;
    source.deliver(b, &stale).await;
    assert_eq!(
        target.next().await,
        PlaceMessage::Refused {
            id: stale.move_id().expect("move"),
            reason: "bad_epoch".into(),
            detail: Vec::new()
        }
    );
}

async fn replicated_feed(a: &TestNode, b: &TestNode, agent: &AgentId) -> EntryHash {
    let conversation = ConversationId::new(format!("default:{}", agent.as_str()));
    a.node
        .agent(agent)
        .append_feed(FeedEntry {
            conversation_id: conversation.clone(),
            turn: "turn-1".into(),
            kind: "turn_closed".into(),
            entry: br#"{"type":"turn_closed","turn":"turn-1"}"#.to_vec(),
            replaces_feed_seq: None,
        })
        .await
        .expect("feed");
    let entry = a
        .store
        .read(|txn| txn.feed_rows(&conversation, None, 1))
        .expect("feed index")[0]
        .entry_hash;
    eventually("replicated feed", || {
        b.store
            .read(|txn| txn.entry(&entry))
            .expect("read")
            .is_some_and(|row| row.payload_state == PayloadState::Stored)
    })
    .await;
    entry
}

/// Remove the synthetic feed's sole local copy after verification, before A
/// receives Verified. Neither a local reattach nor a peer fetch can fill it.
fn withhold_feed(b: &TestNode, entry: EntryHash) {
    b.store
        .write(|txn| {
            let row = txn.entry(&entry)?.expect("replicated feed");
            assert_eq!(row.payload_state, PayloadState::Stored);
            txn.set_payload_state(&entry, PayloadState::Missing)?;
            assert_eq!(txn.payload_refs(&row.payload_hash)?, 0);
            assert!(txn.delete_blob(&row.payload_hash)?);
            Ok::<_, core_store::StoreError>(())
        })
        .expect("withhold feed");
}

fn assert_open_parent(b: &TestNode, agent: &AgentId, epoch: Epoch, seal: &[u8]) {
    let signed = SignedEntry::from_bytes(seal).expect("signed seal");
    assert_eq!(signed.header().epoch.claimant, id(1));
    assert_eq!(signed.header().kind, kind::EPOCH_SEAL);
    let log = core_log::hashes::log_id(agent);
    let segment = b
        .store
        .read(|txn| txn.segment_entries(&log, &epoch, 0, usize::MAX))
        .expect("segment");
    let open = segment.first().expect("signed open");
    assert_eq!(open.kind, kind::EPOCH_OPEN);
    assert_eq!(open.prev, signed.hash());
    assert_eq!(open.seq, signed.header().seq + 1);
}

#[path = "seal_delivery/move_identity.rs"]
mod move_identity;
#[path = "seal_delivery/placement_restart.rs"]
mod placement_restart;

struct FailingAttempts {
    inner: Arc<core_store::MemoryStore>,
    failures: std::sync::atomic::AtomicUsize,
}

impl Store for FailingAttempts {
    fn read<T, E: From<core_store::StoreError>>(
        &self,
        f: impl FnOnce(&dyn core_store::Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        self.inner.read(f)
    }
    fn write<T, E: From<core_store::StoreError>>(
        &self,
        f: impl FnOnce(&mut dyn core_store::Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        // Only interrupt the attempt lookup, not startup writes for membership or catalog.
        if std::any::type_name::<T>() == std::any::type_name::<core_placement::wire::MoveId>()
            && self
                .failures
                .fetch_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_sub(1))
                .is_ok()
        {
            return Err(core_store::StoreError::Invalid("attempt read unavailable".into()).into());
        }
        self.inner.write(f)
    }
    fn bindings(&self) -> &dyn core_store::BindingsStore {
        self.inner.bindings()
    }
    fn schema_version(&self) -> u32 {
        self.inner.schema_version()
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn sealed_source_retries_attempt_reads_before_ending_recovery() {
    use core_placement::wire::MoveId;
    let tmp = tempfile::tempdir().expect("root");
    let cluster = Cluster::new(tmp.path(), None);
    let sealed = super::crash_after_seal(&cluster).await;
    let log = core_log::hashes::log_id(&sealed.agent);
    let expected = MoveId::for_source(
        sealed.source.as_ref(),
        log,
        Epoch {
            n: 2,
            claimant: id(2),
        },
        false,
    )
    .expect("prior attempt");
    let store = Arc::new(FailingAttempts {
        inner: sealed.source,
        failures: std::sync::atomic::AtomicUsize::new(2),
    });
    let b = cluster.start(2, None).await;
    let (held, mut frames) = mpsc::unbounded_channel();
    let carrier = Arc::new(HoldPlace {
        inner: cluster.network.carrier(VerifiedPeer::Node(id(1))),
        hold_blobs: AtomicBool::new(false),
        held,
    });
    let mut config = super::NodeConfig::new(
        Arc::new(super::key(1)),
        cluster.root.join("node1/backend"),
        cluster.root.join("node1/data"),
        cluster.constellation,
        cluster.ops.clone(),
    );
    config.tick = Duration::from_millis(50);
    let node = super::Node::start(
        config,
        store.clone(),
        carrier,
        Arc::new(FakeHost::default()),
    )
    .await
    .expect("restart");
    eventually("first failed read", || {
        store.failures.load(Ordering::SeqCst) < 2
    })
    .await;
    let _ = node.agent(&sealed.agent).flush().await;
    assert!(node.local_placements().expect("pending")[0].recovering);
    let body = timeout(WAIT, frames.recv())
        .await
        .expect("retry")
        .expect("frame");
    let frame = PlaceMessage::decode_body(&body).expect("commit");
    assert!(matches!(frame,PlaceMessage::Commit{id,..} if id==expected));
    eventually("restored", || {
        !node.local_placements().expect("view")[0].recovering
    })
    .await;
    node.shutdown().await;
    b.node.shutdown().await;
}
