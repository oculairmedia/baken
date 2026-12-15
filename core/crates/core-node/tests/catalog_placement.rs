//! The catalog placement copy on real nodes over the in-process carrier: the genesis node
//! materializes the constellation root, the holder writes the agent's verified placement copy on
//! create, any node enumerates the agent and its holder from the catalog, and the copy follows a
//! move to the new holder.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::InProcessNetwork;
use core_carrier::{NodeAddr, VerifiedPeer};
use core_catalog::view::PlacementView;
use core_membership::{CatalogRoot, Op, OpHeader, OpId, OpPayload, Preset, SignedOp};
use core_node::{
    AgentRuntime, AppServerEndpoint, MoveOptions, Node, NodeConfig, Quiesce, RuntimeError,
    RuntimeHost, RuntimeInfo,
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
