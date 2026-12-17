//! Tests: the exported surface, driven from Rust exactly as a platform drives it: two nodes created,
//! started and connected, node.info and the membership view read, the membership stream, platform
//! events, placement and catalog reads, errors, and stop; then membership changed at runtime, an
//! agent created and moved between two nodes.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use crate::{
    AddMemberRequest, AgentRuntimeSpec, CoreError, CoreNode, GenesisRequest, HostError,
    InProcessNetwork, MemberPreset, MemberStatus, MembershipListener, MembershipView, NodeClass,
    NodeEvent, NodeEventListener, NodeOptions, PeerPresence, PlatformEvents, PlatformHooks,
    PresenceListener, QuiesceOutcome, RevokeRequest, RuntimeHost, RuntimeInfo, SignedMembershipOp,
    Transport, node_id_of_secret_key, sign_add_member_op, sign_genesis_op, sign_revoke,
};
use crate::{ModelProfileBinding, NodeBindings, WorkspacePathBinding};
use async_trait::async_trait;
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use core_store::BindingKey;

struct IdleHost;

#[async_trait]
impl RuntimeHost for IdleHost {
    /// A runtime whose version and patch set are both known, so moves between two such nodes pass
    /// the I6 parity check (an unknown part matches nothing).
    fn info(&self) -> RuntimeInfo {
        RuntimeInfo {
            letta_code_version: Some("0.34.70".into()),
            patch_ids: Some(vec!["lcp-memory-lf".into()]),
            ..RuntimeInfo::default()
        }
    }
    async fn start(&self, _: AgentRuntimeSpec) -> Result<String, HostError> {
        Err(HostError::NotRunning)
    }
    async fn stop(&self, _: String) -> Result<(), HostError> {
        Ok(())
    }
    async fn quiesce(&self, _: String, _: u64) -> Result<QuiesceOutcome, HostError> {
        Ok(QuiesceOutcome::Idle)
    }
    async fn checkpoint(&self, _: String) -> Result<(), HostError> {
        Ok(())
    }
    async fn abort_turn(&self, _: String) -> Result<(), HostError> {
        Ok(())
    }
    fn endpoint(&self) -> Option<String> {
        None
    }
}

/// A runtime host whose agents start at once (no letta-code behind it). They are idle unless a
/// turn is in flight ([`ReadyHost::begin_turn`]): then `quiesce` waits for it to finish, up to its
/// timeout.
#[derive(Default)]
struct ReadyHost {
    turn_in_flight: AtomicBool,
    turn_finished: tokio::sync::Notify,
}

impl ReadyHost {
    fn begin_turn(&self) {
        self.turn_in_flight.store(true, Ordering::SeqCst);
    }

    fn finish_turn(&self) {
        self.turn_in_flight.store(false, Ordering::SeqCst);
        self.turn_finished.notify_one();
    }
}

#[async_trait]
impl RuntimeHost for ReadyHost {
    fn info(&self) -> RuntimeInfo {
        IdleHost.info()
    }
    async fn start(&self, _: AgentRuntimeSpec) -> Result<String, HostError> {
        Ok("ws://127.0.0.1:0".into())
    }
    async fn stop(&self, _: String) -> Result<(), HostError> {
        Ok(())
    }
    async fn quiesce(&self, _: String, timeout_ms: u64) -> Result<QuiesceOutcome, HostError> {
        let timeout = Duration::from_millis(timeout_ms);
        if self.turn_in_flight.load(Ordering::SeqCst)
            && tokio::time::timeout(timeout, self.turn_finished.notified())
                .await
                .is_err()
        {
            return Ok(QuiesceOutcome::Busy);
        }
        Ok(QuiesceOutcome::Idle)
    }
    async fn checkpoint(&self, _: String) -> Result<(), HostError> {
        Ok(())
    }
    async fn abort_turn(&self, _: String) -> Result<(), HostError> {
        Ok(())
    }
    fn endpoint(&self) -> Option<String> {
        None
    }
}

/// Hands out a fixed key and keeps the events object the node attaches.
struct Hooks {
    secret: Vec<u8>,
    attached: Mutex<Option<Arc<PlatformEvents>>>,
}

impl Hooks {
    fn new(seed: u8) -> Arc<Self> {
        Arc::new(Self {
            secret: vec![seed; 32],
            attached: Mutex::new(None),
        })
    }

    fn events(&self) -> Option<Arc<PlatformEvents>> {
        self.attached
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }
}

#[async_trait]
impl PlatformHooks for Hooks {
    async fn node_secret_key(&self) -> Result<Vec<u8>, HostError> {
        Ok(self.secret.clone())
    }
    fn attach(&self, events: Arc<PlatformEvents>) {
        *self.attached.lock().unwrap_or_else(PoisonError::into_inner) = Some(events);
    }
    fn detach(&self) {
        self.attached
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take();
    }
}

struct Views(Mutex<Sender<MembershipView>>);

impl MembershipListener for Views {
    fn on_view(&self, view: MembershipView) {
        let _ = self
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .send(view);
    }
}

struct Events(Mutex<Sender<NodeEvent>>);

impl NodeEventListener for Events {
    fn on_event(&self, event: NodeEvent) {
        let _ = self
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .send(event);
    }
}

struct Presences(Mutex<Sender<Vec<PeerPresence>>>);

impl PresenceListener for Presences {
    fn on_presence(&self, peers: Vec<PeerPresence>) {
        let _ = self
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .send(peers);
    }
}

/// Node 1 founds the constellation and admits node 2 as a desktop node.
struct Constellation {
    id: String,
    genesis: Vec<u8>,
    add: Vec<u8>,
}

fn constellation() -> Constellation {
    let genesis = sign_genesis_op(
        vec![1; 32],
        GenesisRequest {
            node_name: Some("node-a".into()),
            label: Some("home".into()),
            catalog_root: vec![0; 16],
            ts_ms: 1,
        },
    )
    .expect("genesis");
    let add = sign_add_member_op(
        vec![1; 32],
        AddMemberRequest {
            constellation: genesis.op_id.clone(),
            parents: vec![genesis.op_id.clone()],
            subject: node_id_of_secret_key(vec![2; 32]).expect("id"),
            preset: MemberPreset::DesktopNode,
            name: Some("node-b".into()),
            ts_ms: 2,
        },
    )
    .expect("add");
    Constellation {
        id: genesis.op_id,
        genesis: genesis.envelope,
        add: add.envelope,
    }
}

fn options(dir: &std::path::Path, constellation: &str, ops: Vec<Vec<u8>>) -> NodeOptions {
    NodeOptions {
        backend_dir: dir.join("backend").to_string_lossy().into_owned(),
        data_dir: dir.join("data").to_string_lossy().into_owned(),
        class: NodeClass::Desktop,
        app_version: "1.0.0".into(),
        worker_threads: 2,
        constellation: constellation.to_owned(),
        membership_ops: ops,
        tick_ms: 200,
        watch_debounce_ms: 50,
        bindings: None,
    }
}

fn active_members(view: &MembershipView) -> usize {
    view.members
        .iter()
        .filter(|member| member.status == MemberStatus::Active)
        .count()
}

/// Waits for a view with `count` active members.
fn await_members(views: &Receiver<MembershipView>, count: usize) -> MembershipView {
    loop {
        let view = views
            .recv_timeout(Duration::from_secs(20))
            .expect("a membership view in time");
        if active_members(&view) == count {
            return view;
        }
    }
}

/// Node A holds genesis and the add of B; node B starts with genesis alone, so it is not yet a
/// member in its own view. Connecting B to A replicates the add to B.
async fn two_nodes_converge(transport: impl Fn() -> Transport) {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let hooks_a = Hooks::new(1);
    let hooks_b = Hooks::new(2);
    let origin = transport();
    let measured = matches!(origin, Transport::Iroh { .. });
    let a = CoreNode::new(
        options(
            &dir.path().join("a"),
            &constellation.id,
            vec![constellation.genesis.clone(), constellation.add.clone()],
        ),
        origin,
        Arc::new(IdleHost),
        Arc::clone(&hooks_a) as Arc<dyn PlatformHooks>,
    )
    .expect("node a");
    let b = CoreNode::new(
        options(
            &dir.path().join("b"),
            &constellation.id,
            vec![constellation.genesis.clone()],
        ),
        transport(),
        Arc::new(IdleHost),
        Arc::clone(&hooks_b) as Arc<dyn PlatformHooks>,
    )
    .expect("node b");
    assert!(matches!(a.info(), Err(CoreError::NotRunning)));

    let id_a = a.start().await.expect("start a");
    let id_b = b.start().await.expect("start b");
    assert_eq!(id_b, node_id_of_secret_key(vec![2; 32]).expect("id"));
    assert!(matches!(a.start().await, Err(CoreError::AlreadyRunning)));

    let info = a.info().expect("info");
    assert_eq!(info.endpoint_counters.is_some(), measured);
    assert_eq!(info.schema, 1);
    assert_eq!(info.letta_code_version, "0.34.70");
    assert_eq!(info.store_format.major, 1);
    assert!(info.capabilities.contains(&"store".to_owned()), "{info:?}");
    assert!(
        a.runtime_parity()
            .expect("parity")
            .starts_with("letta-code@0.34.70+lcp:")
    );
    assert_eq!(active_members(&a.membership().expect("view")), 2);
    assert_eq!(active_members(&b.membership().expect("view")), 1);

    let (sender, views) = channel();
    let stream = b
        .subscribe_membership(Arc::new(Views(Mutex::new(sender))))
        .expect("subscribe");
    assert_eq!(active_members(&await_members(&views, 1)), 1);

    b.connect(a.address().expect("address"))
        .await
        .expect("connect");
    let view = tokio::task::spawn_blocking(move || await_members(&views, 2))
        .await
        .expect("views");
    assert_eq!(view.constellation, constellation.id);
    assert_eq!(view.label.as_deref(), Some("home"));
    let a_row = view
        .members
        .iter()
        .find(|member| member.node_id == id_a)
        .expect("a listed");
    assert_eq!(a_row.name.as_deref(), Some("node-a"));
    assert!(a_row.capabilities.contains(&"admin.full".to_owned()));
    stream.cancel();
    stream.cancel();

    events_and_reads(&a, &hooks_a).await;
    if let Some(before) = &info.endpoint_counters {
        let after = a.info().expect("info").endpoint_counters.expect("counters");
        assert_eq!(before.node_id, id_a);
        assert_eq!(after.startup_id, before.startup_id);
        assert!(after.bytes_sent > before.bytes_sent);
    }

    a.stop().await.expect("stop a");
    b.stop().await.expect("stop b");
    assert!(hooks_a.events().is_none(), "stop detaches the platform");
    assert!(matches!(a.membership(), Err(CoreError::NotRunning)));
    assert!(matches!(a.info(), Err(CoreError::NotRunning)));
    a.stop().await.expect("a second stop does nothing");

    // A stopped node starts again on the same store.
    a.start().await.expect("restart");
    assert_eq!(active_members(&a.membership().expect("view")), 2);
    let restarted = a.info().expect("info after restart").endpoint_counters;
    assert_eq!(restarted.is_some(), measured);
    if let Some(after) = restarted {
        assert_eq!(after.node_id, id_a);
        assert_ne!(
            after.startup_id,
            info.endpoint_counters.expect("first bind").startup_id
        );
    }
    a.stop().await.expect("stop");
}

/// Platform events reach the node's stream; reads for an agent and a document the node does not
/// hold answer none and a refusal.
async fn events_and_reads(a: &CoreNode, hooks_a: &Hooks) {
    let (sender, events) = channel();
    let _events_stream = a
        .subscribe_node_events(Arc::new(Events(Mutex::new(sender))))
        .expect("events");
    let platform = hooks_a.events().expect("attached");
    platform.foreground_changed(false);
    platform.network_changed();
    assert_eq!(
        events.recv_timeout(Duration::from_secs(5)).expect("event"),
        NodeEvent::ForegroundChanged { foreground: false }
    );
    assert_eq!(
        events.recv_timeout(Duration::from_secs(5)).expect("event"),
        NodeEvent::NetworkChanged
    );

    // Reads for an agent and a document the node does not hold.
    assert_eq!(
        a.placement("agent-unknown".into())
            .await
            .expect("placement"),
        None
    );
    assert!(a.catalog_documents().await.is_ok());
    assert!(matches!(
        a.catalog_view_json("not a url".into()).await,
        Err(CoreError::InvalidArgument { .. })
    ));
}

/// Two in-process nodes: A, whose runtime host can hold a turn in flight, and B connected to it,
/// with one agent created on A and replicated to B.
struct MovePair {
    _dir: tempfile::TempDir,
    a: Arc<CoreNode>,
    b: Arc<CoreNode>,
    id_a: String,
    id_b: String,
    host_a: Arc<ReadyHost>,
}

async fn move_pair(agent: &str, target: Option<NodeBindings>) -> MovePair {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let host_a = Arc::new(ReadyHost::default());
    let node = |n: u8, host: Arc<ReadyHost>| {
        let mut opts = options(
            &dir.path().join(format!("node{n}")),
            &constellation.id,
            vec![constellation.genesis.clone(), constellation.add.clone()],
        );
        if n == 2 {
            opts.bindings.clone_from(&target);
        }
        CoreNode::new(
            opts,
            Transport::InProcess {
                network: Arc::clone(&network),
            },
            host,
            Hooks::new(n),
        )
        .expect("node")
    };
    let a = node(1, Arc::clone(&host_a));
    let b = node(2, Arc::new(ReadyHost::default()));
    let id_a = a.start().await.expect("start a");
    let id_b = b.start().await.expect("start b");
    b.connect(a.address().expect("address"))
        .await
        .expect("connect");
    if target.is_some() {
        let records = dir.path().join("node1/backend/agents");
        let file = format!("{}.json", URL_SAFE_NO_PAD.encode(agent));
        tokio::task::spawn_blocking(move || {
            std::fs::create_dir_all(&records).expect("agent records");
            std::fs::write(records.join(file), br#"{"model":"profile/default"}"#).expect("profile");
        })
        .await
        .expect("write fixture");
    }
    a.create_agent(agent.into()).await.expect("create");
    eventually("B to replicate the agent's log", || async {
        let source = a.placement(agent.into()).await.ok().flatten();
        let target = b.placement(agent.into()).await.ok().flatten();
        source
            .zip(target)
            .is_some_and(|(a, b)| a.tip_seq == b.tip_seq)
    })
    .await;
    MovePair {
        _dir: dir,
        a,
        b,
        id_a,
        id_b,
        host_a,
    }
}

fn default_profile() -> ModelProfileBinding {
    ModelProfileBinding {
        profile: "profile/default".into(),
        handle: "provider/model".into(),
    }
}

#[test]
fn workspace_and_hooks_bindings_are_local_and_distinct() {
    let bindings = NodeBindings {
        workspace_paths: vec![WorkspacePathBinding {
            id: "default".into(),
            path: "/workspace".into(),
        }],
        hooks_dir: Some("/hooks".into()),
        model_profiles: vec![default_profile()],
    };
    let table = bindings.to_core().expect("valid bindings");
    let expected = std::collections::BTreeMap::from([
        (
            BindingKey::ModelProfile("profile/default".into()),
            "provider/model".to_owned(),
        ),
        (
            BindingKey::WorkspacePath("default".into()),
            "/workspace".to_owned(),
        ),
        (BindingKey::HooksDir, "/hooks".to_owned()),
    ]);
    assert_eq!(table, expected);
    assert!(NodeBindings::default().to_core().expect("clear").is_empty());
}

#[test]
fn duplicate_profile_bindings_are_rejected() {
    let bindings = NodeBindings {
        model_profiles: vec![default_profile(), default_profile()],
        ..NodeBindings::default()
    };
    assert!(matches!(
        bindings.to_core(),
        Err(CoreError::InvalidArgument { .. })
    ));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn target_bindings_determine_prepare_and_report_the_missing_profile() {
    const AGENT: &str = "agent-profile";
    for bound in [false, true] {
        let bindings = NodeBindings {
            model_profiles: bound.then(default_profile).into_iter().collect(),
            ..NodeBindings::default()
        };
        let pair = move_pair(AGENT, Some(bindings)).await;
        let outcome = pair.a.move_agent(AGENT.into(), pair.id_b.clone()).await;
        if bound {
            let epoch = outcome.expect("the profile is bound on the target");
            wait_for_gate(&pair.b, AGENT, "active").await;
            let placement = pair
                .b
                .placement(AGENT.into())
                .await
                .expect("placement")
                .expect("held");
            assert_eq!(epoch, placement.epoch_n);
        } else {
            let Err(CoreError::MoveAborted { reason, detail }) = outcome else {
                panic!("expected a missing-profile refusal, got {outcome:?}");
            };
            assert_eq!(reason, "refused");
            assert_eq!(detail, ["profile/default"]);
            wait_for_gate(&pair.a, AGENT, "active").await;
        }
        pair.a.stop().await.expect("stop a");
        pair.b.stop().await.expect("stop b");
    }
}

/// Waits until `node`'s `placement()` for `agent` reports `gate`.
async fn wait_for_gate(node: &CoreNode, agent: &str, gate: &str) {
    eventually(&format!("the gate to read {gate}"), || async {
        node.placement(agent.into())
            .await
            .ok()
            .flatten()
            .is_some_and(|status| status.gate == gate)
    })
    .await;
}

/// node-v1 N-14a through the boundary: while the holder waits for a turn in flight before moving
/// an agent, `placement()` reports gate and state `moving` with the retry hint; once the turn ends
/// the move commits, the target holds the agent and the old holder reports `not_holder`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn placement_reports_moving_while_a_move_waits_for_the_turn() {
    const AGENT: &str = "agent-moving";
    let pair = move_pair(AGENT, None).await;
    pair.host_a.begin_turn();
    let source = Arc::clone(&pair.a);
    let target = pair.id_b.clone();
    let moved = tokio::spawn(async move { source.move_agent(AGENT.into(), target).await });
    wait_for_gate(&pair.a, AGENT, "moving").await;
    let status = pair
        .a
        .placement(AGENT.into())
        .await
        .expect("placement")
        .expect("placed");
    assert_eq!(status.state, "moving");
    assert_eq!(status.retry_after_ms, Some(2_000));
    assert_eq!(status.holder_node_id.as_deref(), Some(pair.id_a.as_str()));

    pair.host_a.finish_turn();
    moved.await.expect("join").expect("move");
    wait_for_gate(&pair.b, AGENT, "active").await;
    wait_for_gate(&pair.a, AGENT, "not_holder").await;
    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_in_process_nodes_connect_and_replicate_membership() {
    let network = InProcessNetwork::new();
    two_nodes_converge(|| Transport::InProcess {
        network: Arc::clone(&network),
    })
    .await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_iroh_nodes_on_loopback_connect_and_replicate_membership() {
    two_nodes_converge(|| Transport::Iroh {
        bind_addr: "127.0.0.1:0".into(),
        relays: Vec::new(),
    })
    .await;
}

/// The first presence view on `views` that `accept` takes.
fn await_presence(
    views: &Receiver<Vec<PeerPresence>>,
    accept: impl Fn(&[PeerPresence]) -> bool,
) -> Vec<PeerPresence> {
    loop {
        let view = views
            .recv_timeout(Duration::from_secs(20))
            .expect("a presence view in time");
        if accept(&view) {
            return view;
        }
    }
}

/// presence-v1: two members on one in-process network. Before they connect neither lists the
/// other; once A dials B both list each other online; when B stops, A's view flips B offline with
/// a last-seen time no earlier than when it came online, in one update per transition.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn presence_flips_online_on_connect_and_offline_when_the_peer_stops() {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let node = |name: &str, seed: u8| {
        CoreNode::new(
            options(
                &dir.path().join(name),
                &constellation.id,
                vec![constellation.genesis.clone(), constellation.add.clone()],
            ),
            Transport::InProcess {
                network: Arc::clone(&network),
            },
            Arc::new(IdleHost),
            Hooks::new(seed) as Arc<dyn PlatformHooks>,
        )
        .expect("node")
    };
    let a = node("a", 1);
    let b = node("b", 2);
    assert!(matches!(a.presence(), Err(CoreError::NotRunning)));
    let id_a = a.start().await.expect("start a");
    let id_b = b.start().await.expect("start b");
    assert!(a.presence().expect("presence").is_empty(), "no session yet");

    let (sender, views) = channel();
    let stream = a
        .subscribe_presence(Arc::new(Presences(Mutex::new(sender))))
        .expect("subscribe");
    assert!(await_presence(&views, |_| true).is_empty());

    a.connect(b.address().expect("address"))
        .await
        .expect("connect");
    let online = await_presence(&views, |view| !view.is_empty());
    assert_eq!(online.len(), 1, "{online:?}");
    assert_eq!(online[0].node_id, id_b);
    assert!(online[0].online);
    let came = online[0].last_seen_ms.expect("a time");
    let b_peer = id_a.clone();
    eventually("B lists A online", || {
        let view = b.presence().expect("presence");
        let expected = b_peer.clone();
        async move {
            view.iter()
                .any(|peer| peer.node_id == expected && peer.online)
        }
    })
    .await;

    b.stop().await.expect("stop b");
    let offline = tokio::task::spawn_blocking(move || {
        await_presence(&views, |view| view.iter().any(|peer| !peer.online))
    })
    .await
    .expect("views");
    assert_eq!(offline.len(), 1);
    assert_eq!(offline[0].node_id, id_b);
    assert!(offline[0].last_seen_ms.expect("a time") >= came);
    assert_eq!(a.presence().expect("presence"), offline);
    stream.cancel();
    a.stop().await.expect("stop a");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn joined_stop_releases_backend_while_stopped_core_handle_lives() {
    let membership = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let new_node = || {
        CoreNode::new(
            options(dir.path(), &membership.id, vec![membership.genesis.clone()]),
            Transport::InProcess {
                network: Arc::clone(&network),
            },
            Arc::new(IdleHost),
            Hooks::new(1),
        )
        .expect("construct node")
    };
    let first = new_node();
    let replacement = new_node();
    let id = first.start().await.expect("start first node");
    assert!(matches!(
        replacement.start().await,
        Err(CoreError::Refused { .. })
    ));
    first.stop().await.expect("joined stop");

    assert_eq!(replacement.start().await.expect("start replacement"), id);
    assert!(!first.is_running());
    replacement.stop().await.expect("stop replacement");
}

#[test]
fn bad_arguments_are_invalid_and_a_bad_key_fails_start() {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let host = || Arc::new(IdleHost) as Arc<dyn RuntimeHost>;
    let hooks = || Hooks::new(1) as Arc<dyn PlatformHooks>;
    let network = InProcessNetwork::new();
    let in_process = || Transport::InProcess {
        network: Arc::clone(&network),
    };
    let bad = CoreNode::new(
        options(dir.path(), "zz", Vec::new()),
        in_process(),
        host(),
        hooks(),
    );
    assert!(matches!(bad, Err(CoreError::InvalidArgument { .. })));
    let bad_op = CoreNode::new(
        options(dir.path(), &constellation.id, vec![vec![1, 2, 3]]),
        in_process(),
        host(),
        hooks(),
    );
    assert!(matches!(bad_op, Err(CoreError::InvalidArgument { .. })));
    let bad_bind = CoreNode::new(
        options(dir.path(), &constellation.id, Vec::new()),
        Transport::Iroh {
            bind_addr: "nowhere".into(),
            relays: Vec::new(),
        },
        host(),
        hooks(),
    );
    assert!(matches!(bad_bind, Err(CoreError::InvalidArgument { .. })));
    assert!(matches!(
        node_id_of_secret_key(vec![1; 31]),
        Err(CoreError::InvalidArgument { .. })
    ));

    let short_key = Arc::new(Hooks {
        secret: vec![1; 16],
        attached: Mutex::new(None),
    });
    let node = CoreNode::new(
        options(dir.path(), &constellation.id, vec![constellation.genesis]),
        in_process(),
        host(),
        short_key,
    )
    .expect("node");
    let runtime = tokio::runtime::Builder::new_current_thread()
        .build()
        .expect("runtime");
    assert!(matches!(
        runtime.block_on(node.start()),
        Err(CoreError::Platform { .. })
    ));
    assert!(!node.is_running());
}

#[test]
fn invalid_data_directory_is_reported_when_start_is_polled_from_a_foreign_executor() {
    use std::future::Future as _;
    use std::task::{Context, Poll, Waker};

    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let file = dir.path().join("not-a-directory");
    std::fs::write(&file, b"file").expect("write blocking file fixture");
    let mut options = options(dir.path(), &constellation.id, vec![constellation.genesis]);
    options.data_dir = file.to_string_lossy().into_owned();
    let node = CoreNode::new(
        options,
        Transport::InProcess {
            network: InProcessNetwork::new(),
        },
        Arc::new(IdleHost),
        Hooks::new(1),
    )
    .expect("node");

    // The first poll must be able to submit the disk work without an entered Tokio runtime.
    assert!(tokio::runtime::Handle::try_current().is_err());
    let mut start = std::pin::pin!(node.start());
    let result = match start.as_mut().poll(&mut Context::from_waker(Waker::noop())) {
        Poll::Ready(result) => result,
        Poll::Pending => tokio::runtime::Builder::new_current_thread()
            .build()
            .expect("executor to await the store worker")
            .block_on(start),
    };
    assert!(matches!(result, Err(CoreError::Store { detail }) if detail.starts_with("data dir:")));
    assert!(!node.is_running());
}

/// Polls `check` until it holds, for up to 20 s.
async fn eventually<F: std::future::Future<Output = bool>>(what: &str, check: impl Fn() -> F) {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(20);
    while !check().await {
        assert!(tokio::time::Instant::now() < deadline, "timed out: {what}");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}

/// Both nodes start with genesis alone. A connects to B; the admin (A's key) signs B's add over
/// A's current heads and hands it to A at runtime, and B learns it over `baken/member/1`. Then A
/// creates an agent, holds it, and moves it to B.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn runtime_membership_ops_replicate_and_an_agent_is_created_and_moved() {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let node = |name: &str, seed: u8| {
        CoreNode::new(
            options(
                &dir.path().join(name),
                &constellation.id,
                vec![constellation.genesis.clone()],
            ),
            Transport::InProcess {
                network: Arc::clone(&network),
            },
            Arc::new(ReadyHost::default()),
            Hooks::new(seed) as Arc<dyn PlatformHooks>,
        )
        .expect("node")
    };
    let a = node("a", 1);
    let b = node("b", 2);
    assert!(matches!(a.membership_heads(), Err(CoreError::NotRunning)));
    assert!(matches!(
        a.add_membership_ops(vec![constellation.add.clone()]).await,
        Err(CoreError::NotRunning)
    ));
    let id_a = a.start().await.expect("start a");
    let id_b = b.start().await.expect("start b");

    admit_at_runtime(&a, &b, &id_b, &constellation).await;
    create_and_move(&a, &b, &id_a, &id_b).await;

    a.stop().await.expect("stop a");
    b.stop().await.expect("stop b");
}

/// A connects to B; the admin signs B's add over A's heads, A takes it at runtime, B learns it.
async fn admit_at_runtime(a: &CoreNode, b: &CoreNode, id_b: &str, constellation: &Constellation) {
    let constellation_id = &constellation.id;
    // A holds genesis alone; its head is the constellation id.
    assert_eq!(
        a.membership_heads().expect("heads"),
        vec![constellation_id.clone()]
    );
    assert_eq!(
        a.membership_ops().expect("ops"),
        vec![SignedMembershipOp {
            op_id: constellation_id.clone(),
            envelope: constellation.genesis.clone(),
        }]
    );
    assert_eq!(active_members(&b.membership().expect("view")), 1);

    let (sender, views) = channel();
    let _stream = b
        .subscribe_membership(Arc::new(Views(Mutex::new(sender))))
        .expect("subscribe");
    a.connect(b.address().expect("address"))
        .await
        .expect("connect");

    // The admin signs B's add over A's current heads; A takes it at runtime.
    let add = sign_add_member_op(
        vec![1; 32],
        AddMemberRequest {
            constellation: constellation_id.clone(),
            parents: a.membership_heads().expect("heads"),
            subject: id_b.to_owned(),
            preset: MemberPreset::DesktopNode,
            name: Some("node-b".into()),
            ts_ms: 3,
        },
    )
    .expect("add");
    assert!(matches!(
        a.add_membership_ops(vec![vec![1, 2, 3]]).await,
        Err(CoreError::InvalidArgument { .. })
    ));
    assert!(
        a.add_membership_ops(vec![add.envelope.clone()])
            .await
            .expect("add ops")
    );
    assert!(
        !a.add_membership_ops(vec![add.envelope.clone()])
            .await
            .expect("again"),
        "an op already held is not new"
    );
    assert_eq!(
        a.membership_heads().expect("heads"),
        vec![add.op_id.clone()]
    );
    assert_eq!(active_members(&a.membership().expect("view")), 2);
    assert!(a.membership_ops().expect("ops").contains(&add));

    // B learns the add from A.
    tokio::task::spawn_blocking(move || await_members(&views, 2))
        .await
        .expect("views");
    assert!(b.membership_ops().expect("ops").contains(&add));
    assert_eq!(
        b.membership_heads().expect("heads"),
        vec![add.op_id.clone()]
    );
}

/// A creates an agent and holds it (of two creates at once, one is refused); B replicates its
/// log; A moves it to B.
async fn create_and_move(a: &CoreNode, b: &CoreNode, id_a: &str, id_b: &str) {
    // A creates the agent and holds it. Of two creates at once, the agent's actor takes one and
    // refuses the other.
    let agent = "agent-multinode".to_owned();
    let (first, second) =
        tokio::join!(a.create_agent(agent.clone()), a.create_agent(agent.clone()));
    let creates = [first, second];
    assert_eq!(
        creates.iter().filter(|create| create.is_ok()).count(),
        1,
        "{creates:?}"
    );
    assert!(
        creates
            .iter()
            .any(|create| matches!(create, Err(CoreError::Refused { .. }))),
        "{creates:?}"
    );
    let placed = a
        .placement(agent.clone())
        .await
        .expect("placement")
        .expect("placed");
    assert_eq!(placed.holder_node_id.as_deref(), Some(id_a));
    assert_eq!(placed.gate, "active");
    assert!(matches!(
        a.create_agent(agent.clone()).await,
        Err(CoreError::Refused { .. })
    ));

    // B replicates the log, then A moves the agent to B.
    eventually("B to replicate the agent's log", || async {
        b.placement(agent.clone()).await.ok().flatten().is_some()
    })
    .await;
    assert!(matches!(
        a.move_agent(agent.clone(), "zz".into()).await,
        Err(CoreError::InvalidArgument { .. })
    ));
    a.move_agent(agent.clone(), id_b.to_owned())
        .await
        .expect("move");
    eventually("B to hold the agent", || async {
        b.placement(agent.clone())
            .await
            .ok()
            .flatten()
            .is_some_and(|status| {
                status.gate == "active" && status.holder_node_id.as_deref() == Some(id_b)
            })
    })
    .await;
    eventually("A to see B's epoch", || async {
        a.placement(agent.clone())
            .await
            .ok()
            .flatten()
            .is_some_and(|status| status.gate == "not_holder")
    })
    .await;
    let moved = b
        .placement(agent.clone())
        .await
        .expect("placement")
        .expect("placed");
    assert_eq!(moved.epoch_n, 2);
    assert_eq!(moved.epoch_claimant, id_b);
}

/// Waits for a view in which `node` has `status`.
fn await_status(views: &Receiver<MembershipView>, node: &str, status: MemberStatus) {
    loop {
        let view = views
            .recv_timeout(Duration::from_secs(20))
            .expect("a membership view in time");
        if view
            .members
            .iter()
            .any(|member| member.node_id == node && member.status == status)
        {
            return;
        }
    }
}

/// B joins through the add A holds; then the admin signs B's revoke with `sign_revoke` over A's
/// heads and hands it to A at runtime. A tombstones B at once, and B learns its own revocation
/// over `baken/member/1`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_member_revoked_at_runtime_is_tombstoned_and_learns_it() {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let node = |name: &str, seed: u8, ops: Vec<Vec<u8>>| {
        CoreNode::new(
            options(&dir.path().join(name), &constellation.id, ops),
            Transport::InProcess {
                network: Arc::clone(&network),
            },
            Arc::new(IdleHost),
            Hooks::new(seed) as Arc<dyn PlatformHooks>,
        )
        .expect("node")
    };
    let a = node(
        "a",
        1,
        vec![constellation.genesis.clone(), constellation.add.clone()],
    );
    let b = node("b", 2, vec![constellation.genesis.clone()]);
    a.start().await.expect("start a");
    let id_b = b.start().await.expect("start b");
    let (sender, views) = channel();
    let _stream = b
        .subscribe_membership(Arc::new(Views(Mutex::new(sender))))
        .expect("subscribe");
    b.connect(a.address().expect("address"))
        .await
        .expect("connect");
    let joined = tokio::task::spawn_blocking(move || {
        await_members(&views, 2);
        views
    })
    .await
    .expect("views");

    let revoke = sign_revoke(
        vec![1; 32],
        RevokeRequest {
            constellation: constellation.id.clone(),
            parents: a.membership_heads().expect("heads"),
            subject: id_b.clone(),
            reason: Some("lost".into()),
            ts_ms: 3,
        },
    )
    .expect("revoke");
    assert!(
        a.add_membership_ops(vec![revoke.envelope.clone()])
            .await
            .expect("revoke taken")
    );
    let view = a.membership().expect("view");
    let row = view
        .members
        .iter()
        .find(|member| member.node_id == id_b)
        .expect("b listed");
    assert_eq!(row.status, MemberStatus::Revoked);
    assert!(row.capabilities.is_empty());

    let revoked = id_b.clone();
    tokio::task::spawn_blocking(move || await_status(&joined, &revoked, MemberStatus::Revoked))
        .await
        .expect("b learns its revocation");
    assert!(b.membership_ops().expect("ops").contains(&revoke));

    a.stop().await.expect("stop a");
    b.stop().await.expect("stop b");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn revoking_the_only_writer_never_makes_its_log_ungoverned() {
    const AGENT: &str = "agent-revoked";
    let home = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let node = CoreNode::new(
        options(dir.path(), &home.id, vec![home.genesis, home.add]),
        Transport::InProcess {
            network: InProcessNetwork::new(),
        },
        Arc::new(ReadyHost::default()),
        Hooks::new(2),
    )
    .expect("node");
    let subject = node.start().await.expect("start");
    assert!(
        node.placement(AGENT.into())
            .await
            .expect("no log")
            .is_none()
    );
    node.create_agent(AGENT.into()).await.expect("create");
    let held = node
        .placement(AGENT.into())
        .await
        .expect("lookup")
        .expect("held");
    assert_eq!(held.gate, "active");
    assert_eq!(held.holder_node_id.as_deref(), Some(subject.as_str()));

    let revoke = sign_revoke(
        vec![1; 32],
        RevokeRequest {
            constellation: home.id,
            parents: node.membership_heads().expect("heads"),
            subject,
            reason: None,
            ts_ms: 3,
        },
    )
    .expect("revoke");
    assert!(
        node.add_membership_ops(vec![revoke.envelope])
            .await
            .expect("apply revoke")
    );
    assert!(matches!(
        node.placement(AGENT.into()).await,
        Err(CoreError::Log { .. })
    ));
    assert!(
        node.placement("agent-absent".into())
            .await
            .expect("unrelated log")
            .is_none()
    );
    node.stop().await.expect("stop");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn read_only_members_cannot_publish_catalog_entries_or_append_feed() {
    let home = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let member = sign_add_member_op(
        vec![1; 32],
        AddMemberRequest {
            constellation: home.id.clone(),
            parents: vec![home.id.clone()],
            subject: node_id_of_secret_key(vec![2; 32]).expect("id"),
            preset: MemberPreset::ReadOnly,
            name: None,
            ts_ms: 2,
        },
    )
    .expect("read-only member");
    let reader = CoreNode::new(
        options(dir.path(), &home.id, vec![home.genesis, member.envelope]),
        Transport::InProcess {
            network: InProcessNetwork::new(),
        },
        Arc::new(ReadyHost::default()),
        Hooks::new(2),
    )
    .expect("node");
    reader.start().await.expect("start");
    assert!(matches!(
        reader
            .catalog_write_shell("key".into(), Some("true".into()))
            .await,
        Err(CoreError::Refused { .. })
    ));
    assert!(matches!(
        reader.append_feed("agent".into(), feed_request()).await,
        Err(CoreError::Refused { .. })
    ));
    reader.stop().await.expect("stop");
}

fn feed_request() -> crate::FeedAppendRequest {
    crate::FeedAppendRequest {
        conversation_id: "conv-feed".into(),
        turn: "turn-1".into(),
        kind: "turn_closed".into(),
        entry: br#"{"type":"turn_closed","turn":"turn-1"}"#.to_vec(),
        replaces_feed_seq: None,
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn feed_and_checkpoint_require_ownership_and_advance_the_log() {
    const AGENT: &str = "agent-feed";
    let pair = move_pair(AGENT, None).await;
    assert!(matches!(
        pair.b.append_feed(AGENT.into(), feed_request()).await,
        Err(CoreError::Refused { .. })
    ));
    assert!(matches!(
        pair.b.flush(AGENT.into()).await,
        Err(CoreError::Refused { .. })
    ));
    assert!(matches!(
        pair.b.checkpoint(AGENT.into()).await,
        Err(CoreError::Refused { .. })
    ));
    let before = pair.a.flush(AGENT.into()).await.expect("initial tip");
    let mut bad = feed_request();
    bad.entry = vec![0xff];
    assert!(matches!(
        pair.a.append_feed(AGENT.into(), bad).await,
        Err(CoreError::InvalidArgument { .. })
    ));
    let seq = pair
        .a
        .append_feed(AGENT.into(), feed_request())
        .await
        .expect("append");
    assert_eq!(seq, 1);
    let tip = pair.a.checkpoint(AGENT.into()).await.expect("checkpoint");
    assert!(tip.seq >= before.seq + 2);
    assert_eq!(tip.hash.len(), 64);
    assert_ne!(tip.hash, before.hash);
    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
    assert!(matches!(
        pair.a.flush(AGENT.into()).await,
        Err(CoreError::NotRunning)
    ));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn only_genesis_creates_the_shell_and_entries_round_trip_through_the_catalog() {
    let pair = move_pair("agent-shell", None).await;
    assert!(matches!(
        pair.b.catalog_create_shell().await,
        Err(CoreError::Refused { .. })
    ));
    let (first, retry) = tokio::join!(pair.a.catalog_create_shell(), pair.a.catalog_create_shell());
    let url = first.expect("create shell");
    assert_eq!(retry.expect("reuse shell"), url);
    let key = "ui_density".to_owned();
    assert!(
        pair.a
            .catalog_write_shell(key.clone(), Some("{".into()))
            .await
            .is_err()
    );
    let rev = pair
        .a
        .catalog_write_shell(key.clone(), Some("42".into()))
        .await
        .expect("set");
    let json = pair.a.catalog_view_json(url.clone()).await.expect("view");
    let view: serde_json::Value = serde_json::from_str(&json).expect("shell JSON");
    assert_eq!(view["entries"][key.as_str()]["valueJson"], "42");
    let deleted = pair
        .a
        .catalog_write_shell(key.clone(), None)
        .await
        .expect("remove");
    assert!(deleted > rev);
    let json = pair.a.catalog_view_json(url).await.expect("view");
    let view: serde_json::Value = serde_json::from_str(&json).expect("shell JSON");
    assert!(view["entries"].get(key.as_str()).is_none());
    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
}
