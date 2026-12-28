//! Restarts and quorum claims on real nodes over the in-process carrier: the startup probe before
//! a restarted holder resumes (with and without a quorum), a move interrupted after its seal and
//! finished from the log alone once both nodes restart, a failover that claims only with a
//! majority of votes, a create whose runtime did not start, finished by creating again, and no
//! failover between runtimes nobody can see (I6).

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::InProcessNetwork;
use core_carrier::{NodeAddr, VerifiedPeer};
use core_log::{AgentLog, Incoming, Pos, SignedEntry};
use core_membership::{
    Capability, CatalogRoot, MembershipLog, MembershipView, Op, OpHeader, OpId, OpPayload, Preset,
    SignedOp,
};
use core_node::{
    AgentRuntime, AppServerEndpoint, MoveOptions, Node, NodeConfig, NodeError, Quiesce,
    RuntimeError, RuntimeHost, RuntimeInfo,
};
use core_placement::{Gate, MembershipJudge, PlacementRecord};
use core_projection::testing::{FixtureStore, expand, write_file};
use core_projection::{Gitoxide, layout};
use core_proto::bcbor::Value as Cbor;
use core_proto::crypto::NodeKey;
use core_proto::{AgentId, Epoch, NodeId};
use core_store::{BindingKey, MemoryStore, Namespace, PayloadState, PlacementState, Store};
use core_testkit::contract_path;

#[path = "restart_and_quorum/start_retry.rs"]
mod start_retry;

#[path = "restart_and_quorum/probe_peer.rs"]
mod probe_peer;

#[path = "restart_and_quorum/failed_export.rs"]
mod failed_export;
#[path = "restart_and_quorum/metadata_sweep.rs"]
mod metadata_sweep;

#[path = "restart_and_quorum/seal_delivery.rs"]
mod seal_delivery;

#[path = "restart_and_quorum/actor_ownership.rs"]
mod actor_ownership;
#[path = "restart_and_quorum/takeover.rs"]
mod takeover;

/// A runtime host that runs nothing and records its calls; while `refuse_start` is set, starting
/// a runtime fails.
#[derive(Default)]
struct FakeHost {
    calls: Mutex<Vec<String>>,
    refuse_start: AtomicBool,
    /// When armed, signal that quiesce is waiting and never return idle.
    blocked_drain: std::sync::OnceLock<tokio::sync::Notify>,
    refuse_stop: AtomicBool,
    #[cfg(feature = "testing")]
    stop_gate: Option<(tokio::sync::Notify, tokio::sync::Notify)>,
    release_refusal: Option<tokio::sync::Notify>,
    release_success: Option<tokio::sync::Notify>,
    /// Reports no letta-code version and no patch ids: a runtime the host cannot see (I6).
    unknown_runtime: bool,
}

impl FakeHost {
    fn started(&self) -> bool {
        self.calls
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .iter()
            .any(|c| c.starts_with("start"))
    }

    fn note(&self, call: String) {
        self.calls
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(call);
    }
}

#[async_trait]
impl RuntimeHost for FakeHost {
    fn info(&self) -> RuntimeInfo {
        if self.unknown_runtime {
            return RuntimeInfo::default();
        }
        RuntimeInfo {
            letta_code_version: Some("0.34.70".into()),
            patch_ids: Some(vec!["lcp-memory-lf".into(), "lcp-model-profile".into()]),
            patches_applied: Some((2, 0)),
            models: vec!["profile/main".into(), "profile/fast".into()],
            patch_ids_sha256: None,
            patches_from_file: false,
        }
    }

    async fn start(&self, spec: &AgentRuntime) -> Result<AppServerEndpoint, RuntimeError> {
        if self.refuse_start.load(Ordering::SeqCst) {
            self.note("refused".into());
            if let Some(release) = &self.release_refusal {
                release.notified().await;
            }
            return Err(RuntimeError::Failed("start refused".into()));
        }
        if let Some(release) = &self.release_success
            && !self.started()
        {
            self.note("attaching".into());
            release.notified().await;
        }
        self.note(format!("start {}", spec.agent_id.as_str()));
        Ok(AppServerEndpoint {
            url: "ws://127.0.0.1:0".into(),
        })
    }

    async fn stop(&self, agent: &AgentId) -> Result<(), RuntimeError> {
        self.note(format!("stop {}", agent.as_str()));
        #[cfg(feature = "testing")]
        if let Some((entered, release)) = &self.stop_gate {
            entered.notify_one();
            release.notified().await;
        }
        if self.refuse_stop.load(Ordering::SeqCst) {
            return Err(RuntimeError::Failed("detach uncertain".into()));
        }
        Ok(())
    }

    async fn quiesce(&self, agent: &AgentId, _timeout: Duration) -> Result<Quiesce, RuntimeError> {
        self.note(format!("quiesce {}", agent.as_str()));
        if let Some(entered) = self.blocked_drain.get() {
            entered.notify_one();
            return std::future::pending().await;
        }
        Ok(Quiesce::Idle)
    }

    async fn checkpoint(&self, agent: &AgentId) -> Result<(), RuntimeError> {
        self.note(format!("checkpoint {}", agent.as_str()));
        Ok(())
    }

    async fn abort_turn(&self, agent: &AgentId) -> Result<(), RuntimeError> {
        self.note(format!("abort {}", agent.as_str()));
        Ok(())
    }

    fn endpoint(&self) -> Option<AppServerEndpoint> {
        None
    }
}

fn key(n: u8) -> NodeKey {
    NodeKey::from_seed(&[n; 32])
}

fn id(n: u8) -> NodeId {
    key(n).node_id()
}

fn op(
    payload: OpPayload,
    parents: BTreeSet<OpId>,
    constellation: Option<OpId>,
    ts: u64,
) -> SignedOp {
    SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation,
                issuer: id(1),
                parents,
                ts_ms: ts,
            },
            payload,
            extensions: BTreeMap::new(),
        },
        &key(1),
    )
    .expect("op")
}

/// Node 1 founds the constellation; nodes 2 and 3 join as desktop nodes; then `policy`, if any.
fn membership(policy: Option<Cbor>) -> (OpId, Vec<SignedOp>) {
    let genesis = op(
        OpPayload::Genesis {
            caps: Preset::FirstDevice.capabilities(),
            name: Some("node-a".into()),
            label: None,
            catalog_root: CatalogRoot([0; 16]),
        },
        BTreeSet::new(),
        None,
        1,
    );
    let constellation = genesis.id();
    let mut ops = vec![genesis];
    for (n, name) in [(2_u8, "node-b"), (3, "node-c")] {
        let parent = ops.last().expect("op").id();
        ops.push(op(
            OpPayload::Add {
                subject: id(n),
                caps: Preset::DesktopNode.capabilities(),
                name: Some(name.into()),
            },
            BTreeSet::from([parent]),
            Some(constellation),
            u64::from(n),
        ));
    }
    if let Some(policy) = policy {
        let parent = ops.last().expect("op").id();
        ops.push(op(
            OpPayload::PolicySet { policy },
            BTreeSet::from([parent]),
            Some(constellation),
            9,
        ));
    }
    let mut log = MembershipLog::new(constellation);
    for op in &ops {
        log.insert(op.clone()).expect("insert");
    }
    assert!(log.evaluate().rejections.is_empty());
    (constellation, ops)
}

fn view(constellation: OpId, ops: &[SignedOp]) -> MembershipView {
    let mut log = MembershipLog::new(constellation);
    for op in ops {
        log.insert(op.clone()).expect("insert");
    }
    log.evaluate().view
}

/// A quorum of nodes 1-3 (the voters sorted, as BCBOR sets are), majority required.
fn quorum_of_three() -> Cbor {
    let mut voters: Vec<NodeId> = (1..=3).map(id).collect();
    voters.sort_by(|a, b| a.as_bytes().cmp(b.as_bytes()));
    Cbor::Map(BTreeMap::from([(
        0,
        Cbor::Array(
            voters
                .iter()
                .map(|v| Cbor::Bytes(v.as_bytes().to_vec()))
                .collect(),
        ),
    )]))
}

struct TestNode {
    node: Node<MemoryStore>,
    host: Arc<FakeHost>,
    store: Arc<MemoryStore>,
    backend: PathBuf,
}

struct Cluster {
    network: InProcessNetwork,
    root: PathBuf,
    constellation: OpId,
    ops: Vec<SignedOp>,
    unknown_runtime: bool,
    startup_probe: Duration,
}

#[tokio::test]
async fn periodic_checkpoint_does_not_export_bytes_hidden_by_debounce() {
    let root = tempfile::tempdir().expect("test root");
    let (constellation, ops) = membership(None);
    let backend = root.path().join("backend");
    std::fs::create_dir(&backend).expect("backend");
    let mut config = NodeConfig::new(
        Arc::new(key(1)),
        backend.clone(),
        root.path().join("data"),
        constellation,
        ops,
    );
    config.tick = Duration::from_millis(20);
    config.watch_debounce = Duration::from_mins(1);
    let network = InProcessNetwork::new();
    let node = Node::start(
        config,
        Arc::new(MemoryStore::new()),
        Arc::new(network.carrier(VerifiedPeer::Node(id(1)))),
        Arc::new(FakeHost::default()),
    )
    .await
    .expect("start node");
    let agent = AgentId::new("checkpoint-delta");
    node.create_agent(&agent).await.expect("create agent");
    let handle = node.agent(&agent);
    let initial = handle.checkpoint().await.expect("initial checkpoint");
    let conversation = layout::ConversationKey::Default {
        agent: agent.as_str().into(),
    };
    let relative = format!("conversations/{}/messages.jsonl", conversation.dir_name());
    write_file(&backend, &relative, b"{}\n").expect("unreported transcript");
    for seq in 1..=500 {
        handle
            .append_feed(core_node::FeedEntry {
                conversation_id: core_proto::ConversationId::new("checkpoint-delta"),
                turn: format!("turn-{seq}"),
                kind: "turn_closed".into(),
                entry: br#"{"type":"turn_closed"}"#.to_vec(),
                replaces_feed_seq: None,
            })
            .await
            .expect("append feed");
    }
    let periodic = tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            let pos = node
                .placement(&agent)
                .expect("placement")
                .expect("holder")
                .tip;
            if pos.seq > initial.seq + 500 {
                break pos;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .expect("periodic checkpoint");
    assert_eq!(
        periodic.seq,
        initial.seq + 501,
        "only the checkpoint was written"
    );
    let explicit = handle.checkpoint().await.expect("explicit checkpoint");
    assert_eq!(explicit.seq, periodic.seq + 2, "export then checkpoint");
    node.shutdown().await;
}

#[tokio::test]
async fn feed_append_can_finish_while_metadata_sweep_is_blocked() {
    let root = tempfile::tempdir().expect("test root");
    let (constellation, ops) = membership(None);
    let backend = root.path().join("backend");
    std::fs::create_dir(&backend).expect("backend");
    let mut config = NodeConfig::new(
        Arc::new(key(1)),
        backend.clone(),
        root.path().join("data"),
        constellation,
        ops,
    );
    config.tick = Duration::from_millis(20);
    config.watch_debounce = Duration::from_mins(1);
    core_projection::testing::set_sweep_interval(backend.clone(), 500);
    let network = InProcessNetwork::new();
    let node = Node::start(
        config,
        Arc::new(MemoryStore::new()),
        Arc::new(network.carrier(VerifiedPeer::Node(id(1)))),
        Arc::new(FakeHost::default()),
    )
    .await
    .expect("node");
    let agent = AgentId::new("audit-barrier");
    node.create_agent(&agent).await.expect("agent");
    let dir = layout::ConversationKey::Default {
        agent: agent.as_str().into(),
    }
    .dir_name();
    let relative = format!("conversations/{dir}/messages.jsonl");
    write_file(&backend, &relative, b"{}\n").expect("transcript");
    let (entered, observed) = std::sync::mpsc::channel();
    let (release, barrier) = std::sync::mpsc::channel();
    let barrier = std::sync::Mutex::new(barrier);
    core_projection::testing::on_sweep(backend, move || {
        entered.send(()).unwrap();
        let _ = barrier.lock().unwrap().recv();
    });
    tokio::task::spawn_blocking(move || observed.recv_timeout(Duration::from_secs(25)))
        .await
        .unwrap()
        .expect("sweep started");
    let handle = node.agent(&agent);
    let result = tokio::time::timeout(
        Duration::from_secs(2),
        handle.append_feed(core_node::FeedEntry {
            conversation_id: core_proto::ConversationId::new("audit-barrier"),
            turn: "turn".into(),
            kind: "turn_closed".into(),
            entry: br#"{"type":"turn_closed"}"#.to_vec(),
            replaces_feed_seq: None,
        }),
    )
    .await;
    release.send(()).expect("release sweep");
    assert_eq!(
        result
            .expect("feed must not await the sweep")
            .expect("feed"),
        1
    );
    node.shutdown().await;
}

#[cfg(unix)]
#[tokio::test]
async fn admission_can_run_while_holder_scan_waits_on_disk() {
    let root = tempfile::tempdir().expect("test root");
    let (constellation, ops) = membership(None);
    let backend = root.path().join("backend");
    std::fs::create_dir(&backend).expect("backend");
    let mut config = NodeConfig::new(
        Arc::new(key(1)),
        backend.clone(),
        root.path().join("data"),
        constellation,
        ops,
    );
    config.worker_threads = 1;
    config.watch_debounce = Duration::from_secs(30);
    let network = InProcessNetwork::new();
    let node = Arc::new(
        Node::start(
            config,
            Arc::new(MemoryStore::new()),
            Arc::new(network.carrier(VerifiedPeer::Node(id(1)))),
            Arc::new(FakeHost::default()),
        )
        .await
        .expect("start node"),
    );
    let agent = AgentId::new("scan-latency");
    node.create_agent(&agent).await.expect("create agent");
    let path = transcript_fifo(&backend, &agent);
    let handle = node.agent(&agent);
    let (entered, scan_entry) = tokio::sync::oneshot::channel();
    core_projection::testing::on_file_open(path.clone(), move || {
        let _ = entered.send(());
    });
    let checkpoint = handle.checkpoint();
    tokio::pin!(checkpoint);
    tokio::select! {
        biased;
        result = &mut checkpoint => panic!("scan did not pause: {result:?}"),
        result = tokio::time::timeout(Duration::from_secs(5), scan_entry) => {
            result.expect("scan entered").expect("scan entry signal");
        }
    }
    let start = std::time::Instant::now();
    let query = node.runtime().spawn({
        let node = Arc::clone(&node);
        let agent = agent.clone();
        async move { node.placement_for_admission(&agent) }
    });
    tokio::pin!(query);
    let while_blocked = tokio::time::timeout(Duration::from_millis(500), &mut query).await;
    // On Unix, opening both ends releases the blocked read-only open and avoids
    // hanging the runtime on a failed assertion. Keep it alive until the reply.
    let pipe = std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open(path)
        .expect("release FIFO");
    let _ = checkpoint.await;
    drop(pipe);
    let elapsed = start.elapsed();
    eprintln!(
        "single worker: placement completed during blocked scan = {}, waited {elapsed:?}",
        while_blocked.is_ok()
    );
    let result = while_blocked
        .expect("placement scheduled before scan release")
        .expect("placement task")
        .expect("placement lookup")
        .expect("known agent");
    assert_eq!(result.1, core_placement::Gate::Active);
}

#[cfg(unix)]
fn transcript_fifo(backend: &std::path::Path, agent: &AgentId) -> std::path::PathBuf {
    let conversation = core_projection::layout::ConversationKey::Default {
        agent: agent.as_str().into(),
    };
    let dir = backend.join("conversations").join(conversation.dir_name());
    std::fs::create_dir_all(&dir).expect("conversation directory");
    let path = dir.join("messages.jsonl");
    assert!(
        std::process::Command::new("mkfifo")
            .arg(&path)
            .status()
            .expect("mkfifo")
            .success()
    );
    path
}

#[derive(Default)]
struct WriterBarrierStore {
    inner: MemoryStore,
    next_write: std::sync::Mutex<
        Option<(
            tokio::sync::oneshot::Sender<()>,
            std::sync::mpsc::Receiver<()>,
        )>,
    >,
}

impl Store for WriterBarrierStore {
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
        // Intercept executor writes, not unrelated catalog persistence. Block
        // before entering MemoryStore so reads can proceed, as with SQLite WAL.
        if std::any::type_name::<E>() == std::any::type_name::<core_node::NodeError>() {
            let barrier = self.next_write.lock().unwrap().take();
            if let Some((entered, release)) = barrier {
                let _ = entered.send(());
                let _ = release.recv();
            }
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

#[tokio::test]
async fn placement_runs_during_back_to_back_feed_writer_waits() {
    let root = tempfile::tempdir().expect("test root");
    let (constellation, ops) = membership(None);
    let backend = root.path().join("backend");
    std::fs::create_dir(&backend).expect("backend");
    let mut config = NodeConfig::new(
        Arc::new(key(1)),
        backend,
        root.path().join("data"),
        constellation,
        ops,
    );
    config.worker_threads = 1;
    let network = InProcessNetwork::new();
    let store = Arc::new(WriterBarrierStore::default());
    let node = Arc::new(
        Node::start(
            config,
            Arc::clone(&store),
            Arc::new(network.carrier(VerifiedPeer::Node(id(1)))),
            Arc::new(FakeHost::default()),
        )
        .await
        .expect("start node"),
    );
    let agent = AgentId::new("writer-barrier");
    node.create_agent(&agent).await.expect("create agent");
    let handle = node.agent(&agent);
    let deadline = Duration::from_secs(2);
    for seq in 1..=3 {
        let (entered, waiting) = tokio::sync::oneshot::channel();
        let (release, blocked) = std::sync::mpsc::channel();
        *store.next_write.lock().unwrap() = Some((entered, blocked));
        let feed = handle.append_feed(core_node::FeedEntry {
            conversation_id: core_proto::ConversationId::new("writer-barrier"),
            turn: format!("turn-{seq}"),
            kind: "turn_closed".into(),
            entry: br#"{"type":"turn_closed"}"#.to_vec(),
            replaces_feed_seq: None,
        });
        tokio::pin!(feed);
        tokio::select! {
            result = &mut feed => panic!("feed did not wait for writer: {result:?}"),
            result = tokio::time::timeout(deadline, waiting) => result.expect("writer reached").expect("barrier entered"),
        }
        let query = node.runtime().spawn({
            let node = Arc::clone(&node);
            let agent = agent.clone();
            async move { node.placement_for_admission(&agent) }
        });
        let placement = tokio::time::timeout(deadline, query).await;
        release.send(()).expect("release writer");
        assert_eq!(feed.await.expect("commit feed"), seq);
        let (_, gate) = placement
            .expect("placement must run before writer release")
            .expect("placement task")
            .expect("lookup")
            .expect("known placement");
        assert_eq!(gate, core_placement::Gate::Active);
    }
}

impl Cluster {
    fn new(root: &Path, policy: Option<Cbor>) -> Self {
        let (constellation, ops) = membership(policy);
        Self {
            network: InProcessNetwork::new(),
            root: root.to_path_buf(),
            constellation,
            ops,
            unknown_runtime: false,
            startup_probe: Duration::from_millis(300),
        }
    }

    /// Every node this cluster starts runs on a host that cannot see its runtime.
    fn with_unknown_runtimes(mut self) -> Self {
        self.unknown_runtime = true;
        self
    }

    /// Starts node `n` on `store` (a fresh one, or the store of an earlier run: a restart).
    async fn start(&self, n: u8, store: Option<Arc<MemoryStore>>) -> TestNode {
        let host = Arc::new(FakeHost {
            unknown_runtime: self.unknown_runtime,
            ..FakeHost::default()
        });
        self.start_with_host(n, store, host).await
    }

    async fn start_with_host(
        &self,
        n: u8,
        store: Option<Arc<MemoryStore>>,
        host: Arc<FakeHost>,
    ) -> TestNode {
        let carrier = Arc::new(self.network.carrier(VerifiedPeer::Node(id(n))));
        self.start_with_carrier(n, store, host, carrier).await
    }

    async fn start_with_carrier(
        &self,
        n: u8,
        store: Option<Arc<MemoryStore>>,
        host: Arc<FakeHost>,
        carrier: Arc<dyn core_carrier::Carrier>,
    ) -> TestNode {
        let backend = self.root.join(format!("node{n}")).join("backend");
        let data = self.root.join(format!("node{n}")).join("data");
        std::fs::create_dir_all(&backend).expect("backend");
        let store = store.unwrap_or_else(|| {
            let store = Arc::new(MemoryStore::new());
            for (profile, handle) in [
                ("profile/main", "lmstudio/x-main"),
                ("profile/fast", "lmstudio/x-fast"),
            ] {
                store
                    .bindings()
                    .set_binding(
                        &BindingKey::ModelProfile(profile.into()),
                        &format!("{handle}-{n}"),
                    )
                    .expect("binding");
            }
            store
        });
        let mut config = NodeConfig::new(
            Arc::new(key(n)),
            backend.clone(),
            data,
            self.constellation,
            self.ops.clone(),
        );
        config.tick = Duration::from_millis(100);
        config.startup_probe = self.startup_probe;
        let node = Node::start(
            config,
            Arc::clone(&store),
            carrier,
            Arc::clone(&host) as Arc<dyn RuntimeHost>,
        )
        .await
        .expect("start node");
        self.network.serve(id(n), node.protocols());
        TestNode {
            node,
            host,
            store,
            backend,
        }
    }

    fn partition(&self, a: u8, b: u8) {
        self.network
            .partition(VerifiedPeer::Node(id(a)), VerifiedPeer::Node(id(b)));
    }

    fn heal(&self, a: u8, b: u8) {
        self.network
            .heal(VerifiedPeer::Node(id(a)), VerifiedPeer::Node(id(b)));
    }
}

async fn connect(from: &TestNode, to: &TestNode) {
    from.node
        .connect(NodeAddr::new(to.node.id()))
        .await
        .expect("connect");
}

async fn eventually(what: &str, mut check: impl FnMut() -> bool) {
    for _ in 0..300 {
        if check() {
            return;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("timed out waiting for {what}");
}

fn record(node: &TestNode, agent: &AgentId) -> Option<PlacementRecord> {
    node.node.placement(agent).ok().flatten()
}

fn tip(node: &TestNode, agent: &AgentId) -> Option<Pos> {
    record(node, agent).map(|r| r.tip)
}

fn fixture() -> FixtureStore {
    let fixture: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    FixtureStore::from_json(&fixture)
}

/// The chosen node creates the agent over the fixture store and holds it.
async fn create_on(a: &TestNode, store: &FixtureStore) -> AgentId {
    let agent = AgentId::new(store.agent.clone());
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");
    agent
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_create_whose_runtime_did_not_start_is_finished_by_creating_again() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let store = fixture();
    let agent = AgentId::new(store.agent.clone());
    store.write(&Gitoxide, &a.backend).expect("fixture store");

    a.host.refuse_start.store(true, Ordering::SeqCst);
    let failed = a.node.create_agent(&agent).await;
    assert!(matches!(failed, Err(NodeError::Runtime(_))), "{failed:?}");
    let genesis = record(&a, &agent).expect("the genesis stays written");
    assert_eq!((genesis.epoch.claimant, genesis.tip.seq), (id(1), 0));
    assert!(!a.host.started());
    assert!(
        !a.node
            .gate(&agent)
            .expect("gate during failed start")
            .accepts()
    );

    a.host.refuse_start.store(false, Ordering::SeqCst);
    a.node
        .create_agent(&agent)
        .await
        .expect("creating again finishes the create");
    assert!(a.host.started());
    a.node
        .agent(&agent)
        .flush()
        .await
        .expect("A holds and writes");
    let again = a.node.create_agent(&agent).await;
    assert!(matches!(again, Err(NodeError::Refused(_))), "{again:?}");
    a.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn losing_execution_stops_the_only_holder_even_when_placement_disappears() {
    let subject = id(2);
    let execute = Capability::new(Capability::NODE_EXECUTE).expect("capability");
    for change in [
        OpPayload::Revoke {
            subject,
            reason: None,
        },
        OpPayload::Grant {
            subject,
            caps_add: BTreeSet::new(),
            caps_remove: BTreeSet::from([execute]),
        },
    ] {
        let temp = tempfile::tempdir().expect("tempdir");
        let cluster = Cluster::new(temp.path(), None);
        let node = cluster.start(2, None).await;
        let agent = create_on(&node, &fixture()).await;
        let holder = node.node.agent(&agent);
        let before = record(&node, &agent).expect("sole holder");
        assert_eq!(before.epoch.claimant, subject);
        assert_eq!(node.node.gate(&agent).expect("gate"), Gate::Active);

        let remains_member = matches!(change, OpPayload::Grant { .. });
        let removal = op(
            change,
            BTreeSet::from([cluster.ops.last().expect("head").id()]),
            Some(cluster.constellation),
            4,
        );
        if remains_member {
            // No actor command accompanies this direct update.
            assert!(
                node.node
                    .membership()
                    .insert([removal])
                    .expect("remove execution")
            );
        } else {
            assert!(
                node.node
                    .add_membership_ops(vec![removal])
                    .await
                    .expect("revoke")
            );
        }
        let view = node.node.membership().view();
        assert_eq!(view.is_member(&subject), remains_member);
        assert!(!view.has_capability(&subject, Capability::NODE_EXECUTE));
        assert_eq!(node.node.placement(&agent).expect("placement"), None);
        assert_eq!(node.node.gate(&agent).expect("gate"), Gate::Placeless);

        // No host command should be needed to stop the runtime and its watcher.
        eventually("revoked holder to stop", || {
            node.host
                .calls
                .lock()
                .expect("calls")
                .iter()
                .any(|call| call.starts_with("stop "))
        })
        .await;
        assert!(holder.checkpoint().await.is_err());
        assert_eq!(
            *node.host.calls.lock().expect("calls"),
            [
                format!("start {}", agent.as_str()),
                format!("abort {}", agent.as_str()),
                format!("stop {}", agent.as_str())
            ]
        );
        let segment = node
            .store
            .read(|txn| txn.segment(&holder.log_id(), &before.epoch))
            .expect("segment")
            .expect("old log retained");
        assert_eq!(
            (segment.head_seq, segment.head_hash),
            (before.tip.seq, before.tip.hash)
        );
        node.node.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn losing_execution_interrupts_a_blocked_move_before_checkpoint() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let source = cluster.start(2, None).await;
    let target = cluster.start(1, None).await;
    let agent = create_on(&source, &fixture()).await;
    let before = record(&source, &agent).expect("holder");
    connect(&source, &target).await;
    eventually("target to replicate", || {
        tip(&target, &agent) == Some(before.tip)
    })
    .await;

    let entered = source
        .host
        .blocked_drain
        .get_or_init(tokio::sync::Notify::new);
    let holder = source.node.agent(&agent);
    let log_id = holder.log_id();
    let destination = target.node.id();
    let options = MoveOptions {
        quiesce_timeout_ms: 30_000,
        stop_turn: true,
    };
    let moving = tokio::spawn(async move { holder.move_to(destination, options).await });
    tokio::time::timeout(Duration::from_secs(15), entered.notified())
        .await
        .expect("host entered quiesce");
    assert_eq!(source.node.gate(&agent).expect("gate"), Gate::Moving);

    // Direct publication only: neither an actor command nor an idle reply releases this wait.
    let removal = op(
        OpPayload::Grant {
            subject: source.node.id(),
            caps_add: BTreeSet::new(),
            caps_remove: BTreeSet::from([
                Capability::new(Capability::NODE_EXECUTE).expect("capability")
            ]),
        },
        BTreeSet::from([cluster.ops.last().expect("head").id()]),
        Some(cluster.constellation),
        4,
    );
    assert!(
        source
            .node
            .membership()
            .insert([removal])
            .expect("remove execution")
    );
    let result = tokio::time::timeout(Duration::from_secs(5), moving)
        .await
        .expect("revocation must not wait for the quiesce deadline")
        .expect("join");
    assert!(
        matches!(&result, Err(NodeError::MoveAborted { reason, refusal: None, detail }) if reason == "fenced" && detail.is_empty()),
        "{result:?}"
    );
    assert_eq!(source.node.gate(&agent).expect("gate"), Gate::Placeless);
    assert!(source.node.agent(&agent).flush().await.is_err());
    assert_eq!(
        *source.host.calls.lock().expect("calls"),
        [
            format!("start {}", agent.as_str()),
            format!("quiesce {}", agent.as_str()),
            format!("abort {}", agent.as_str()),
            format!("stop {}", agent.as_str()),
        ]
    );
    assert!(!target.host.started());
    let segment = source
        .store
        .read(|txn| txn.segment(&log_id, &before.epoch))
        .expect("segment")
        .expect("retained log");
    assert_eq!(
        (segment.head_seq, segment.head_hash),
        (before.tip.seq, before.tip.hash)
    );
    source.node.shutdown().await;
    target.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn without_a_quorum_a_restarted_holder_resumes_alone_after_its_probe() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;

    // No peer answers; `resume_alone` is true without a quorum, so the window's end lets it resume.
    let a = cluster.start(1, Some(store)).await;
    eventually("A to resume holding", || a.host.started()).await;
    a.node.agent(&agent).flush().await.expect("A writes again");
    a.node.shutdown().await;
}

mod feed_recovery {
    use std::sync::{Arc, PoisonError};

    use core_node::FeedEntry;
    use core_proto::{AgentId, ConversationId};
    use core_store::{FeedRow, MemoryStore, Store};

    use super::{Cluster, FakeHost, Gate, TestNode, create_on, eventually, fixture};

    fn turn(agent: &AgentId, number: u64) -> FeedEntry {
        FeedEntry {
            conversation_id: ConversationId::new(format!("default:{}", agent.as_str())),
            turn: format!("turn-{number}"),
            kind: "turn_closed".into(),
            entry: format!(r#"{{"type":"turn_closed","turn":"turn-{number}"}}"#).into_bytes(),
            replaces_feed_seq: None,
        }
    }

    fn rows(node: &TestNode, conversation: &ConversationId) -> Vec<FeedRow> {
        node.store
            .read(|txn| txn.feed_rows(conversation, None, 10))
            .expect("feed journal")
    }

    // Reproduce the durable state after a blob commit but before the log notification:
    // the signed feed entry is intact and only its derived journal row is missing.
    async fn interrupted_index(
        cluster: &Cluster,
        checkpoint: bool,
    ) -> (AgentId, Arc<MemoryStore>, FeedRow) {
        let a = cluster.start(1, None).await;
        let agent = create_on(&a, &fixture()).await;
        let first = turn(&agent, 1);
        let conversation = first.conversation_id.clone();
        let writer = a.node.agent(&agent);
        assert_eq!(writer.append_feed(first).await.expect("first"), 1);
        if checkpoint {
            writer
                .checkpoint()
                .await
                .expect("checkpoint with feed head");
        }
        let mut original = rows(&a, &conversation);
        assert_eq!(original.len(), 1);
        let store = Arc::clone(&a.store);
        a.node.shutdown().await;
        assert!(
            store
                .write(|txn| txn.delete_feed_row(&conversation, 1))
                .expect("drop index")
        );
        assert_eq!(
            store
                .read(|txn| txn.feed_head(&conversation))
                .expect("head"),
            None
        );
        (agent, store, original.pop().expect("one row"))
    }

    async fn append_next(node: &TestNode, agent: &AgentId, conversation: &ConversationId) {
        eventually("writer active", || {
            node.node.gate(agent).ok() == Some(Gate::Active)
        })
        .await;
        let writer = node.node.agent(agent);
        let mut next = turn(agent, 2);
        next.conversation_id = conversation.clone();
        assert_eq!(writer.append_feed(next).await.expect("second"), 2);
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_signed_gap_from_an_older_writer_keeps_its_high_water_without_fabricating_an_entry() {
        use core_log::{AgentLog, Payload, StructuralJudge};

        let temp = tempfile::tempdir().expect("tempdir");
        let cluster = Cluster::new(temp.path(), None);
        let (agent, store, first) = interrupted_index(&cluster, false).await;
        let log = AgentLog::for_agent(&agent, &StructuralJudge);
        // The old allocator counted a row from the losing branch and signed 3.
        let third = turn(&agent, 3);
        let payload = Payload::FeedAppend {
            conversation_id: first.conversation_id.clone(),
            feed_seq: 3,
            turn: third.turn,
            entry_kind: third.kind,
            entry: third.entry,
            replaces_feed_seq: None,
        };
        store
            .write(|txn| log.append(txn, &super::key(1), &payload, 1_764_300_000_000))
            .expect("previously signed sequence");
        let a = cluster.start(1, Some(store)).await;
        eventually("writer restored from signed history", || {
            a.node.gate(&agent).ok() == Some(Gate::Active)
        })
        .await;
        let writer = a.node.agent(&agent);
        assert_eq!(writer.append_feed(turn(&agent, 4)).await.expect("next"), 4);
        let journal = rows(&a, &first.conversation_id);
        assert_eq!(journal[0], first);
        assert_eq!(
            journal.iter().map(|row| row.feed_seq).collect::<Vec<_>>(),
            vec![1, 3, 4]
        );
        a.node.shutdown().await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_missing_index_row_is_repaired_before_the_holder_starts() {
        let temp = tempfile::tempdir().expect("tempdir");
        let cluster = Cluster::new(temp.path(), None);
        let (agent, store, original) = interrupted_index(&cluster, false).await;
        let host = Arc::new(FakeHost {
            release_success: Some(tokio::sync::Notify::new()),
            ..FakeHost::default()
        });
        let a = cluster.start_with_host(1, Some(store), host).await;
        eventually("before the host returns from start", || {
            a.host
                .calls
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .iter()
                .any(|call| call == "attaching")
        })
        .await;
        assert_eq!(
            rows(&a, &original.conversation_id).as_slice(),
            std::slice::from_ref(&original)
        );
        assert!(!a.host.started());
        a.host
            .release_success
            .as_ref()
            .expect("blocked start")
            .notify_one();
        append_next(&a, &agent, &original.conversation_id).await;
        let journal = rows(&a, &original.conversation_id);
        assert_eq!(journal.len(), 2);
        assert_eq!(journal[0], original);
        assert_eq!(journal[1].feed_seq, 2);
        assert_ne!(journal[1].entry_hash, original.entry_hash);
        a.node.shutdown().await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_checkpoint_preserves_the_head_after_retention_removes_the_last_feed_payload() {
        let temp = tempfile::tempdir().expect("tempdir");
        let cluster = Cluster::new(temp.path(), None);
        let (agent, store, original) = interrupted_index(&cluster, true).await;
        store
            .write(|txn| txn.prune_payload(&original.entry_hash))
            .expect("retention");

        let a = cluster.start(1, Some(store)).await;
        append_next(&a, &agent, &original.conversation_id).await;
        let journal = rows(&a, &original.conversation_id);
        assert_eq!(journal.len(), 1, "no invented payload");
        assert_eq!(journal[0].feed_seq, 2);
        a.node.shutdown().await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_retained_mapping_preserves_a_named_conversations_first_pruned_turn() {
        use core_log::prune::{FeedRetention, prune};
        use core_log::{AgentLog, StructuralJudge};

        let temp = tempfile::tempdir().expect("tempdir");
        let cluster = Cluster::new(temp.path(), None);
        let a = cluster.start(1, None).await;
        let agent = create_on(&a, &fixture()).await;
        let mut first = turn(&agent, 1);
        first.conversation_id = ConversationId::new("conv-first-named");
        let conversation = first.conversation_id.clone();
        let writer = a.node.agent(&agent);
        assert_eq!(writer.append_feed(first).await.expect("first"), 1);
        let original = rows(&a, &conversation);
        let store = Arc::clone(&a.store);
        a.node.shutdown().await;

        // The real retention pass drops the oversized closed turn but keeps its row.
        let log = AgentLog::for_agent(&agent, &StructuralJudge);
        let retention = FeedRetention {
            max_bytes: 1,
            ..FeedRetention::default()
        };
        let pruned = store
            .write(|txn| prune(&log, txn, retention))
            .expect("prune");
        assert!(pruned.contains(&original[0].entry_hash));
        let a = cluster.start(1, Some(store)).await;
        append_next(&a, &agent, &conversation).await;
        let journal = rows(&a, &conversation);
        assert_eq!(journal.len(), 2);
        assert_eq!(journal[0], original[0]);
        assert_eq!(journal[1].feed_seq, 2);
        a.node.shutdown().await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_reclassified_tail_releases_only_its_own_feed_rows() {
        let temp = tempfile::tempdir().expect("tempdir");
        let cluster = Cluster::new(temp.path(), None);
        let a = cluster.start(1, None).await;
        let agent = create_on(&a, &fixture()).await;
        let writer = a.node.agent(&agent);
        let first = turn(&agent, 1);
        let conversation = first.conversation_id.clone();
        assert_eq!(writer.append_feed(first).await.expect("first"), 1);
        let fork = super::record(&a, &agent).expect("shared prefix");
        assert_eq!(writer.append_feed(turn(&agent, 2)).await.expect("tail"), 2);
        let original = rows(&a, &conversation);

        // The losing branch also wrote another key. Its slot now points to
        // a real entry of a different agent log and must survive the repair.
        let other = AgentId::new("another-agent");
        a.node.create_agent(&other).await.expect("other agent");
        let foreign = turn(&other, 1);
        let shared = foreign.conversation_id.clone();
        assert_eq!(
            writer.append_feed(foreign.clone()).await.expect("tail row"),
            1
        );
        assert!(
            a.store
                .write(|txn| txn.delete_feed_row(&shared, 1))
                .expect("drop old index")
        );
        let other_writer = a.node.agent(&other);
        assert_eq!(
            other_writer
                .append_feed(foreign)
                .await
                .expect("foreign row"),
            1
        );
        let protected = rows(&a, &shared);
        let store = Arc::clone(&a.store);
        a.node.shutdown().await;

        // Retention preceded failover. The losing row is still indexed but now only
        // its signed header can identify it. C will remain a replica throughout.
        store
            .write(|txn| txn.prune_payload(&original[1].entry_hash))
            .expect("prune the previously active tail");
        let replica = Arc::new(store.backup());

        // B's real claim makes both later A entries divergent, leaving the old index intact.
        super::probe_peer::NewHolder::claim(&cluster, &agent, &store, &fork);
        assert_eq!(
            store
                .read(|txn| txn.feed_head(&conversation))
                .expect("stale head"),
            Some(2)
        );
        let b = cluster.start(2, Some(store)).await;
        append_next(&b, &agent, &conversation).await;
        let repaired = rows(&b, &conversation);
        assert_eq!(repaired.len(), 2);
        assert_eq!(repaired[0], original[0]);
        assert_ne!(repaired[1].entry_hash, original[1].entry_hash);
        assert_eq!(rows(&b, &shared), protected);
        assert!(
            b.node
                .agent(&agent)
                .append_feed(turn(&other, 2))
                .await
                .is_err()
        );
        assert_eq!(rows(&b, &shared), protected);
        let c = cluster.start(3, Some(replica)).await;
        super::connect(&c, &b).await;
        eventually("replica to replace its losing feed row", || {
            rows(&c, &conversation) == repaired
        })
        .await;
        assert!(!c.host.started());
        assert_eq!(rows(&c, &shared), protected);
        c.node.shutdown().await;
        b.node.shutdown().await;
    }
}

async fn assert_still_probing(node: &TestNode, agent: &AgentId, old: &PlacementRecord) {
    assert!(matches!(
        node.node.agent(agent).flush().await,
        Err(NodeError::Refused(_))
    ));
    assert!(!node.host.started(), "the former writer must not start");
    assert_eq!(record(node, agent).as_ref(), Some(old), "no new checkpoint");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_returning_holder_waits_for_the_advertised_higher_epoch() {
    let temp = tempfile::tempdir().expect("tempdir");
    let mut cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let old = record(&a, &agent).expect("A holds");
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;
    let peer = probe_peer::NewHolder::claim(&cluster, &agent, &store.backup(), &old);

    // Give the first link time to arrive before the no-answer policy can apply.
    cluster.startup_probe = Duration::from_secs(1);
    let a = cluster.start(1, Some(store)).await;
    assert_still_probing(&a, &agent, &old).await;
    let mut link = peer.handshake(&cluster).await;
    // A replied to B's differing digest, but has no inventory to consult yet.
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert_still_probing(&a, &agent, &old).await;

    peer.advertise(&mut link).await;
    // A has asked for the new epoch. Outwait the no-answer window with
    // resume_alone enabled: a pending higher epoch is not silence.
    tokio::time::sleep(cluster.startup_probe + Duration::from_millis(300)).await;
    assert_still_probing(&a, &agent, &old).await;
    peer.deliver(&mut link).await;
    assert_eq!(record(&a, &agent), Some(peer.placement));
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::NotHolder);
    assert!(a.node.agent(&agent).flush().await.is_err());
    drop(link);
    a.node.shutdown().await;
    assert!(!a.host.started(), "no transient restart before fencing");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_equal_digest_resumes_the_holder_without_any_incoming_entries() {
    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(BTreeMap::from([(9, Cbor::Bool(false))]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;
    let b = cluster.start(2, Some(Arc::new(store.backup()))).await;
    let a = cluster.start(1, Some(store)).await;
    assert_eq!(tip(&a, &agent), tip(&b, &agent));
    assert!(a.node.agent(&agent).flush().await.is_err());
    connect(&b, &a).await;
    eventually("A to resume on equal logs", || a.host.started()).await;
    a.node.agent(&agent).flush().await.expect("A holds again");
    assert!(!b.host.started());
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn with_a_quorum_a_restarted_holder_waits_for_a_majority_of_voters() {
    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(BTreeMap::from([(5, quorum_of_three())]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;

    let a = cluster.start(1, Some(store)).await;
    // Well past the probe window with no voter heard: no resume alone under a quorum.
    tokio::time::sleep(Duration::from_millis(1_500)).await;
    assert!(
        !a.host.started(),
        "no majority answered, so A must not resume"
    );
    assert!(!a.node.gate(&agent).expect("gate during probe").accepts());
    assert!(
        a.node.agent(&agent).flush().await.is_err(),
        "A must not write before its probe passes"
    );

    // B dials A: with A itself, two of three voters answered.
    let b = cluster.start(2, None).await;
    connect(&b, &a).await;
    eventually("A to resume once a majority answered", || a.host.started()).await;
    a.node.agent(&agent).flush().await.expect("A writes again");
    eventually("B to replicate A's line", || {
        tip(&b, &agent).is_some() && tip(&b, &agent) == tip(&a, &agent)
    })
    .await;

    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// Writes A's seal to `(2, B)` over its checkpoint straight into A's store (as the source would
/// have just before crashing) and the same signed seal into B's store (B received it, then
/// crashed before its open). Returns the seal.
fn seal_in_both(
    view: &MembershipView,
    agent: &AgentId,
    a_store: &MemoryStore,
    b_store: &MemoryStore,
) -> Pos {
    let log_id = core_log::hashes::log_id(agent);
    let judge = MembershipJudge::new(view, Some(agent));
    let log = AgentLog::new(log_id, &judge);
    let (seal, bytes) = a_store
        .write(|txn| {
            let record = PlacementRecord::derive(&log, &*txn)?.expect("a record");
            assert_eq!(record.state, PlacementState::Active);
            let entry = log.seal(
                txn,
                &key(1),
                Some(Epoch {
                    n: record.max_n_seen + 1,
                    claimant: id(2),
                }),
                record.tip,
                1_764_300_000_000,
            )?;
            let stored = txn.entry(&entry.hash())?.expect("stored seal");
            let bytes = txn.blob(&stored.payload_hash)?.expect("seal payload");
            Ok::<_, NodeError>((entry, bytes))
        })
        .expect("seal");
    b_store
        .write(|txn| {
            log.receive(txn, &seal, &Incoming::Inline(bytes))?;
            log.evaluate(txn)?;
            Ok::<_, NodeError>(())
        })
        .expect("receive the seal");
    Pos {
        seq: seal.header().seq,
        hash: seal.hash(),
    }
}

struct SealedMove {
    agent: AgentId,
    source: Arc<MemoryStore>,
    target: Arc<MemoryStore>,
    seal: Pos,
}

async fn crash_after_seal(cluster: &Cluster) -> SealedMove {
    let a = cluster.start(1, None).await;
    let b = cluster.start(2, None).await;
    let agent = create_on(&a, &fixture()).await;
    replicate_and_seal(cluster, a, b, agent).await
}

async fn replicate_and_seal(
    cluster: &Cluster,
    a: TestNode,
    b: TestNode,
    agent: AgentId,
) -> SealedMove {
    connect(&a, &b).await;
    eventually("B to replicate A's line", || {
        tip(&b, &agent).is_some() && tip(&b, &agent) == tip(&a, &agent)
    })
    .await;
    let (a_store, b_store) = (Arc::clone(&a.store), Arc::clone(&b.store));
    // The in-process carrier owns the protocol registrations. A restarted peer
    // must not dial a handler left behind by either crashed runtime.
    cluster.network.stop(&a.node.id());
    cluster.network.stop(&b.node.id());
    a.node.shutdown().await;
    b.node.shutdown().await;

    // Both crashed with the seal written and received, and no open yet.
    let view = view(cluster.constellation, &cluster.ops);
    let seal = seal_in_both(&view, &agent, &a_store, &b_store);
    SealedMove {
        agent,
        source: a_store,
        target: b_store,
        seal,
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_move_interrupted_after_the_seal_finishes_when_both_nodes_restart() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let SealedMove {
        agent,
        source: a_store,
        target: b_store,
        seal,
    } = crash_after_seal(&cluster).await;
    let sealed: SignedEntry = a_store
        .read(|txn| txn.entry(&seal.hash))
        .expect("read")
        .and_then(|e| SignedEntry::from_stored(&e).ok())
        .expect("seal entry");
    assert_eq!(sealed.header().seq, seal.seq);

    // The source restarts sealed: it resends commit and never holds again. The target restarts
    // with the seal naming it: after its probe it writes the open and takes over.
    let a = cluster.start(1, Some(a_store)).await;
    let b = cluster.start(2, Some(b_store)).await;
    connect(&a, &b).await;
    connect(&b, &a).await;
    eventually("B to open its epoch and hold the agent", || {
        b.node.gate(&agent).ok() == Some(Gate::Active) && b.host.started()
    })
    .await;
    let opened = record(&b, &agent).expect("B's record");
    assert_eq!(
        opened.epoch,
        Epoch {
            n: 2,
            claimant: b.node.id()
        }
    );
    eventually("A to see B's open", || {
        a.node.gate(&agent).ok() == Some(Gate::NotHolder)
            && record(&a, &agent).is_some_and(|r| r.epoch == opened.epoch)
    })
    .await;
    assert!(!a.host.started(), "a sealed source never resumes holding");
    assert!(
        a.node.agent(&agent).flush().await.is_err(),
        "A may not write"
    );
    b.node.agent(&agent).flush().await.expect("B writes");

    a.node.shutdown().await;
    b.node.shutdown().await;
}

const PENDING: Namespace = Namespace::new("node.pending-install.v1");

fn pending_install(node: &TestNode, agent: &AgentId) -> Option<Vec<u8>> {
    let log_id = core_log::hashes::log_id(agent);
    node.store
        .read(|txn| txn.kv_get(PENDING, log_id.as_bytes()))
        .expect("read pending install")
}

async fn assert_install_blocked(node: &TestNode, agent: &AgentId) {
    eventually("target committed its open", || {
        record(node, agent).is_some_and(|r| r.may_append(&node.node.id()))
    })
    .await;
    // Serialized behind the attempted install. A failed install can neither admit turns nor export.
    assert!(node.node.agent(agent).flush().await.is_err());
    assert!(!node.host.started());
    assert!(!node.node.gate(agent).expect("pending gate").accepts());
    let open = tip(node, agent).expect("opening tip");
    assert_eq!(
        pending_install(node, agent).as_deref(),
        Some(open.hash.as_bytes().as_slice())
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_deleted_file_keeps_installation_pending_across_restarts() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let b = cluster.start(2, None).await;
    let agent = create_on(&a, &fixture()).await;
    let relative = expand("reflection-settings/{agent_b64}.json", agent.as_str());
    let stale = layout::to_native(&b.backend, &relative);
    let source = layout::to_native(&a.backend, &relative);
    let original = std::fs::read(&source).expect("initial settings");
    write_file(&b.backend, &relative, &original).expect("earlier local copy");
    std::fs::remove_file(&source).expect("source deletion");
    a.node
        .agent(&agent)
        .checkpoint()
        .await
        .expect("sign deletion");
    let SealedMove { agent, target, .. } = replicate_and_seal(&cluster, a, b, agent).await;

    let b = cluster.start(2, Some(Arc::clone(&target))).await;
    assert_install_blocked(&b, &agent).await;
    let open = tip(&b, &agent).expect("committed open");
    assert_eq!(std::fs::read(&stale).expect("preserved settings"), original);
    assert!(!b.backend.join("agents").exists());
    b.node.shutdown().await;

    // An existing open cannot tell us whether recovery has actually attempted installation.
    let staging = temp
        .path()
        .join("node2/data/staging")
        .join(hex::encode(core_log::hashes::log_id(&agent).as_bytes()));
    let marker = staging.join("previous-attempt.tmp");
    std::fs::write(&marker, b"old").expect("mark staged attempt");
    let b = cluster.start(2, Some(Arc::clone(&target))).await;
    eventually("restart rebuilt the pending stage", || {
        !marker.try_exists().expect("check stage marker")
    })
    .await;
    assert_install_blocked(&b, &agent).await;
    assert_eq!(tip(&b, &agent), Some(open));
    assert_eq!(std::fs::read(&stale).expect("still preserved"), original);
    assert!(!b.backend.join("agents").exists());
    b.node.shutdown().await;

    // The test operator moves the retired file outside the disposable backend.
    let saved = temp.path().join("saved-settings.json");
    std::fs::rename(&stale, &saved).expect("preserve the old copy");
    let b = cluster.start(2, Some(target)).await;
    eventually("resolved installation to serve", || {
        b.node.gate(&agent).ok() == Some(Gate::Active) && b.host.started()
    })
    .await;
    b.node.agent(&agent).flush().await.expect("holder flush");
    assert!(pending_install(&b, &agent).is_none());
    assert!(!stale.try_exists().expect("settings remain deleted"));
    assert_eq!(std::fs::read(saved).expect("operator copy"), original);
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_committed_open_retries_install_once_and_then_preserves_local_edits() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let SealedMove { agent, target, .. } = crash_after_seal(&cluster).await;
    // A file where a directory must go stops the real actor after the log commit.
    let blocker = temp.path().join("node2/backend/agents");
    std::fs::write(&blocker, b"keep").expect("block installation");
    let b = cluster.start(2, Some(Arc::clone(&target))).await;
    assert_install_blocked(&b, &agent).await;
    assert_eq!(std::fs::read(&blocker).expect("blocker intact"), b"keep");
    b.node.shutdown().await;
    std::fs::rename(&blocker, temp.path().join("saved-blocker")).expect("unblock test backend");

    let b = cluster.start(2, Some(Arc::clone(&target))).await;
    eventually("recovered installation to serve", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    assert!(b.host.started());
    assert!(pending_install(&b, &agent).is_none());
    let store = fixture();
    let record_path = layout::agent_record_path(agent.as_str());
    let installed = std::fs::read_to_string(layout::to_native(&b.backend, &record_path))
        .expect("agent restored");
    assert_eq!(installed, store.files[&record_path]);
    let memory = layout::to_native(&b.backend, &store.repo).join("x0-codeword.md");
    assert_eq!(
        std::fs::read_to_string(&memory).expect("memory restored"),
        "The codeword is HERON.\n"
    );
    b.node.shutdown().await;

    std::fs::write(&memory, b"edited between starts").expect("local write");
    let b = cluster.start(2, Some(target)).await;
    eventually("normal restart", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    assert_eq!(
        std::fs::read(&memory).expect("read local write"),
        b"edited between starts"
    );
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_move_with_a_missing_canonical_file_keeps_the_open_pending() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let SealedMove {
        agent,
        source,
        target,
        seal,
    } = crash_after_seal(&cluster).await;
    let log_id = core_log::hashes::log_id(&agent);
    let file = target
        .read(|txn| {
            let source_epoch = txn.entry(&seal.hash)?.expect("replicated seal").epoch;
            txn.segment_entries(&log_id, &source_epoch, 0, usize::MAX)
        })
        .expect("source segment")
        .into_iter()
        .find(|entry| entry.kind == core_log::payload::kind::FILE_PUT)
        .expect("replicated file");
    target
        .write(|txn| txn.set_payload_state(&file.entry_hash, PayloadState::Missing))
        .expect("withhold file");
    let b = cluster.start(2, Some(target)).await;
    assert_install_blocked(&b, &agent).await;
    assert!(!b.backend.join("agents").exists());
    let a = cluster.start(1, Some(source)).await;
    connect(&a, &b).await;
    connect(&b, &a).await;
    eventually(
        "the delayed file to allow installation without another restart",
        || b.node.gate(&agent).ok() == Some(Gate::Active) && b.host.started(),
    )
    .await;
    assert!(pending_install(&b, &agent).is_none());
    assert!(b.backend.join("agents").exists());
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_stale_install_intent_cannot_rewrite_a_live_backend() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let store = fixture();
    let agent = create_on(&a, &store).await;
    let memory = layout::to_native(&a.backend, &store.repo).join("x0-codeword.md");
    a.node.shutdown().await;
    std::fs::write(&memory, b"newer local bytes").expect("local edit");
    let log_id = core_log::hashes::log_id(&agent);
    a.store
        .write(|txn| txn.kv_put(PENDING, log_id.as_bytes(), &[7; 32]))
        .expect("stale intent");
    let a = cluster.start(1, Some(a.store)).await;
    // The no-quorum startup probe lasts 300 ms. Give a normal resume time to finish.
    tokio::time::sleep(Duration::from_millis(1_500)).await;
    assert!(!a.node.gate(&agent).expect("gate").accepts());
    assert!(!a.host.started());
    assert_eq!(pending_install(&a, &agent), Some(vec![7; 32]));
    assert_eq!(
        std::fs::read(&memory).expect("read local bytes"),
        b"newer local bytes"
    );
    a.node.shutdown().await;
}

#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_linked_destination_cannot_receive_the_pending_install() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let SealedMove { agent, target, .. } = crash_after_seal(&cluster).await;
    let outside = temp.path().join("other-backend");
    std::fs::create_dir(&outside).expect("other backend");
    std::os::unix::fs::symlink(&outside, temp.path().join("node2/backend/agents")).expect("link");
    let b = cluster.start(2, Some(target)).await;
    assert_install_blocked(&b, &agent).await;
    assert_eq!(
        std::fs::read_dir(&outside).expect("other backend").count(),
        0
    );
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_quorum_failover_claims_only_with_a_majority_of_votes() {
    let temp = tempfile::tempdir().expect("tempdir");
    // Automatic failover after 1 s, B the only candidate, a quorum of A, B and C.
    let policy = Cbor::Map(BTreeMap::from([
        (1, Cbor::Uint(1_000)),
        (2, Cbor::Uint(200)),
        (3, Cbor::Array(vec![Cbor::Bytes(id(2).as_bytes().to_vec())])),
        (5, quorum_of_three()),
    ]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let a = cluster.start(1, None).await;
    let b = cluster.start(2, None).await;
    let c = cluster.start(3, None).await;
    let agent = create_on(&a, &fixture()).await;
    for (from, to) in [(&a, &b), (&a, &c), (&b, &a), (&b, &c), (&c, &a), (&c, &b)] {
        connect(from, to).await;
    }
    eventually("B and C to replicate A's line", || {
        tip(&b, &agent).is_some()
            && tip(&b, &agent) == tip(&a, &agent)
            && tip(&c, &agent) == tip(&a, &agent)
    })
    .await;
    let parent = tip(&a, &agent).expect("tip");

    // B loses A and C: only its own vote, one of the two required. No claim.
    cluster.partition(1, 2);
    cluster.partition(2, 3);
    tokio::time::sleep(Duration::from_secs(3)).await;
    assert!(!b.host.started(), "one vote is not a certificate");
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    assert_eq!(
        record(&b, &agent).expect("record").epoch.claimant,
        a.node.id()
    );

    // B reaches C again and C loses A: C votes once it has not heard A for the window.
    cluster.heal(2, 3);
    cluster.partition(1, 3);
    eventually("B to claim with a certificate and hold", || {
        b.node.gate(&agent).ok() == Some(Gate::Active) && b.host.started()
    })
    .await;
    let claimed = record(&b, &agent).expect("record").epoch;
    assert!(pending_install(&b, &agent).is_none());
    assert_eq!(
        claimed,
        Epoch {
            n: 2,
            claimant: b.node.id()
        }
    );
    // C accepted B's open, so the certificate verified on C too, and C's promise names it.
    eventually("C to adopt B's epoch", || {
        record(&c, &agent).is_some_and(|r| r.epoch == claimed)
    })
    .await;
    let log_id = core_log::hashes::log_id(&agent);
    let promise = c
        .store
        .read(|txn| txn.vote_promise(&log_id))
        .expect("read")
        .expect("C promised");
    assert_eq!(promise.epoch, claimed);
    assert_eq!(
        (promise.parent_seq, promise.parent_hash),
        (parent.seq, parent.hash)
    );

    a.node.shutdown().await;
    b.node.shutdown().await;
    c.node.shutdown().await;
}

/// A cluster of A and B on hosts that cannot see their runtimes: automatic failover after 1 s with
/// B the only candidate, and `runtime_mismatch_failover` set as given. A creates the agent and B
/// replicates it; then B loses A.
async fn unknown_runtimes_lose_their_holder(
    root: &Path,
    allow_mismatch: bool,
) -> (TestNode, TestNode, AgentId) {
    let policy = Cbor::Map(BTreeMap::from([
        (1, Cbor::Uint(1_000)),
        (2, Cbor::Uint(200)),
        (3, Cbor::Array(vec![Cbor::Bytes(id(2).as_bytes().to_vec())])),
        (10, Cbor::Bool(allow_mismatch)),
    ]));
    let cluster = Cluster::new(root, Some(policy)).with_unknown_runtimes();
    let a = cluster.start(1, None).await;
    let b = cluster.start(2, None).await;
    assert_eq!(a.node.runtime_parity(), "letta-code@unknown+lcp:unknown");
    assert_eq!(a.node.runtime_parity(), b.node.runtime_parity());
    let agent = create_on(&a, &fixture()).await;
    connect(&a, &b).await;
    connect(&b, &a).await;
    eventually("B to replicate A's line", || {
        tip(&b, &agent).is_some() && tip(&b, &agent) == tip(&a, &agent)
    })
    .await;
    cluster.partition(1, 2);
    (a, b, agent)
}

/// I6 (placement-v1 P-31a, P-42): a checkpoint written by a runtime nobody could see does not
/// match a node whose runtime is unknown too, even though the two parity strings are equal, so B
/// never claims A's agent by failover. The same cluster with `runtime_mismatch_failover` set does
/// claim, so nothing else held B back.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_unknown_runtime_parity_does_not_match_for_failover() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent) =
        unknown_runtimes_lose_their_holder(&temp.path().join("strict"), false).await;
    tokio::time::sleep(Duration::from_secs(3)).await;
    assert!(!b.host.started(), "an unknown runtime is not a match");
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    assert_eq!(
        record(&b, &agent).expect("record").epoch.claimant,
        a.node.id()
    );
    a.node.shutdown().await;
    b.node.shutdown().await;

    let (a, b, agent) =
        unknown_runtimes_lose_their_holder(&temp.path().join("allowed"), true).await;
    eventually("B to claim by failover and hold", || {
        b.node.gate(&agent).ok() == Some(Gate::Active) && b.host.started()
    })
    .await;
    assert_eq!(
        record(&b, &agent).expect("record").epoch.claimant,
        b.node.id()
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn replay_is_available_before_a_restarting_holder_can_write() {
    use core_log::teleport::{Record, Replay};
    use core_proto::ConversationId;

    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(BTreeMap::from([(5, quorum_of_three())]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let first = cluster.start(1, None).await;
    let agent = create_on(&first, &fixture()).await;
    let store = Arc::clone(&first.store);
    first.node.shutdown().await;

    // The last durable write before the crash was the H-2 reply. Whitespace is significant
    // here because a later reader must return the original bytes, not a reconstructed reply.
    let conversation = ConversationId::new("conv-test");
    let mut ready = serde_json::json!({
        "type": "teleport_ready", "teleport_id": "attempt",
        "runtime": {"agent_id": agent.as_str(), "conversation_id": conversation.as_str()},
        "success": false, "error": "verify_failed", "active_turn": false, "client_preferences": {}
    })
    .to_string();
    ready.push('\n');
    let aborted = Record {
        conversation_id: conversation.as_str().into(),
        teleport_id: "attempt".into(),
        ready,
        handoff: None,
    };
    let membership = view(cluster.constellation, &cluster.ops);
    let judge = MembershipJudge::new(&membership, Some(&agent));
    let log = AgentLog::for_agent(&agent, &judge);
    store
        .write(|txn| log.append_teleport(txn, &key(1), &aborted, 1_764_300_000_000))
        .expect("signed abort");

    // No other voters are connected. Replay must neither wait for them nor wake the host.
    let restarted = cluster.start(1, Some(store)).await;
    let node = &restarted.node;
    let prior = tip(&restarted, &agent).expect("tip");
    let result = node
        .teleport_replay(&agent, &conversation, "attempt")
        .expect("read");
    let Some(Replay::Settled(found)) = result else {
        panic!("lost the abort at restart")
    };
    assert_eq!(found.ready, aborted.ready);
    assert!(found.handoff.is_none());
    assert!(
        node.teleport_replay(&agent, &conversation, "fresh")
            .expect("unseen")
            .is_none()
    );
    assert!(
        node.teleport_replay(&agent, &ConversationId::new("other"), "attempt")
            .expect("other")
            .is_none()
    );
    assert!(matches!(
        node.teleport_replay(&agent, &conversation, " "),
        Err(NodeError::Refused(_))
    ));
    assert_eq!(tip(&restarted, &agent), Some(prior));
    assert!(!restarted.host.started());
    restarted.node.shutdown().await;
}

async fn next_placement_snapshot(
    views: &mut core_node::LocalPlacementSubscription<MemoryStore>,
    label: &str,
) -> Vec<core_node::LocalPlacement> {
    views.next().await.expect("open stream").expect(label)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_fences_restarted_sealed_source() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let SealedMove {
        agent,
        source,
        target,
        ..
    } = crash_after_seal(&cluster).await;
    let a = cluster.start(1, Some(source)).await;
    let b = cluster.start(2, Some(target)).await;
    let mut source_views = a.node.subscribe_local_placements().expect("source stream");
    let mut target_views = b.node.subscribe_local_placements().expect("target stream");
    let first = next_placement_snapshot(&mut source_views, "source snapshot").await;
    assert_eq!(first.len(), 1);
    assert_eq!(first[0].gate, Some(Gate::NotHolder));
    let first = next_placement_snapshot(&mut target_views, "target snapshot").await;
    assert_eq!(first.len(), 1);
    // Subscription can start before, during or after the target's startup probe.
    let target_ready = |row: &core_node::LocalPlacement| {
        if row.gate == Some(Gate::Active) {
            assert_eq!(
                row.record.as_ref().and_then(PlacementRecord::holder),
                Some(b.node.id())
            );
            return !row.recovering;
        }
        assert!(matches!(row.gate, Some(Gate::NotHolder | Gate::Moving)));
        false
    };
    let mut ready = target_ready(&first[0]);
    connect(&a, &b).await;
    connect(&b, &a).await;
    tokio::time::timeout(Duration::from_secs(20), async {
        while !ready {
            let rows = next_placement_snapshot(&mut target_views, "snapshot").await;
            ready = rows.iter().any(target_ready);
        }
        loop {
            let rows = next_placement_snapshot(&mut source_views, "snapshot").await;
            assert!(rows.iter().all(|row| row.gate != Some(Gate::Active)));
            if rows.iter().any(|row| {
                row.record
                    .as_ref()
                    .is_some_and(|record| record.agent_id == agent && record.epoch.n == 2)
            }) {
                break;
            }
        }
    })
    .await
    .expect("target resumes and source observes the open");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_keeps_the_revoked_log_without_a_holder() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let node = cluster.start(2, None).await;
    let _agent = create_on(&node, &fixture()).await;
    let mut views = node.node.subscribe_local_placements().expect("stream");
    let first = views.next().await.expect("open stream").expect("snapshot");
    assert_eq!(first.len(), 1);
    assert_eq!(first[0].gate, Some(Gate::Active));
    let removal = op(
        OpPayload::Revoke {
            subject: id(2),
            reason: None,
        },
        BTreeSet::from([cluster.ops.last().expect("head").id()]),
        Some(cluster.constellation),
        4,
    );
    assert!(
        node.node
            .add_membership_ops(vec![removal])
            .await
            .expect("revoke")
    );
    let rows = tokio::time::timeout(Duration::from_secs(5), views.next())
        .await
        .expect("wake")
        .expect("open stream")
        .expect("snapshot");
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].log_id, first[0].log_id);
    assert!(rows[0].record.is_none());
    assert_eq!(rows[0].gate, None);
    node.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_includes_uncatalogued_agent_logs() {
    use core_log::payload::{EpochOpen, Reason};

    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let store = Arc::new(MemoryStore::new());
    let view = view(cluster.constellation, &cluster.ops);
    let judge = MembershipJudge::new(&view, None);
    let agents = BTreeSet::from([
        "agent-no-catalog-a",
        "agent-no-catalog-b",
        "agent-no-catalog-c",
    ]);
    for name in &agents {
        let agent = AgentId::new(*name);
        let log = AgentLog::new(core_log::hashes::log_id(&agent), &judge);
        let open = EpochOpen {
            agent_id: Some(agent),
            reason: Reason::Genesis,
            prior_epoch: None,
            votes: Vec::new(),
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: Vec::new(),
        };
        store
            .write(|txn| log.genesis(txn, &key(1), open, 1_764_300_000_000))
            .expect("genesis");
    }
    let node = cluster.start(2, Some(store)).await;
    assert!(
        node.node
            .held_agents()
            .await
            .expect("catalog holdings")
            .is_empty()
    );
    let mut views = node.node.subscribe_local_placements().expect("stream");
    let rows = views.next().await.expect("open stream").expect("snapshot");
    let names = rows
        .iter()
        .map(|row| {
            let record = row.record.as_ref().expect("valid record");
            assert_eq!(record.holder(), Some(id(1)));
            assert_eq!(row.gate, Some(Gate::NotHolder));
            record.agent_id.as_str()
        })
        .collect::<BTreeSet<_>>();
    assert_eq!(names, agents);
    node.node.shutdown().await;
}
