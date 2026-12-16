//! `baken/member/1` admission (membership-v1 7.4, node-v1 N-3, N-4, N-7): a joiner a peer refuses
//! pushes its proof and is admitted; a non-member's push without a proof, or past the push budget,
//! is refused and nothing it carried is stored; a tombstoned id is refused before any handler
//! runs; a member's push is still taken whole.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::{InProcessCarrier, InProcessNetwork};
use core_carrier::{
    AcceptedLink, AccessDecision, AccessHook, AppClose, Carrier, CarrierError, LinkClosure,
    NodeAddr, ProtocolHandler, Protocols, StreamHandler, StreamLink, VerifiedPeer,
};
use core_membership::proof::ProofError;
use core_membership::{
    CatalogRoot, MembershipLog, Op, OpHeader, OpId, OpPayload, Preset, PushLimits, SignedOp,
    proof_bundle,
};
use core_node::wire::{self, BLOB_ALPN, LOG_ALPN, MEMBER_ALPN, MemberPush};
use core_node::{
    AgentRuntime, AppServerEndpoint, Node, NodeConfig, Quiesce, RuntimeError, RuntimeHost,
    RuntimeInfo,
};
use core_proto::alpn::Alpn;
use core_proto::closure::Closure;
use core_proto::crypto::NodeKey;
use core_proto::{AgentId, NodeId};
use core_store::{MemoryStore, Store};
use tokio::sync::{mpsc, oneshot};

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

/// Node 1 is the genesis admin, node 2 the receiving peer, node 3 the joiner, node 9 a stranger.
const ADMIN: u8 = 1;
const PEER: u8 = 2;
const JOINER: u8 = 3;
const STRANGER: u8 = 9;

fn key(n: u8) -> NodeKey {
    NodeKey::from_seed(&[n; 32])
}

fn id(n: u8) -> NodeId {
    key(n).node_id()
}

/// A constellation built op by op, each op issued by the admin over the previous one.
struct Chain {
    ops: Vec<SignedOp>,
}

impl Chain {
    fn genesis() -> Self {
        let genesis = SignedOp::sign(
            &Op {
                header: OpHeader {
                    constellation: None,
                    issuer: id(ADMIN),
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
            },
            &key(ADMIN),
        )
        .expect("genesis");
        Self { ops: vec![genesis] }
    }

    fn constellation(&self) -> OpId {
        self.ops[0].id()
    }

    fn then(&mut self, payload: OpPayload) -> &mut Self {
        let parent = self.ops.last().expect("genesis").id();
        let op = SignedOp::sign(
            &Op {
                header: OpHeader {
                    constellation: Some(self.constellation()),
                    issuer: id(ADMIN),
                    parents: BTreeSet::from([parent]),
                    ts_ms: 2,
                },
                payload,
                extensions: BTreeMap::new(),
            },
            &key(ADMIN),
        )
        .expect("op");
        self.ops.push(op);
        self
    }

    fn add(&mut self, n: u8) -> &mut Self {
        self.then(OpPayload::Add {
            subject: id(n),
            caps: Preset::DesktopNode.capabilities(),
            name: None,
        })
    }

    fn revoke(&mut self, n: u8) -> &mut Self {
        self.then(OpPayload::Revoke {
            subject: id(n),
            reason: None,
        })
    }

    fn first(&self, count: usize) -> Vec<SignedOp> {
        self.ops[..count].to_vec()
    }

    fn envelopes(&self) -> Vec<Vec<u8>> {
        self.ops.iter().map(SignedOp::envelope).collect()
    }
}

/// Genesis, the peer's add, then the joiner's add.
fn joiner_chain() -> Chain {
    let mut chain = Chain::genesis();
    chain.add(PEER).add(JOINER);
    chain
}

/// One test's nodes: their scratch directory and the in-process network they share.
struct Bench {
    root: tempfile::TempDir,
    network: InProcessNetwork,
}

impl Bench {
    fn new() -> Self {
        Self {
            root: tempfile::tempdir().expect("tempdir"),
            network: InProcessNetwork::new(),
        }
    }

    /// Starts node `n` holding `ops`, whose first is the genesis, and serves it on the network.
    async fn start(&self, n: u8, ops: Vec<SignedOp>) -> Node<MemoryStore> {
        let dir = self.root.path().join(format!("node{n}"));
        std::fs::create_dir_all(dir.join("backend")).expect("backend");
        let constellation = ops[0].id();
        let mut config = NodeConfig::new(
            Arc::new(key(n)),
            dir.join("backend"),
            dir.join("data"),
            constellation,
            ops,
        );
        config.tick = Duration::from_millis(100);
        let node = Node::start(
            config,
            Arc::new(MemoryStore::new()),
            Arc::new(self.carrier(n)),
            Arc::new(IdleHost),
        )
        .await
        .expect("start node");
        self.network.serve(id(n), node.protocols());
        node
    }

    /// A raw carrier dialling as node `n`.
    fn carrier(&self, n: u8) -> InProcessCarrier {
        self.network.carrier(VerifiedPeer::Node(id(n)))
    }
}

/// The ops the node's store holds.
fn stored(node: &Node<MemoryStore>) -> usize {
    node.store().read(|txn| txn.ops()).expect("read ops").len()
}

async fn eventually(what: &str, mut check: impl FnMut() -> bool) {
    for _ in 0..200 {
        if check() {
            return;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("timed out waiting for {what}");
}

/// Checks `check` holds now and for a while after: a refused push must change nothing, not merely
/// change nothing yet.
async fn stays(what: &str, mut check: impl FnMut() -> bool) {
    for _ in 0..10 {
        assert!(check(), "{what}");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}

fn push_of(envelopes: Vec<Vec<u8>>) -> Vec<u8> {
    MemberPush {
        heads: Vec::new(),
        envelopes,
    }
    .encode()
}

fn refused(result: &Result<(), CarrierError>) -> bool {
    matches!(result, Err(CarrierError::Closed(LinkClosure::App(close)))
        if *close == AppClose::from(Closure::PEER_NOT_ALLOWED))
}

async fn log_dial_refused(carrier: &InProcessCarrier, target: &NodeAddr) -> bool {
    let dialled = carrier.dial_stream(target, LOG_ALPN).await.map(drop);
    refused(&dialled)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_joiner_learns_its_own_add_without_an_admitted_log_session() {
    let bench = Bench::new();
    let mut chain = joiner_chain();
    let peer = bench.start(PEER, chain.first(3)).await;
    let joiner = bench.start(JOINER, chain.first(2)).await;
    assert!(peer.membership().view().is_member(&id(JOINER)));
    assert!(!joiner.membership().view().is_member(&id(JOINER)));

    joiner
        .connect(NodeAddr::new(id(PEER)))
        .await
        .expect("connect");
    eventually("the joiner obtains its missing add", || {
        joiner.membership().view().is_member(&id(JOINER))
    })
    .await;
    assert_eq!(stored(&joiner), 3);
    chain.revoke(JOINER);
    peer.add_membership_ops(vec![chain.ops.pop().expect("revoke")])
        .await
        .expect("revoke immediately after join");
    eventually("the joiner learns the revocation", || {
        stored(&joiner) == 4 && !joiner.membership().view().is_member(&id(JOINER))
    })
    .await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn an_add_and_revoke_cross_a_relay_while_both_log_sessions_stay_open() {
    const SYNC_MARKER: u8 = 4;
    let bench = Bench::new();
    let mut chain = joiner_chain();
    let admin = bench.start(ADMIN, chain.ops.clone()).await;
    let leaf = bench.start(JOINER, chain.ops.clone()).await;
    bench.network.partition(
        VerifiedPeer::Node(admin.id()),
        VerifiedPeer::Node(leaf.id()),
    );

    // Only the relay has this extra head. Both ends must receive it through the initial
    // log hellos before the admin writes anything that needs forwarding.
    chain.add(SYNC_MARKER);
    let relay = bench.start(PEER, chain.ops.clone()).await;
    for target in [&admin, &leaf] {
        relay
            .connect(NodeAddr::new(target.id()))
            .await
            .expect("log dial");
    }
    eventually("both ends synced with the relay", || {
        [&admin, &leaf]
            .iter()
            .all(|node| node.membership().view().is_member(&id(SYNC_MARKER)))
    })
    .await;

    let subject = bench.carrier(STRANGER);
    let target = NodeAddr::new(leaf.id());
    assert!(log_dial_refused(&subject, &target).await);
    chain.add(STRANGER);
    admin
        .add_membership_ops(vec![chain.ops.last().expect("add").clone()])
        .await
        .expect("add");
    eventually("the leaf admits the new member", || {
        leaf.membership().view().is_member(&id(STRANGER))
    })
    .await;
    let admitted = subject
        .dial_stream(&target, LOG_ALPN)
        .await
        .expect("member");

    chain.revoke(STRANGER);
    admin
        .add_membership_ops(vec![chain.ops.pop().expect("revoke")])
        .await
        .expect("revoke");
    let closed = tokio::time::timeout(Duration::from_secs(5), admitted.control.closed())
        .await
        .expect("the leaf closes the revoked member's stream");
    assert_eq!(closed, LinkClosure::App(Closure::PEER_NOT_ALLOWED.into()));
    assert!(log_dial_refused(&subject, &target).await);
    for node in [&relay, &leaf] {
        assert_eq!(node.membership().view(), admin.membership().view());
        assert_eq!(stored(node), stored(&admin));
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn sibling_adds_converge_from_one_explicit_connection() {
    let bench = Bench::new();
    // The two adds share a parent. Neither bundle contains the other device's add.
    let peer = bench.start(PEER, Chain::genesis().add(PEER).first(2)).await;
    let joiner = bench
        .start(JOINER, Chain::genesis().add(JOINER).first(2))
        .await;
    assert!(!peer.membership().view().is_member(&id(JOINER)));
    assert!(!joiner.membership().view().is_member(&id(PEER)));
    assert!(log_dial_refused(&bench.carrier(JOINER), &NodeAddr::new(id(PEER))).await);

    joiner
        .connect(NodeAddr::new(id(PEER)))
        .await
        .expect("connect");
    eventually("the two sibling adds converge", || {
        peer.membership().view().is_member(&id(JOINER))
            && joiner.membership().view().is_member(&id(PEER))
    })
    .await;
    assert_eq!(stored(&peer), 3);
    assert_eq!(stored(&joiner), 3);
    assert!(!log_dial_refused(&bench.carrier(JOINER), &NodeAddr::new(id(PEER))).await);
}

/// Holds the control link until the test chooses its close and records any membership body.
#[derive(Clone)]
struct ProbePeer {
    control: mpsc::UnboundedSender<AcceptedLink>,
    pushes: mpsc::UnboundedSender<Vec<u8>>,
}

#[async_trait]
impl ProtocolHandler for ProbePeer {
    async fn serve(&self, link: AcceptedLink) {
        let control = Arc::clone(&link.link);
        if self.control.send(link).is_ok() {
            control.closed().await;
        }
    }
}

#[async_trait]
impl StreamHandler for ProbePeer {
    async fn serve(&self, link: StreamLink) {
        if let Some(body) = wire::read_one(link.stream).await {
            let _ = self.pushes.send(body);
        }
    }
}

/// Hold membership dials before any bytes can flow, including a member's reply.
struct HoldDial(mpsc::UnboundedSender<oneshot::Sender<()>>);

#[async_trait]
impl AccessHook for HoldDial {
    async fn check(&self, _: &VerifiedPeer, _: &[u8]) -> AccessDecision {
        let (release, wait) = oneshot::channel();
        self.0.send(release).expect("observe dial");
        wait.await.expect("release dial");
        AccessDecision::Admit
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_revoke_cancels_a_held_sync_and_only_the_final_notice_can_arrive() {
    use tokio::time::timeout;

    let bench = Bench::new();
    let mut chain = joiner_chain();
    let admin = bench.start(ADMIN, chain.ops.clone()).await;
    let (hold, mut dials) = mpsc::unbounded_channel();
    let (pushes, mut received) = mpsc::unbounded_channel();
    let probe = ProbePeer {
        control: mpsc::unbounded_channel().0,
        pushes,
    };
    bench.network.serve(
        id(PEER),
        Protocols::builder()
            .access(HoldDial(hold))
            .accept_stream(MEMBER_ALPN, probe)
            .build(),
    );

    // A member missing all heads is owed a full reply. Revoke while that dial is suspended.
    let bound = Duration::from_secs(5);
    wire::send_one(
        &bench.carrier(PEER),
        &NodeAddr::new(admin.id()),
        MEMBER_ALPN,
        push_of(vec![]),
    )
    .await
    .expect("request sync");
    let mut stale = timeout(bound, dials.recv())
        .await
        .expect("sync deadline")
        .expect("sync dial");
    chain.revoke(PEER);
    let revoke = chain.ops.last().expect("revoke").clone();
    let head = revoke.id();
    admin
        .add_membership_ops(vec![revoke])
        .await
        .expect("revoke");
    timeout(bound, stale.closed())
        .await
        .expect("stale dial cancelled");
    let notice = timeout(bound, dials.recv())
        .await
        .expect("notice deadline")
        .expect("notice dial");

    // A subsequent grant must never get into that notice or prompt another push to the peer.
    chain.add(STRANGER);
    admin
        .add_membership_ops(vec![chain.ops.pop().expect("add")])
        .await
        .expect("later add");
    notice.send(()).expect("release only the notice");
    let body = timeout(bound, received.recv())
        .await
        .expect("delivery deadline")
        .expect("notice");
    let push = MemberPush::decode(&body).expect("member push");
    assert_eq!(push.heads, vec![head]);
    assert_eq!(push.envelopes.len(), chain.ops.len());
    stays("no more pushes to the revoked peer", || dials.is_empty()).await;
}

async fn next_probe(controls: &mut mpsc::UnboundedReceiver<AcceptedLink>) -> AcceptedLink {
    tokio::time::timeout(Duration::from_secs(5), controls.recv())
        .await
        .expect("control probe deadline")
        .expect("control probe")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn only_peer_not_allowed_permits_a_proof_and_revocation_wins_during_the_probe() {
    let bench = Bench::new();
    let (control, mut controls) = mpsc::unbounded_channel();
    let (pushes, mut received) = mpsc::unbounded_channel();
    let probe = ProbePeer { control, pushes };
    bench.network.serve(
        id(PEER),
        Protocols::builder()
            .accept(Alpn::AppServer.as_bytes(), probe.clone())
            .accept_stream(MEMBER_ALPN, probe)
            .build(),
    );
    let mut chain = Chain::genesis();
    let joiner = bench.start(JOINER, chain.first(1)).await;
    joiner
        .connect(NodeAddr::new(id(PEER)))
        .await
        .expect("connect");
    stays("an inactive sender has no proof to offer", || {
        controls.is_empty() && received.is_empty()
    })
    .await;
    chain.add(JOINER);
    joiner
        .add_membership_ops(vec![chain.ops.last().expect("own add").clone()])
        .await
        .expect("own add");

    let mut first = next_probe(&mut controls).await;
    assert!(
        tokio::time::timeout(Duration::from_millis(50), first.control.recv())
            .await
            .is_err()
    );
    first.link.close(AppClose::new(4403, "peer_revoked"));
    let second = next_probe(&mut controls).await;
    assert!(received.is_empty(), "the close reason also has to match");

    // An unrelated add cannot bypass bounded push by flooding the membership log.
    chain.add(STRANGER);
    joiner
        .add_membership_ops(vec![chain.ops.last().expect("add").clone()])
        .await
        .expect("add");
    second.link.close(Closure::PEER_NOT_ALLOWED.into());
    let third = next_probe(&mut controls).await;
    let proof = MemberPush::decode(&received.try_recv().expect("bounded push")).expect("proof");
    assert_eq!(proof.envelopes, Chain::genesis().add(JOINER).envelopes());

    chain.revoke(PEER);
    joiner
        .add_membership_ops(vec![chain.ops.pop().expect("revoke")])
        .await
        .expect("revoke");
    third.link.close(Closure::PEER_NOT_ALLOWED.into());
    stays("no further proof or flood to a revoked peer", || {
        received.is_empty()
    })
    .await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_rotated_key_is_not_an_unknown_peer() {
    let bench = Bench::new();
    let mut chain = Chain::genesis();
    let old = bench.start(ADMIN, chain.first(1)).await;
    chain.add(JOINER);
    let signature =
        core_membership::op::rotate_proof(&key(PEER), &id(ADMIN), &chain.constellation());
    chain.then(OpPayload::Rotate {
        new_key: id(PEER),
        new_key_sig: signature,
    });
    let joiner = bench.start(JOINER, chain.ops).await;
    assert!(matches!(
        joiner.membership().view().status(&id(ADMIN)),
        Some(core_membership::MemberStatus::Rotated { .. })
    ));
    joiner
        .connect(NodeAddr::new(id(ADMIN)))
        .await
        .expect("connect");
    stays("the old key receives no proof", || stored(&old) == 1).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_joiner_the_peer_refuses_pushes_its_proof_and_is_admitted() {
    let bench = Bench::new();
    let chain = joiner_chain();
    // The peer has not heard of the joiner's add; the joiner holds it.
    let peer = bench.start(PEER, chain.first(2)).await;
    let joiner = bench.start(JOINER, chain.first(3)).await;
    assert!(!peer.membership().view().is_member(&id(JOINER)));

    joiner
        .connect(NodeAddr::new(id(PEER)))
        .await
        .expect("connect");

    eventually("the peer admits the joiner from its proof", || {
        peer.membership().view().is_member(&id(JOINER))
    })
    .await;
    assert_eq!(stored(&peer), 3, "the joiner's add is stored");
    let stranger = bench.carrier(JOINER);
    assert!(!log_dial_refused(&stranger, &NodeAddr::new(id(PEER))).await);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_strangers_proof_push_is_accepted_before_the_dial_returns() {
    let bench = Bench::new();
    let chain = joiner_chain();
    let peer = bench.start(PEER, chain.first(2)).await;
    let joiner = bench.carrier(JOINER);
    let target = NodeAddr::new(id(PEER));
    assert!(log_dial_refused(&joiner, &target).await);

    let mut log = MembershipLog::new(chain.constellation());
    for op in &chain.ops {
        log.insert(op.clone()).expect("insert");
    }
    let proof = proof_bundle(&log, &id(JOINER), PushLimits::default()).expect("proof");
    wire::send_one(&joiner, &target, MEMBER_ALPN, push_of(proof))
        .await
        .expect("the push is taken");

    assert!(peer.membership().view().is_member(&id(JOINER)));
    assert_eq!(stored(&peer), 3);
    assert!(!log_dial_refused(&joiner, &target).await);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_strangers_push_without_a_proof_is_refused_and_nothing_is_stored() {
    let bench = Bench::new();
    let chain = joiner_chain();
    let peer = bench.start(PEER, chain.first(2)).await;
    let stranger = bench.carrier(STRANGER);
    let target = NodeAddr::new(id(PEER));

    // Valid ops, but they admit node 3, not the pusher.
    wire::send_one(&stranger, &target, MEMBER_ALPN, push_of(chain.envelopes()))
        .await
        .expect("the stream is admitted");

    stays("the refused push stores nothing", || {
        stored(&peer) == 2 && !peer.membership().view().is_member(&id(JOINER))
    })
    .await;
    assert!(log_dial_refused(&stranger, &target).await);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_push_past_the_budget_is_refused_and_a_members_is_taken_whole() {
    let bench = Bench::new();
    // Genesis, the peer's add, 63 other adds, then the joiner's add: a 66-op proof, past the
    // 64-op budget.
    let mut chain = Chain::genesis();
    chain.add(PEER);
    for n in 10..=72 {
        chain.add(n);
    }
    chain.add(JOINER);
    let mut log = MembershipLog::new(chain.constellation());
    for op in &chain.ops {
        log.insert(op.clone()).expect("insert");
    }
    assert_eq!(
        proof_bundle(&log, &id(JOINER), PushLimits::default()),
        Err(ProofError::TooLarge)
    );
    let peer = bench.start(PEER, chain.first(2)).await;
    let target = NodeAddr::new(id(PEER));

    let joiner = bench.carrier(JOINER);
    wire::send_one(&joiner, &target, MEMBER_ALPN, push_of(chain.envelopes()))
        .await
        .expect("the stream is admitted");
    stays("the over-budget push stores nothing", || {
        stored(&peer) == 2 && !peer.membership().view().is_member(&id(JOINER))
    })
    .await;
    assert!(log_dial_refused(&joiner, &target).await);

    // The same ops from the admin, a member, are taken whole.
    let admin = bench.carrier(ADMIN);
    wire::send_one(&admin, &target, MEMBER_ALPN, push_of(chain.envelopes()))
        .await
        .expect("the member's push is taken");
    assert_eq!(stored(&peer), chain.ops.len());
    assert!(peer.membership().view().is_member(&id(JOINER)));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_revoked_node_is_refused_on_the_membership_protocol_and_the_log() {
    let bench = Bench::new();
    let mut chain = joiner_chain();
    chain.revoke(JOINER);
    let peer = bench.start(PEER, chain.ops.clone()).await;
    let revoked = bench.carrier(JOINER);
    let target = NodeAddr::new(id(PEER));

    let pushed = wire::send_one(&revoked, &target, MEMBER_ALPN, push_of(chain.envelopes())).await;
    assert!(refused(&pushed), "{pushed:?}");
    assert!(log_dial_refused(&revoked, &target).await);
    assert_eq!(stored(&peer), chain.ops.len());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn revocation_closes_already_admitted_log_and_payload_streams() {
    use tokio::io::AsyncReadExt;
    use tokio::time::timeout;

    let bench = Bench::new();
    let mut chain = joiner_chain();
    let peer = bench.start(PEER, chain.ops.clone()).await;
    let client = bench.carrier(JOINER);
    let target = NodeAddr::new(id(PEER));
    let bound = Duration::from_secs(5);
    let mut log = client.dial_stream(&target, LOG_ALPN).await.expect("active");
    // The hello proves this is a running replication session, not just an accepted dial.
    timeout(bound, log.stream.read_u8())
        .await
        .expect("hello deadline")
        .expect("hello");
    let blob = client
        .dial_stream(&target, BLOB_ALPN)
        .await
        .expect("active");
    chain.revoke(JOINER);
    peer.add_membership_ops(vec![chain.ops.pop().expect("revoke")])
        .await
        .expect("publish");
    for link in [log, blob] {
        let closed = timeout(bound, link.control.closed())
            .await
            .expect("revocation closes the link");
        assert_eq!(
            closed,
            LinkClosure::App(AppClose::from(Closure::PEER_NOT_ALLOWED))
        );
    }
    assert!(log_dial_refused(&client, &target).await);
}
