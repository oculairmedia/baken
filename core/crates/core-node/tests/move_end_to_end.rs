//! Two nodes in one process on the in-process carrier, one agent: genesis and export on node A, a
//! turn appended through a fake runtime host, replication to node B, a move to B, and B's rebuilt
//! store byte-identical to A's apart from the H1 node-local files. Then a turn on B replicates back.
//! The holder's gate reads `moving` while a move waits for a turn in flight.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::InProcessNetwork;
use core_carrier::{NodeAddr, VerifiedPeer};
use core_membership::{CatalogRoot, MembershipLog, Op, OpHeader, OpPayload, Preset, SignedOp};
use core_node::{
    AgentRuntime, AppServerEndpoint, FeedEntry, MoveOptions, Node, NodeConfig, NodeError, Quiesce,
    RuntimeError, RuntimeHost, RuntimeInfo,
};
use core_placement::Gate;
use core_projection::Gitoxide;
use core_projection::layout::{self, ConversationKey};
use core_projection::materialize::disk_manifest;
use core_projection::testing::{CommitSpec, FixtureStore, append_file, commit, expand};
use core_proto::crypto::NodeKey;
use core_proto::{AgentId, ConversationId, NodeId};
use core_store::{BindingKey, MemoryStore, Store};
use core_testkit::contract_path;
use serde_json::Value;

/// A runtime host that runs nothing: it records calls, and a "turn" writes letta-code's files the
/// way the App Server would (a transcript append, the conversation record, a memfs commit). While a
/// turn is in flight ([`FakeHost::begin_turn`]) `quiesce` waits for it to finish, up to its timeout.
#[derive(Default)]
struct FakeHost {
    late_write: Mutex<Option<PathBuf>>,
    calls: Mutex<Vec<String>>,
    specs: Mutex<Vec<AgentRuntime>>,
    // Simulates a new turn starting after quiesce but before checkpoint.
    checkpoint_busy: AtomicBool,
    busy_once: AtomicBool,
    quiesce_budgets: Mutex<Vec<Duration>>,
    turn_in_flight: AtomicBool,
    turn_finished: tokio::sync::Notify,
}

impl FakeHost {
    fn calls(&self) -> Vec<String> {
        self.calls
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    fn specs(&self) -> Vec<AgentRuntime> {
        self.specs
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    fn note(&self, call: String) {
        self.calls
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(call);
    }

    fn begin_turn(&self) {
        self.turn_in_flight.store(true, Ordering::SeqCst);
    }

    fn finish_turn(&self) {
        self.turn_in_flight.store(false, Ordering::SeqCst);
        self.turn_finished.notify_one();
    }

    fn turn(&self, backend: &Path, store: &FixtureStore, n: u32) {
        let dir = ConversationKey::Default {
            agent: store.agent.clone(),
        }
        .dir_name();
        let transcript = format!("conversations/{dir}/messages.jsonl");
        let line = format!(
            "{{\"type\":\"message\",\"id\":\"turn{n:04}\",\"message\":{{\"id\":\"ui-msg-t{n}\",\"role\":\"user\",\"content\":[{{\"type\":\"text\",\"text\":\"turn {n}\"}}]}}}}\n"
        );
        append_file(backend, &transcript, line.as_bytes()).expect("append");
        let record = format!(
            "{{\"id\":\"default\",\"agent_id\":\"{}\",\"model\":null,\"in_context_message_ids\":[\"ui-msg-t{n}\"]}}\n",
            store.agent
        );
        core_projection::testing::write_file(
            backend,
            &format!("conversations/{dir}/conversation.json"),
            record.as_bytes(),
        )
        .expect("record");
        // A cache letta-code rewrites every turn: node-local, never exported.
        core_projection::testing::write_file(
            backend,
            &format!("conversations/{dir}/system-prompt.json"),
            format!("{{\"compiledAt\":{n}}}").as_bytes(),
        )
        .expect("cache");
        let mut files = store.commits.last().expect("commit").files.clone();
        files.insert(format!("turns/{n}.md"), format!("turn {n}\n"));
        commit(
            &Gitoxide,
            &layout::to_native(backend, &store.repo),
            &store.agent,
            &[CommitSpec {
                message: format!("turn {n}"),
                files,
                time: 1_764_200_000 + u64::from(n),
            }],
        )
        .expect("memfs commit");
        self.note(format!("turn {n}"));
    }
}

#[async_trait]
impl RuntimeHost for FakeHost {
    fn info(&self) -> RuntimeInfo {
        RuntimeInfo {
            letta_code_version: Some("0.34.70".into()),
            patch_ids: Some(vec!["lcp-memory-lf".into(), "lcp-model-profile".into()]),
            patch_ids_sha256: None,
            patches_from_file: false,
            patches_applied: Some((2, 0)),
            models: vec!["profile/main".into(), "profile/fast".into()],
        }
    }

    async fn start(&self, spec: &AgentRuntime) -> Result<AppServerEndpoint, RuntimeError> {
        self.note(format!("start {}", spec.agent_id.as_str()));
        self.specs
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(spec.clone());
        Ok(AppServerEndpoint {
            url: "ws://127.0.0.1:0".into(),
        })
    }

    async fn stop(&self, agent: &AgentId) -> Result<(), RuntimeError> {
        if let Some(path) = self.late_write.lock().expect("late write").take() {
            std::fs::write(path, b"late").expect("write after seal");
        }
        self.note(format!("stop {}", agent.as_str()));
        Ok(())
    }

    async fn quiesce(&self, agent: &AgentId, timeout: Duration) -> Result<Quiesce, RuntimeError> {
        self.note(format!("quiesce {}", agent.as_str()));
        self.quiesce_budgets
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(timeout);
        if self.busy_once.swap(false, Ordering::SeqCst) {
            return Ok(Quiesce::Busy);
        }
        if self.turn_in_flight.load(Ordering::SeqCst)
            && tokio::time::timeout(timeout, self.turn_finished.notified())
                .await
                .is_err()
        {
            return Ok(Quiesce::Busy);
        }
        Ok(Quiesce::Idle)
    }

    async fn checkpoint(&self, agent: &AgentId) -> Result<(), RuntimeError> {
        self.note(format!("checkpoint {}", agent.as_str()));
        if self.checkpoint_busy.load(Ordering::SeqCst) {
            return Err(RuntimeError::Failed("turn_in_flight: default".into()));
        }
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

/// Node 1 founds the constellation; node 2 joins as a desktop node.
fn membership(policy: Option<core_proto::bcbor::Value>) -> (core_membership::OpId, Vec<SignedOp>) {
    let genesis = SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: None,
                issuer: key(1).node_id(),
                parents: BTreeSet::new(),
                ts_ms: 1,
            },
            payload: OpPayload::Genesis {
                caps: Preset::FirstDevice.capabilities(),
                name: Some("node-a".into()),
                label: None,
                catalog_root: CatalogRoot([0; 16]),
            },
            extensions: BTreeMap::new(),
        },
        &key(1),
    )
    .expect("genesis");
    let constellation = genesis.id();
    let add = SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: Some(constellation),
                issuer: key(1).node_id(),
                parents: BTreeSet::from([constellation]),
                ts_ms: 2,
            },
            payload: OpPayload::Add {
                subject: key(2).node_id(),
                caps: Preset::DesktopNode.capabilities(),
                name: Some("node-b".into()),
            },
            extensions: BTreeMap::new(),
        },
        &key(1),
    )
    .expect("add");
    let mut ops = vec![genesis, add];
    if let Some(policy) = policy {
        let parent = ops[1].id();
        ops.push(
            SignedOp::sign(
                &Op {
                    header: OpHeader {
                        constellation: Some(constellation),
                        issuer: key(1).node_id(),
                        parents: BTreeSet::from([parent]),
                        ts_ms: 3,
                    },
                    payload: OpPayload::PolicySet { policy },
                    extensions: BTreeMap::new(),
                },
                &key(1),
            )
            .expect("policy"),
        );
    }
    let mut log = MembershipLog::new(constellation);
    for op in &ops {
        log.insert(op.clone()).expect("insert");
    }
    assert!(log.evaluate().rejections.is_empty());
    (constellation, ops)
}

struct TestNode {
    node: Node<MemoryStore>,
    host: Arc<FakeHost>,
    backend: PathBuf,
}

fn assert_source_kept_ownership(source: &TestNode, target: &TestNode, agent: &AgentId) {
    assert_eq!(source.node.gate(agent).expect("gate"), Gate::Active);
    assert_eq!(target.node.gate(agent).expect("gate"), Gate::NotHolder);
    assert!(
        !target
            .host
            .calls()
            .iter()
            .any(|call| call.starts_with("start"))
    );
}

async fn start_node(
    n: u8,
    root: &Path,
    network: &InProcessNetwork,
    constellation: core_membership::OpId,
    ops: &[SignedOp],
) -> TestNode {
    let backend = root.join(format!("node{n}")).join("backend");
    let data = root.join(format!("node{n}")).join("data");
    std::fs::create_dir_all(&backend).expect("backend");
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
    let mut config = NodeConfig::new(
        Arc::new(key(n)),
        backend.clone(),
        data,
        constellation,
        ops.to_vec(),
    );
    config.tick = Duration::from_millis(100);
    config.app_version = "0.0.0-test".into();
    let id = key(n).node_id();
    let host = Arc::new(FakeHost::default());
    let carrier = Arc::new(network.carrier(VerifiedPeer::Node(id)));
    let node = Node::start(
        config,
        store,
        carrier,
        Arc::clone(&host) as Arc<dyn RuntimeHost>,
    )
    .await
    .expect("start node");
    network.serve(id, node.protocols());
    TestNode {
        node,
        host,
        backend,
    }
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

fn tip(node: &Node<MemoryStore>, agent: &AgentId) -> Option<(u64, NodeId)> {
    node.placement(agent)
        .ok()
        .flatten()
        .map(|r| (r.tip.seq, r.epoch.claimant))
}

/// Every file under `dir`, relative, skipping `.git`.
fn tree(dir: &Path) -> BTreeMap<String, Vec<u8>> {
    fn walk(base: &Path, dir: &Path, out: &mut BTreeMap<String, Vec<u8>>) {
        for entry in std::fs::read_dir(dir).expect("dir").flatten() {
            let path = entry.path();
            if path.file_name().is_some_and(|n| n == ".git") {
                continue;
            }
            if path.is_dir() {
                walk(base, &path, out);
            } else {
                let rel = path
                    .strip_prefix(base)
                    .expect("prefix")
                    .to_string_lossy()
                    .replace('\\', "/");
                out.insert(rel, std::fs::read(&path).expect("read"));
            }
        }
    }
    let mut out = BTreeMap::new();
    walk(dir, dir, &mut out);
    out
}

/// B's rebuilt store: every replicated file byte-identical to A's, nothing node-local copied, the
/// memfs checkout and refs equal, the hooks node-local, and the feed journal carried over.
fn assert_rebuilt_store(
    a: &TestNode,
    b: &TestNode,
    store: &FixtureStore,
    never: &BTreeSet<String>,
) {
    let ours = |path: &str| !never.contains(path);
    let a_manifest = disk_manifest(&a.backend, ours).expect("A manifest");
    let b_manifest = disk_manifest(&b.backend, |_| true).expect("B manifest");
    assert_eq!(
        a_manifest, b_manifest,
        "replicated files are byte-identical"
    );
    // The receiver derives its own format marker from the v3 header. No source cache
    // bytes, including the fixture's legacy message count, may travel with the agent.
    let marker = expand("conversations/{default_b64}/manifest.json", &store.agent);
    assert!(never.contains(&marker));
    let source = std::fs::read(layout::to_native(&a.backend, &marker)).expect("source cache");
    let rebuilt = std::fs::read(layout::to_native(&b.backend, &marker)).expect("target marker");
    assert_ne!(source, rebuilt, "the source cache was copied");
    assert_eq!(
        serde_json::from_slice::<Value>(&rebuilt).expect("local transcript format"),
        serde_json::json!({
            "schema_version": 2,
            "message_format": "pi-session-entry-jsonl",
            "provider_stack": "pi-ai",
        })
    );
    for path in never {
        if path != &marker {
            assert!(
                !layout::to_native(&b.backend, path).exists(),
                "{path} is node-local and must not reach B"
            );
        }
    }
    let a_repo = layout::to_native(&a.backend, &store.repo);
    let b_repo = layout::to_native(&b.backend, &store.repo);
    assert_eq!(tree(&a_repo), tree(&b_repo), "memfs working tree");
    assert!(b_repo.join("turns").join("1.md").is_file());
    let refs =
        |dir: &Path| <Gitoxide as core_projection::GitBackend>::refs(&Gitoxide, dir).expect("refs");
    assert_eq!(refs(&a_repo), refs(&b_repo), "memfs refs and HEAD");
    assert!(
        !b_repo
            .join(".git")
            .join("hooks")
            .join("pre-commit")
            .exists()
    );
    let config = std::fs::read_to_string(b_repo.join(".git").join("config")).expect("config");
    assert!(config.contains("hooksPath") && config.contains("autocrlf = false"));
    // The feed journal moved with the log.
    let head = b
        .node
        .store()
        .read(|txn| txn.feed_head(&ConversationId::new(format!("default:{}", store.agent))))
        .expect("feed head");
    assert_eq!(head, Some(1));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_turn_replicates_and_the_agent_moves_with_a_byte_identical_store() {
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    let store = FixtureStore::from_json(&fixture);
    let never: BTreeSet<String> = fixture["never_exported"]
        .as_array()
        .expect("list")
        .iter()
        .map(|p| expand(p.as_str().expect("path"), &store.agent))
        .collect();
    let agent = AgentId::new(store.agent.clone());

    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    assert_eq!(a.node.runtime_parity(), b.node.runtime_parity());
    let info = a.node.info();
    assert_eq!(info.letta_code_version, "0.34.70");
    assert!(info.capabilities.contains(&"execute".to_owned()));

    // Node A holds the agent: letta-code's store is on its disk; genesis exports it.
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);

    // A turn through the runtime host, exported and journalled.
    a.host.turn(&a.backend, &store, 1);
    let handle_a = a.node.agent(&agent);
    handle_a.flush().await.expect("flush");
    let feed_seq = handle_a
        .append_feed(FeedEntry {
            conversation_id: ConversationId::new(format!("default:{}", store.agent)),
            turn: "turn-1".into(),
            kind: "turn_closed".into(),
            entry: br#"{"type":"turn_closed","turn":"turn-1"}"#.to_vec(),
            replaces_feed_seq: None,
        })
        .await
        .expect("feed");
    assert_eq!(feed_seq, 1);

    // Replication to B.
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate A's line", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);

    // Move to B.
    a.node
        .agent(&agent)
        .move_to(
            b.node.id(),
            MoveOptions {
                quiesce_timeout_ms: 10_000,
                stop_turn: false,
            },
        )
        .await
        .expect("move");
    eventually("B to hold the agent and start its runtime", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
            && b.host.calls().iter().any(|c| c.starts_with("start"))
    })
    .await;
    let record = b.node.placement(&agent).expect("record").expect("placed");
    assert_eq!(record.epoch.claimant, b.node.id());
    assert_eq!(record.epoch.n, 2);
    eventually("A to see B's epoch", || {
        a.node.gate(&agent).ok() == Some(Gate::NotHolder)
    })
    .await;
    assert!(a.host.calls().iter().any(|c| c.starts_with("quiesce")));
    assert!(a.host.calls().iter().any(|c| c.starts_with("stop")));
    assert!(b.host.calls().iter().any(|c| c.starts_with("start")));

    assert_rebuilt_store(&a, &b, &store, &never);

    // B is the holder now: its turn replicates back to A.
    b.host.turn(&b.backend, &store, 2);
    b.node.agent(&agent).flush().await.expect("flush on B");
    eventually("A to replicate B's turn", || {
        tip(&a.node, &agent) == tip(&b.node, &agent)
    })
    .await;
    assert!(
        a.node.agent(&agent).flush().await.is_err(),
        "A may not write"
    );

    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// Projection E9 and placement P-31: a finding in the latest checkpoint refuses the move at
/// prepare. Here the finding is a path no A1 rule classifies in the holder's backend; once it is
/// gone and a clean checkpoint has replicated, the same move goes through. The agent's reflection
/// settings and metadata move with it (A1-3).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_finding_in_the_latest_checkpoint_refuses_the_move() {
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    let store = FixtureStore::from_json(&fixture);
    let agent = AgentId::new(store.agent.clone());
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    let stray = a.backend.join("mystery.db");
    std::fs::write(&stray, b"what is this").expect("stray file");
    a.node.create_agent(&agent).await.expect("create agent");
    let handle_a = a.node.agent(&agent);
    handle_a.checkpoint().await.expect("checkpoint");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate A's line", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    let options = || MoveOptions {
        quiesce_timeout_ms: 10_000,
        stop_turn: false,
    };

    let refused = handle_a.move_to(b.node.id(), options()).await;
    assert!(
        matches!(&refused, Err(NodeError::MoveAborted { reason, refusal, detail }) if reason == "refused" && refusal.as_deref() == Some("h1_violations") && detail.iter().any(|path| path == "U:mystery.db")),
        "{refused:?}"
    );
    assert_source_kept_ownership(&a, &b, &agent);

    std::fs::remove_file(&stray).expect("remove stray file");
    handle_a.checkpoint().await.expect("clean checkpoint");
    eventually("B to replicate the clean checkpoint", || {
        tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    handle_a
        .move_to(b.node.id(), options())
        .await
        .expect("the move goes through once the finding is gone");
    eventually("B to hold the agent and start its runtime", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
            && b.host.calls().iter().any(|c| c.starts_with("start"))
    })
    .await;
    for settings in [
        "reflection-settings/{agent_b64}.json",
        "meridian/agent-metadata/{agent_b64}.json",
    ] {
        let path = expand(settings, &store.agent);
        assert_eq!(
            std::fs::read(layout::to_native(&b.backend, &path)).expect("moved settings"),
            std::fs::read(layout::to_native(&a.backend, &path)).expect("source settings"),
            "{path}"
        );
    }

    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// Failover can recover the safe subset even when a planned move would refuse the checkpoint.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn failover_takes_over_with_findings_and_reports_them() {
    use core_proto::bcbor::Value as Cbor;
    let store = store_fixture();
    let agent = AgentId::new(store.agent.clone());
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let policy = Cbor::Map(BTreeMap::from([(1, Cbor::Uint(1_000)), (2, Cbor::Uint(0))]));
    let (constellation, ops) = membership(Some(policy));
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    std::fs::write(a.backend.join("mystery.db"), b"unclassified").expect("finding");
    a.node.create_agent(&agent).await.expect("create agent");
    a.node.agent(&agent).checkpoint().await.expect("checkpoint");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    b.node
        .connect(NodeAddr::new(a.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate the checkpoint", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    assert!(
        b.node
            .failover_findings(&agent)
            .expect("genesis")
            .is_empty()
    );
    network.partition(
        VerifiedPeer::Node(a.node.id()),
        VerifiedPeer::Node(b.node.id()),
    );
    eventually("B to take over despite findings", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
            && b.host.calls().iter().any(|c| c.starts_with("start"))
    })
    .await;
    b.node
        .agent(&agent)
        .checkpoint()
        .await
        .expect("new holder checkpoint");
    assert_eq!(
        b.node.failover_findings(&agent).expect("findings"),
        ["U:mystery.db"]
    );
    assert!(!b.backend.join("mystery.db").exists());
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[path = "move_end_to_end/catalog.rs"]
mod catalog;

#[path = "move_end_to_end/grants.rs"]
mod grants;

#[path = "move_end_to_end/narrow.rs"]
mod narrow;

#[path = "move_end_to_end/refusal.rs"]
mod refusal;

#[path = "move_end_to_end/move_check.rs"]
mod move_check;

/// Failover and the returning holder: A is partitioned while it writes a turn; B claims by
/// failover, materializes and holds; on healing, A sees B's epoch, stops (F4) and reports
/// `fenced`, and B records A's stranded tail as a divergence.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn failover_then_the_returning_holder_is_fenced_and_its_tail_recorded() {
    use core_proto::bcbor::Value as Cbor;
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    let store = FixtureStore::from_json(&fixture);
    let agent = AgentId::new(store.agent.clone());
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    // Automatic failover after 1 s without hearing the holder.
    let policy = Cbor::Map(BTreeMap::from([(1, Cbor::Uint(1_000)), (2, Cbor::Uint(0))]));
    let (constellation, ops) = membership(Some(policy));
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");
    let (url, stranded) = catalog::initial_owner(&a, &b, &agent).await;
    let (pa, pb) = (
        VerifiedPeer::Node(a.node.id()),
        VerifiedPeer::Node(b.node.id()),
    );
    network.partition(pa, pb);
    // A keeps writing while partitioned: its tail will be stranded.
    a.host.turn(&a.backend, &store, 1);
    a.node.agent(&agent).flush().await.expect("flush on A");

    eventually("B to fail over and start the runtime", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
            && b.host.calls().iter().any(|c| c.starts_with("start"))
    })
    .await;
    let record = b.node.placement(&agent).expect("record").expect("placed");
    assert_eq!(record.epoch.claimant, b.node.id());
    // B's store was rebuilt from the line it had: the turn A wrote while partitioned is not in it.
    assert!(
        !layout::to_native(&b.backend, &store.repo)
            .join("turns")
            .join("1.md")
            .exists()
    );

    network.heal(pa, pb);
    eventually("A to be fenced", || {
        a.node.gate(&agent).ok() == Some(Gate::NotHolder)
            && a.host.calls().iter().any(|c| c.starts_with("abort"))
    })
    .await;
    let log_id = core_log::hashes::log_id(&agent);
    eventually("B to record A's stranded tail", || {
        b.node
            .store()
            .read(|txn| txn.divergences(&log_id))
            .is_ok_and(|records| records.iter().any(|r| r.recorded_entry.is_some()))
    })
    .await;
    catalog::assert_catalog_branch(&b.node, url, &agent, stranded).await;
    assert!(
        a.node.agent(&agent).flush().await.is_err(),
        "A may not write"
    );

    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn bindings_given_at_start_replace_the_table() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let store = Arc::new(MemoryStore::new());
    store
        .bindings()
        .set_binding(&BindingKey::HooksDir, "old")
        .expect("seed");
    let mut config = NodeConfig::new(
        Arc::new(key(1)),
        temp.path().join("backend"),
        temp.path().join("data"),
        constellation,
        ops,
    );
    let profile = BindingKey::ModelProfile("profile/main".into());
    config.bindings = Some(BTreeMap::from([(profile.clone(), "local".into())]));
    let carrier = Arc::new(network.carrier(VerifiedPeer::Node(key(1).node_id())));
    let node = Node::start(config, store, carrier, Arc::new(FakeHost::default()))
        .await
        .expect("start");
    assert_eq!(
        node.store().bindings().bindings().expect("bindings"),
        vec![(profile, "local".into())]
    );
    node.shutdown().await;
}

/// Waits until `node`'s gate for `agent` reads `gate`.
async fn gate_reads(node: &Node<MemoryStore>, agent: &AgentId, gate: Gate, what: &str) {
    eventually(what, || node.gate(agent).ok() == Some(gate)).await;
}

/// Two nodes whose runtime hosts wait at most 1.5 s to quiesce; A holds the fixture's agent with a
/// turn in flight and B replicates its line.
async fn holder_with_a_turn_in_flight(root: &Path) -> (TestNode, TestNode, AgentId, MoveOptions) {
    use core_proto::bcbor::Value as Cbor;
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    let store = FixtureStore::from_json(&fixture);
    let agent = AgentId::new(store.agent.clone());
    let network = InProcessNetwork::new();
    let (constellation, ops) =
        membership(Some(Cbor::Map(BTreeMap::from([(8, Cbor::Uint(1_500))]))));
    let a = start_node(1, root, &network, constellation, &ops).await;
    let b = start_node(2, root, &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate A's line", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    a.host.begin_turn();
    let options = MoveOptions {
        quiesce_timeout_ms: 1_500,
        stop_turn: false,
    };
    (a, b, agent, options)
}

/// node-v1 N-14a: while the holder waits for a turn in flight before moving the agent, its gate
/// reads `moving` (the turn path admits no new input); once the turn finishes the move commits and
/// the old holder reads `not_holder`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_holder_gate_reads_moving_while_a_move_waits_for_the_turn() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "A's gate to read moving").await;
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    a.host.finish_turn();
    moved.await.expect("join").expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B to hold the agent").await;
    gate_reads(&a.node, &agent, Gate::NotHolder, "A to see B's epoch").await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_move_with_a_blocked_transcript_is_refused_with_its_path() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    let dir = ConversationKey::Default {
        agent: agent.as_str().into(),
    }
    .dir_name();
    let path = format!("conversations/{dir}/messages.jsonl");
    let line = format!("{{\"text\":\"sk-ant-api03-{}\"}}\n", "x".repeat(28));
    append_file(&a.backend, &path, line.as_bytes()).expect("append blocked row");
    a.host.finish_turn();
    let holder = a.node.agent(&agent);
    holder.checkpoint().await.expect("checkpoint");
    eventually("replicate the finding", || {
        tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    let result = holder.move_to(b.node.id(), options).await;
    assert!(matches!(
        result,
        Err(NodeError::MoveAborted { reason, refusal, detail })
            if reason == "refused" && refusal.as_deref() == Some("h1_violations") && detail == [format!("E6:{path}:secret_pattern")]
    ));
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    assert!(!layout::to_native(&b.backend, &path).exists());
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// A finding introduced after prepare must still prevent the source sealing its epoch.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_finding_during_quiesce_refuses_the_move_before_the_seal() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "target accepted prepare").await;
    std::fs::write(a.backend.join("mystery.db"), b"unclassified").expect("new finding");
    a.host.finish_turn();
    assert!(matches!(
        moved.await.expect("join"),
        Err(NodeError::MoveAborted { reason, refusal, detail }) if reason == "refused" && refusal.as_deref() == Some("h1_violations") && detail.iter().any(|path| path == "U:mystery.db")
    ));
    assert_source_kept_ownership(&a, &b, &agent);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_prefix_rewrite_during_quiesce_is_projected_by_the_move() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    let dir = layout::ConversationKey::Default {
        agent: agent.as_str().into(),
    }
    .dir_name();
    let relative = format!("conversations/{dir}/messages.jsonl");
    let source = layout::to_native(&a.backend, &relative);
    std::fs::create_dir_all(source.parent().expect("parent")).expect("directory");
    std::fs::write(&source, b"{}\n").expect("initial transcript");
    let handle = a.node.agent(&agent);
    handle.checkpoint().await.expect("initial checkpoint");
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "target accepted prepare").await;
    let rewritten = b"{\"rewritten\":true}\n{}\n";
    std::fs::write(&source, rewritten).expect("rewrite and grow");
    a.host.finish_turn();
    moved.await.expect("join").expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B serving").await;
    assert_eq!(
        std::fs::read(layout::to_native(&b.backend, &relative)).expect("B transcript"),
        rewritten
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_move_onto_another_agents_conversation_is_refused_and_nothing_is_replaced() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let path = expand(
        "conversations/{conv:local-conv-86c8046a-9245-4fd3-9a06-6fd7c3167c83}/conversation.json",
        agent.as_str(),
    );
    let live = layout::to_native(&b.backend, &path);
    std::fs::create_dir_all(live.parent().expect("parent")).expect("directory");
    let other = br#"{"agent_id":"agent-other"}"#;
    std::fs::write(&live, other).expect("foreign record");
    a.host.finish_turn();
    let result = a.node.agent(&agent).move_to(b.node.id(), options).await;
    assert!(
        matches!(result, Err(NodeError::MoveAborted { reason, refusal, detail }) if reason == "refused" && refusal.as_deref() == Some("path_conflicts") && detail.contains(&path))
    );
    assert_eq!(std::fs::read(live).expect("record"), other);
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    assert!(!b.host.calls().iter().any(|call| call.starts_with("start")));
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_return_move_cannot_publish_a_deleted_file_from_the_previous_holder() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    let relative = expand("reflection-settings/{agent_b64}.json", agent.as_str());
    let old = layout::to_native(&a.backend, &relative);
    let current = layout::to_native(&b.backend, &relative);
    let original = std::fs::read(&old).expect("initial settings");
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move to B");
    gate_reads(&b.node, &agent, Gate::Active, "B serving").await;
    assert_eq!(std::fs::read(&current).expect("B settings"), original);

    let writer = b.node.agent(&agent);
    std::fs::remove_file(&current).expect("delete on B");
    writer.checkpoint().await.expect("checkpoint deletion");
    eventually("A replicated the deletion", || {
        tip(&a.node, &agent) == tip(&b.node, &agent)
    })
    .await;
    let before = a
        .host
        .calls()
        .iter()
        .filter(|call| call.starts_with("start"))
        .count();
    let result = writer.move_to(a.node.id(), options).await;
    assert!(
        matches!(&result, Err(NodeError::MoveAborted { reason, .. }) if reason == "verify_failed"),
        "{result:?}"
    );
    assert_eq!(
        a.host
            .calls()
            .iter()
            .filter(|call| call.starts_with("start"))
            .count(),
        before
    );
    assert_eq!(b.node.gate(&agent).expect("source gate"), Gate::Active);
    assert_eq!(a.node.gate(&agent).expect("target gate"), Gate::NotHolder);
    assert_eq!(std::fs::read(&old).expect("retired copy"), original);
    assert!(!current.exists());

    // A legitimate later put supersedes the delete. No manual change to the receiver is needed.
    let restored = br#"{"reflection":"restored by B"}"#;
    std::fs::write(&current, restored).expect("restore on B");
    writer
        .checkpoint()
        .await
        .expect("checkpoint restored settings");
    eventually("A replicated the new put", || {
        tip(&a.node, &agent) == tip(&b.node, &agent)
    })
    .await;
    writer
        .move_to(a.node.id(), options)
        .await
        .expect("move back after later put");
    gate_reads(&a.node, &agent, Gate::Active, "A serving the restored file").await;
    assert_eq!(std::fs::read(&old).expect("new settings"), restored);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_uncommitted_memory_edit_moves() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    let repo = layout::memfs_repo_of(&a.backend, agent.as_str()).expect("fixture memory");
    let path = format!("{repo}/uncommitted.md");
    std::fs::write(layout::to_native(&a.backend, &path), b"remember this").expect("edit");
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    eventually("target runtime to start", || {
        b.host.calls().iter().any(|call| call.starts_with("start"))
    })
    .await;
    assert_eq!(
        std::fs::read(layout::to_native(&b.backend, &path)).expect("moved edit"),
        b"remember this"
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_memory_refusal_reports_the_agent_and_remedy_to_the_caller() {
    let temp = tempfile::tempdir().unwrap();
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let repo = layout::memfs_repo_of(&a.backend, agent.as_str()).unwrap();
    let dir = layout::to_native(&a.backend, &repo);
    std::fs::write(dir.join(".gitignore"), "local.md\n").unwrap();
    std::fs::write(dir.join("local.md"), "memory").unwrap();
    a.host.finish_turn();
    let result = a.node.agent(&agent).move_to(b.node.id(), options).await;
    let expected = format!(
        "memory checkpoint for agent {}: ignored Markdown local.md; unignore it or force-add it before retrying",
        agent.as_str()
    );
    assert!(
        matches!(&result, Err(NodeError::MoveAborted { reason, detail, .. }) if reason == "checkpoint_failed" && detail == &[expected]),
        "{result:?}"
    );
    assert_source_kept_ownership(&a, &b, &agent);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// The target writes its open before installing, so no other node retries that epoch. An install
/// that fails after the open stays pending, and a later tick rematerializes and finishes it.
#[cfg(unix)]
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_takeover_whose_install_fails_after_the_open_is_retried() {
    use std::os::unix::fs::PermissionsExt as _;
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    // A stale live repository the target cannot move aside, because its parent is read-only:
    // preflight accepts it, install fails.
    let repo = layout::memfs_repo_of(&a.backend, agent.as_str()).expect("fixture memory");
    let live = layout::to_native(&b.backend, &repo);
    std::fs::create_dir_all(&live).expect("stale repository");
    std::fs::write(live.join("stale"), b"stale").expect("stale file");
    let locked = live.parent().expect("memory parent").to_owned();
    std::fs::set_permissions(&locked, std::fs::Permissions::from_mode(0o555)).expect("lock");
    if std::fs::write(locked.join("probe"), b"").is_ok() {
        // Permission bits do not bind this user, so the install failure cannot be injected.
        std::fs::set_permissions(&locked, std::fs::Permissions::from_mode(0o755)).expect("unlock");
        a.host.finish_turn();
        a.node.shutdown().await;
        b.node.shutdown().await;
        return;
    }
    a.host.finish_turn();
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    eventually("B to open its epoch", || {
        tip(&b.node, &agent).is_some_and(|(_, claimant)| claimant == b.node.id())
    })
    .await;
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert!(
        !b.host.calls().iter().any(|call| call.starts_with("start")),
        "the failed install must not start the runtime"
    );
    let rows = b.node.local_placements().expect("placements during retry");
    assert!(rows[0].recovering);
    assert_eq!(rows[0].gate, Some(Gate::Moving));
    std::fs::set_permissions(&locked, std::fs::Permissions::from_mode(0o755)).expect("unlock");
    eventually("B to retry the install and start its runtime", || {
        b.host.calls().iter().any(|call| call.starts_with("start"))
    })
    .await;
    assert!(
        !live.join("stale").exists() && live.join(".git").is_dir(),
        "the retried install replaced the stale repository"
    );
    let kept = b
        .node
        .replication(&agent)
        .expect("status")
        .expect("log")
        .late_write_folders;
    assert!(
        kept.iter()
            .any(|dir| tree(Path::new(dir)).values().any(|bytes| bytes == b"stale")),
        "the stale bytes were kept aside: {kept:?}"
    );
    let _ = moved.await.expect("join");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// An early Busy is transient. This move has a different deadline from the membership policy.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_early_busy_is_polled_again_with_the_remaining_move_budget() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 5_000;
    a.host.busy_once.store(true, Ordering::SeqCst);
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move after Busy");
    gate_reads(&b.node, &agent, Gate::Active, "target to hold the agent").await;
    {
        let budgets = a
            .host
            .quiesce_budgets
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        assert_eq!(budgets.len(), 2);
        assert!(
            budgets[0] > Duration::from_millis(1_500),
            "must honor move options"
        );
        assert!(budgets[0] <= Duration::from_secs(5));
        assert!(budgets[1] <= budgets[0]);
    }
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// node-v1 N-14a: a move whose turn never finishes aborts at the quiesce deadline, and the abort
/// reopens the holder's gate.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_aborted_move_reopens_the_holder_gate() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let aborted = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "A's gate to read moving").await;
    assert!(matches!(
        aborted.await.expect("join"),
        Err(NodeError::MoveAborted { reason, refusal: None, detail }) if reason == "quiesce_timeout" && detail.is_empty()
    ));
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

fn store_fixture() -> FixtureStore {
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    FixtureStore::from_json(&fixture)
}

/// runtime-host-v1 RH-12: the runtime starts with the node's backend directory, its model-profile
/// bindings in letta-code's bindings-file format and its workspace paths in `env`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_runtime_starts_with_the_backend_dir_and_the_node_bindings_in_env() {
    let store = store_fixture();
    let agent = AgentId::new(store.agent.clone());
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    let bindings = a.node.store().bindings();
    bindings
        .set_binding(&BindingKey::WorkspacePath("ws-1".into()), "/srv/ws-1")
        .expect("workspace binding");
    let hooks = temp.path().join("custom-hooks");
    bindings
        .set_binding(&BindingKey::HooksDir, &hooks.to_string_lossy())
        .expect("hooks binding");
    a.node.create_agent(&agent).await.expect("create agent");

    let specs = a.host.specs();
    let spec = specs.first().expect("the runtime was started");
    assert_eq!(spec.agent_id, agent);
    assert_eq!(spec.hooks_dir, hooks);
    assert!(hooks.is_dir());
    assert_eq!(
        spec.env,
        BTreeMap::from([
            (
                "LETTA_LOCAL_BACKEND_DIR".to_owned(),
                a.backend.to_string_lossy().into_owned()
            ),
            (
                "BAKEN_MODEL_PROFILE_BINDINGS".to_owned(),
                r#"{"fast":{"handle":"lmstudio/x-fast-1"},"main":{"handle":"lmstudio/x-main-1"}}"#
                    .to_owned()
            ),
            (
                "BAKEN_WORKSPACE_PATHS".to_owned(),
                r#"{"ws-1":"/srv/ws-1"}"#.to_owned()
            ),
        ])
    );
    a.node.shutdown().await;
}

/// runtime-host-v1 RH-7c: a turn the host still sees in flight at its checkpoint keeps the source
/// from writing the move's checkpoint; the move aborts at its quiesce deadline and the source keeps
/// the agent.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_turn_in_flight_at_the_host_checkpoint_keeps_the_move_from_checkpointing() {
    let store = store_fixture();
    let agent = AgentId::new(store.agent.clone());
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate A's line", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    let before = tip(&a.node, &agent);

    a.host.checkpoint_busy.store(true, Ordering::SeqCst);
    let moved = a
        .node
        .agent(&agent)
        .move_to(
            b.node.id(),
            MoveOptions {
                quiesce_timeout_ms: 500,
                stop_turn: false,
            },
        )
        .await;

    assert!(
        matches!(&moved, Err(core_node::NodeError::MoveAborted { reason, refusal: None, detail }) if reason == "quiesce_timeout" && detail.is_empty()),
        "the move must abort at its quiesce deadline, got {moved:?}"
    );
    assert!(a.host.calls().iter().any(|c| c.starts_with("checkpoint")));
    assert_eq!(
        tip(&a.node, &agent),
        before,
        "no checkpoint and no seal were written"
    );
    eventually("A to reopen its gate", || {
        a.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_listener_joins_mid_move() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "move to start").await;
    let mut views = a.node.subscribe_local_placements().expect("subscribe");
    let first = views.next().await.expect("open").expect("snapshot");
    assert!(
        first
            .iter()
            .any(|row| row.move_in_progress && row.gate == Some(Gate::Moving))
    );
    a.host.finish_turn();
    moved.await.expect("join").expect("move");
    for node in [&a.node, &b.node] {
        eventually("both copies know the target", || {
            node.local_placements()
                .expect("snapshot")
                .iter()
                .any(|row| {
                    !row.move_in_progress
                        && row.record.as_ref().is_some_and(|record| {
                            record.agent_id == agent
                                && record.epoch.n == 2
                                && record.holder() == Some(target)
                        })
                })
        })
        .await;
    }
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_reports_abort() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "move to start").await;
    let mut views = a.node.subscribe_local_placements().expect("stream");
    let first = views.next().await.expect("open stream").expect("snapshot");
    assert!(first[0].move_in_progress);
    assert!(matches!(
        moved.await.expect("join"),
        Err(NodeError::MoveAborted { .. })
    ));
    let end = tokio::time::timeout(Duration::from_secs(5), views.next())
        .await
        .expect("wake")
        .expect("open stream")
        .expect("snapshot");
    assert!(!end[0].move_in_progress);
    assert_eq!(end[0].gate, Some(Gate::Active));
    a.node.shutdown().await;
    b.node.shutdown().await;
}
#[path = "move_end_to_end/late.rs"]
mod late;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn first_move_commits_joined_memory_on_an_unborn_master_branch() {
    use core_projection::{GitBackend as _, Head, NodeGitConfig};
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    let agent = AgentId::new("agent-joined-move");
    let record = layout::agent_record_path(agent.as_str());
    core_projection::testing::write_file(
        &a.backend,
        &record,
        br#"{"id":"agent-joined-move","model":"profile/main"}"#,
    )
    .expect("agent record");
    let repo = "memfs/agent-joined-move";
    let dir = a.backend.join(repo);
    Gitoxide
        .init(&dir, &NodeGitConfig::default())
        .expect("init");
    Gitoxide
        .set_refs(&dir, &[], Some(&Head::Symbolic("refs/heads/master".into())))
        .expect("unborn master");
    std::fs::write(dir.join("fixture.md"), "fixture").expect("fixture");
    a.node.create_agent(&agent).await.expect("create");
    std::fs::write(dir.join("host-writer.md"), "host wrote here").expect("writer");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B replica", || tip(&a.node, &agent) == tip(&b.node, &agent)).await;
    let options = MoveOptions {
        quiesce_timeout_ms: 10_000,
        stop_turn: false,
    };
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    for path in ["fixture.md", "host-writer.md"] {
        assert_eq!(
            std::fs::read(dir.join(path)).expect("source"),
            std::fs::read(b.backend.join(repo).join(path)).expect("target")
        );
    }
    a.node.shutdown().await;
    b.node.shutdown().await;
}
