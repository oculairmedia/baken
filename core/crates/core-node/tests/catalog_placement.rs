//! The catalog placement copy on real nodes over the in-process carrier: the genesis node
//! materializes the constellation root, the holder writes the agent's verified placement copy on
//! create, any node enumerates the agent and its holder from the catalog, and the copy follows a
//! move to the new holder; and two nodes that create agents and record branches while apart
//! converge on one roster and one session tree per agent once they meet again.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::InProcessNetwork;
use core_carrier::{NodeAddr, VerifiedPeer};
use core_catalog::lineage::BranchRequest;
use core_catalog::model::NodeKind;
use core_catalog::view::PlacementView;
use core_catalog::{CatalogView, DocClass, DocUrl, ViewContext};
use core_membership::{CatalogRoot, Op, OpHeader, OpId, OpPayload, Preset, SignedOp};
use core_node::{
    AgentRuntime, AppServerEndpoint, MoveOptions, Node, NodeConfig, NodeError, Quiesce,
    RuntimeError, RuntimeHost, RuntimeInfo,
};
use core_projection::Gitoxide;
use core_projection::testing::FixtureStore;
use core_proto::crypto::NodeKey;
use core_proto::{AgentId, NodeId};
use core_store::{BindingKey, MemoryStore, Store};
use core_testkit::contract_path;

/// A runtime host that runs nothing.
struct IdleHost;

#[async_trait]
impl RuntimeHost for IdleHost {
    fn info(&self) -> RuntimeInfo {
        RuntimeInfo {
            letta_code_version: Some("0.34.70".into()),
            patch_ids: Some(vec!["lcp-memory-lf".into()]),
            patch_ids_sha256: None,
            patches_from_file: false,
            patches_applied: Some((1, 0)),
            models: vec!["profile/main".into()],
        }
    }

    async fn start(&self, _spec: &AgentRuntime) -> Result<AppServerEndpoint, RuntimeError> {
        Ok(AppServerEndpoint {
            url: "ws://127.0.0.1:0".into(),
        })
    }

    async fn stop(&self, _agent: &AgentId) -> Result<(), RuntimeError> {
        Ok(())
    }

    async fn quiesce(&self, _agent: &AgentId, _timeout: Duration) -> Result<Quiesce, RuntimeError> {
        Ok(Quiesce::Idle)
    }

    async fn checkpoint(&self, _agent: &AgentId) -> Result<(), RuntimeError> {
        Ok(())
    }

    async fn abort_turn(&self, _agent: &AgentId) -> Result<(), RuntimeError> {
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

fn sign(payload: OpPayload, parents: BTreeSet<OpId>, constellation: Option<OpId>) -> SignedOp {
    SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation,
                issuer: id(1),
                parents,
                ts_ms: 1,
            },
            payload,
            extensions: BTreeMap::new(),
        },
        &key(1),
    )
    .expect("op")
}

/// Node 1 founds the constellation (naming a catalog root) and adds node 2 as a desktop node.
fn membership() -> (OpId, Vec<SignedOp>) {
    let genesis = sign(
        OpPayload::Genesis {
            caps: Preset::FirstDevice.capabilities(),
            name: Some("node-a".into()),
            label: Some("home".into()),
            catalog_root: CatalogRoot([0xc4; 16]),
        },
        BTreeSet::new(),
        None,
    );
    let constellation = genesis.id();
    let add = sign(
        OpPayload::Add {
            subject: id(2),
            caps: Preset::DesktopNode.capabilities(),
            name: Some("node-b".into()),
        },
        BTreeSet::from([constellation]),
        Some(constellation),
    );
    (constellation, vec![genesis, add])
}

struct TestNode {
    node: Node<MemoryStore>,
    backend: PathBuf,
}

async fn start(n: u8, root: &Path, network: &InProcessNetwork) -> TestNode {
    let (constellation, ops) = membership();
    let backend = root.join(format!("node{n}")).join("backend");
    let data = root.join(format!("node{n}")).join("data");
    std::fs::create_dir_all(&backend).expect("backend");
    let store = Arc::new(MemoryStore::new());
    for profile in ["main", "fast"] {
        store
            .bindings()
            .set_binding(
                &BindingKey::ModelProfile(format!("profile/{profile}")),
                &format!("lmstudio/x-{profile}-{n}"),
            )
            .expect("binding");
    }
    let mut config = NodeConfig::new(Arc::new(key(n)), backend.clone(), data, constellation, ops);
    config.tick = Duration::from_millis(100);
    let carrier = Arc::new(network.carrier(VerifiedPeer::Node(id(n))));
    let node = Node::start(config, store, carrier, Arc::new(IdleHost))
        .await
        .expect("start node");
    network.serve(id(n), node.protocols());
    TestNode { node, backend }
}

/// Polls `node`'s catalog until `agent`'s placement satisfies `check`.
async fn catalog_shows(
    what: &str,
    node: &TestNode,
    agent: &AgentId,
    check: impl Fn(&PlacementView) -> bool,
) -> PlacementView {
    for _ in 0..300 {
        let found = node
            .node
            .catalog_placements()
            .await
            .ok()
            .and_then(|placements| placements.get(agent).filter(|p| check(p)).cloned());
        if let Some(placement) = found {
            return placement;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("timed out waiting for {what}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_holders_placement_copy_reaches_every_node_and_follows_a_move() {
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let a = start(1, dir.path(), &network).await;
    let b = start(2, dir.path(), &network).await;
    a.node.connect(NodeAddr::new(id(2))).await.expect("connect");
    b.node.connect(NodeAddr::new(id(1))).await.expect("connect");

    let fixture: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    let store = FixtureStore::from_json(&fixture);
    let agent = AgentId::new(store.agent.clone());
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");

    // B enumerates the agent from the catalog and sees A as its verified holder at genesis.
    let on_b = catalog_shows("A's copy on B", &b, &agent, |p| p.holder == id(1).to_hex()).await;
    assert!(on_b.verified, "the copy is the signed epoch_open record");
    assert_eq!(on_b.epoch_n, 1);
    assert_eq!(on_b.epoch_claimant, id(1).to_hex());

    let tip = |node: &TestNode| node.node.placement(&agent).ok().flatten().map(|r| r.tip);
    for _ in 0..300 {
        if tip(&b).is_some() && tip(&b) == tip(&a) {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert_eq!(tip(&b), tip(&a), "B replicated A's line before the move");
    a.node
        .agent(&agent)
        .move_to(
            id(2),
            MoveOptions {
                quiesce_timeout_ms: 10_000,
                stop_turn: false,
            },
        )
        .await
        .expect("move");

    // The new holder writes the next epoch's copy; both nodes read it.
    for (name, node) in [("B", &b), ("A", &a)] {
        let moved = catalog_shows(&format!("B's copy on {name}"), node, &agent, |p| {
            p.holder == id(2).to_hex()
        })
        .await;
        assert!(moved.verified);
        assert_eq!(moved.epoch_n, 2);
        assert_eq!(moved.effective_epoch_n, Some(2));
    }

    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// The fixture store for `agent`: the projection fixture with its agent id replaced.
fn agent_store(agent: &str) -> FixtureStore {
    let mut fixture: serde_json::Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    fixture["agent"] = serde_json::Value::String(agent.to_owned());
    FixtureStore::from_json(&fixture)
}

fn branch(agent: &AgentId, id: &str, parent: &str, kind: NodeKind) -> BranchRequest {
    BranchRequest {
        agent_id: agent.as_str().to_owned(),
        conversation_id: id.to_owned(),
        parent_id: parent.to_owned(),
        kind,
        message_id: Some("message-1".into()),
    }
}

/// The agents the node's constellation directory lists, and each agent's tree as
/// `(conversation, parent, kind)`.
async fn roster(node: &TestNode) -> Option<BTreeMap<String, Vec<Edge>>> {
    let documents = node.node.store().read(|txn| txn.catalog_docs()).ok()?;
    let mut out = BTreeMap::new();
    for document in documents
        .iter()
        .filter(|d| d.class == DocClass::Agent.as_str())
    {
        let url = DocUrl::new(document.doc_id);
        let Ok(CatalogView::Agent(view)) = node
            .node
            .catalog()
            .view(&url, &ViewContext::default())
            .await
        else {
            return None;
        };
        let tree = view
            .conversations
            .values()
            .map(|n| {
                (
                    n.id.clone(),
                    n.parent_id.clone(),
                    n.kind.as_str().to_owned(),
                )
            })
            .collect();
        out.insert(view.agent_id, tree);
    }
    let listed = node.node.catalog_placements().await.ok()?;
    (listed.len() == out.len()).then_some(out)
}

/// One conversation of an agent's tree as `roster` reports it.
type Edge = (String, Option<String>, String);

fn edge(id: &str, parent: Option<&str>, kind: &str) -> Edge {
    (id.to_owned(), parent.map(str::to_owned), kind.to_owned())
}

/// Writes `agent`'s store on `node` and creates the agent there, so `node` holds it.
async fn create_held(node: &TestNode, agent: &AgentId) {
    agent_store(agent.as_str())
        .write(&Gitoxide, &node.backend)
        .expect("agent store");
    node.node.create_agent(agent).await.expect("create");
}

/// Records each request on `node`, which must hold the agent; every one is new.
async fn record_all(node: &TestNode, requests: [BranchRequest; 2]) {
    for request in requests {
        assert!(node.node.record_branch(request).await.expect("records"));
    }
}

/// The roster both nodes hold once they agree on two agents (or their last views on timeout).
async fn converged_rosters(
    a: &TestNode,
    b: &TestNode,
) -> (
    Option<BTreeMap<String, Vec<Edge>>>,
    Option<BTreeMap<String, Vec<Edge>>>,
) {
    let mut last = (None, None);
    for _ in 0..600 {
        last = (roster(a).await, roster(b).await);
        if last.0.as_ref().is_some_and(|r| r.len() == 2) && last.0 == last.1 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    last
}

/// Apart, each node creates and branches its own agent; B may not branch A's agent.
async fn branch_apart(a: &TestNode, b: &TestNode, first: &AgentId, second: &AgentId) {
    create_held(b, second).await;
    record_all(
        a,
        [
            branch(first, "conv-a1", "conv-a", NodeKind::Fork),
            branch(first, "conv-a2", "conv-a1", NodeKind::Edit),
        ],
    )
    .await;
    record_all(
        b,
        [
            branch(second, "conv-b1", "conv-b", NodeKind::Rerun),
            branch(second, "conv-b2", "conv-b", NodeKind::Aside),
        ],
    )
    .await;
    let foreign = b
        .node
        .record_branch(branch(first, "conv-x", "conv-a", NodeKind::Fork))
        .await;
    assert!(
        matches!(foreign, Err(NodeError::Refused(_))),
        "only an agent's holder records its branches"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn two_nodes_converge_on_one_roster_after_branching_apart() {
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let a = start(1, dir.path(), &network).await;
    let b = start(2, dir.path(), &network).await;
    a.node.connect(NodeAddr::new(id(2))).await.expect("connect");
    b.node.connect(NodeAddr::new(id(1))).await.expect("connect");
    let first = AgentId::new("agent-lineage-a");
    create_held(&a, &first).await;
    catalog_shows("A's agent on B", &b, &first, |p| p.holder == id(1).to_hex()).await;

    network.partition(VerifiedPeer::Node(id(1)), VerifiedPeer::Node(id(2)));
    let second = AgentId::new("agent-lineage-b");
    branch_apart(&a, &b, &first, &second).await;
    network.heal_all();

    let (on_a, on_b) = converged_rosters(&a, &b).await;
    assert_eq!(on_a, on_b, "both nodes hold one roster");
    let expected = BTreeMap::from([
        (
            first.as_str().to_owned(),
            vec![
                edge("conv-a", None, "root"),
                edge("conv-a1", Some("conv-a"), "fork"),
                edge("conv-a2", Some("conv-a1"), "edit"),
            ],
        ),
        (
            second.as_str().to_owned(),
            vec![
                edge("conv-b", None, "root"),
                edge("conv-b1", Some("conv-b"), "rerun"),
                edge("conv-b2", Some("conv-b"), "aside"),
            ],
        ),
    ]);
    assert_eq!(on_a, Some(expected));

    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// letta-mobile-d0oir.131: a branch recorded right after create races the placement copy the
/// holder starts in the background; both find no listed document. Every caller must write the
/// one document the first of them lists, never fail with "agent already listed".
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn branches_recorded_right_after_create_share_the_one_listed_document() {
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let a = start(1, dir.path(), &network).await;
    let agent = AgentId::new("agent-lineage-race");
    create_held(&a, &agent).await;
    let record = |id: &'static str| {
        a.node
            .record_branch(branch(&agent, id, "conv-a", NodeKind::Fork))
    };
    let outcomes = tokio::join!(
        record("conv-r1"),
        record("conv-r2"),
        record("conv-r3"),
        record("conv-r4")
    );
    let outcomes =
        [outcomes.0, outcomes.1, outcomes.2, outcomes.3].map(|r| r.map_err(|e| e.to_string()));
    assert_eq!(outcomes, [Ok(true), Ok(true), Ok(true), Ok(true)]);

    let placement = catalog_shows("A's copy of its own agent", &a, &agent, |_| true).await;
    assert_eq!(placement.holder, id(1).to_hex());
    let tree = roster(&a).await.expect("one listed document");
    assert_eq!(tree[agent.as_str()].len(), 5, "root and the four forks");
    a.node.shutdown().await;
}

/// The pinned agents `node`'s replica of the shell lists, once the shell has reached it.
async fn pins_on(node: &TestNode) -> Option<serde_json::Value> {
    node.node.shell_pins().await.ok()
}

/// Sets the pins on `node` at `expected`, returning the v1 list or the refusal code.
async fn set_pins(node: &TestNode, ids: &[&str], expected: i64) -> serde_json::Value {
    let request = core_catalog::shell_v1::PinsRequest {
        agent_ids: ids.iter().map(|id| (*id).to_owned()).collect(),
        expected_revision: expected,
    };
    match node
        .node
        .write_shell_v1(core_node::ShellRequest::SetPins(request), "endpoint".into())
        .await
    {
        Ok(core_node::ShellWrite::Applied { document, .. }) => document,
        Ok(core_node::ShellWrite::Refused(code)) => serde_json::json!({ "refusal": code.code() }),
        Err(NodeError::Refused(_)) => serde_json::json!({ "refusal": "not_the_writer" }),
        Err(other) => panic!("set pins: {other}"),
    }
}

/// Polls until both nodes list the same pins and that list satisfies `done`.
async fn converged_pins(
    a: &TestNode,
    b: &TestNode,
    done: impl Fn(&serde_json::Value) -> bool,
) -> (Option<serde_json::Value>, Option<serde_json::Value>) {
    let mut last = (None, None);
    for _ in 0..600 {
        last = (pins_on(a).await, pins_on(b).await);
        if last.0.as_ref().is_some_and(&done) && last.0 == last.1 {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    last
}

/// catalog-v1 §4, §6.5: only the genesis node writes the shell, so pin edits made while the two
/// nodes are apart happen on the writer alone; the other member is refused, and once they meet
/// again both hold the writer's list at the writer's revision.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn pins_edited_apart_on_the_writer_reach_the_other_member_identical() {
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let a = start(1, dir.path(), &network).await;
    let b = start(2, dir.path(), &network).await;
    a.node.connect(NodeAddr::new(id(2))).await.expect("connect");
    b.node.connect(NodeAddr::new(id(1))).await.expect("connect");
    a.node.create_shell().await.expect("shell");
    let first = set_pins(&a, &["agent-a", "agent-b"], 0).await;
    converged_pins(&a, &b, |pins| pins == &first).await;

    network.partition(VerifiedPeer::Node(id(1)), VerifiedPeer::Node(id(2)));
    let offline = [
        set_pins(&a, &["agent-b", "agent-c"], 1).await,
        set_pins(&a, &["agent-c", "agent-b", "agent-a"], 2).await,
        set_pins(&b, &["agent-x"], 1).await,
        set_pins(&a, &["agent-z"], 1).await,
    ];
    network.heal_all();
    let (on_a, on_b) = converged_pins(&a, &b, |pins| pins["revision"] == 3).await;

    let list =
        |ids: &[&str], revision: i64| serde_json::json!({ "revision": revision, "agent_ids": ids });
    assert_eq!(
        (offline.to_vec(), on_a.clone(), on_b),
        (
            vec![
                list(&["agent-b", "agent-c"], 2),
                list(&["agent-c", "agent-b", "agent-a"], 3),
                serde_json::json!({ "refusal": "not_the_writer" }),
                serde_json::json!({ "refusal": "revision_conflict" }),
            ],
            Some(list(&["agent-c", "agent-b", "agent-a"], 3)),
            Some(list(&["agent-c", "agent-b", "agent-a"], 3)),
        )
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// Waits on `node`'s held-agents stream (no polling) until `agent`'s holder is `holder`.
async fn held_by(
    what: &str,
    views: &mut tokio::sync::watch::Receiver<Option<Arc<core_node::HeldView>>>,
    agent: &AgentId,
    holder: NodeId,
) {
    let shows = |view: &Option<Arc<core_node::HeldView>>| {
        view.as_deref().is_some_and(|view| {
            view.iter()
                .any(|row| &row.agent_id == agent && row.holder == Some(holder))
        })
    };
    tokio::time::timeout(Duration::from_secs(30), views.wait_for(shows))
        .await
        .unwrap_or_else(|_| panic!("timed out waiting for {what}"))
        .expect("the node stopped");
}

/// held-agents-v1 HA-6, HA-7: each node's held-agents stream names the creator as the holder once
/// the copy reaches it, and the new holder after a move, without a read being asked for.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_held_agents_stream_follows_a_create_and_a_move_on_both_nodes() {
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let a = start(1, dir.path(), &network).await;
    let b = start(2, dir.path(), &network).await;
    a.node.connect(NodeAddr::new(id(2))).await.expect("connect");
    b.node.connect(NodeAddr::new(id(1))).await.expect("connect");
    let mut on_a = a.node.subscribe_held_agents();
    let mut on_b = b.node.subscribe_held_agents();

    let agent = AgentId::new("agent-held");
    create_held(&a, &agent).await;
    held_by("A's agent on A", &mut on_a, &agent, id(1)).await;
    held_by("A's agent on B", &mut on_b, &agent, id(1)).await;

    let tip = |node: &TestNode| node.node.placement(&agent).ok().flatten().map(|r| r.tip);
    for _ in 0..300 {
        if tip(&b).is_some() && tip(&b) == tip(&a) {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    a.node
        .agent(&agent)
        .move_to(
            id(2),
            MoveOptions {
                quiesce_timeout_ms: 10_000,
                stop_turn: false,
            },
        )
        .await
        .expect("move");
    held_by("the move on B", &mut on_b, &agent, id(2)).await;
    held_by("the move on A", &mut on_a, &agent, id(2)).await;
    let now = b.node.held_agents().await.expect("held agents");
    let row = now
        .iter()
        .find(|row| row.agent_id == agent)
        .expect("listed");
    assert_eq!((row.name.as_str(), row.epoch_n), (agent.as_str(), Some(2)));

    a.node.shutdown().await;
    b.node.shutdown().await;
}
