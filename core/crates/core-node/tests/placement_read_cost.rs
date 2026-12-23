//! Node placement and admission do not replay the log.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::VerifiedPeer;
use core_carrier::in_process::InProcessNetwork;
use core_membership::{CatalogRoot, Op, OpHeader, OpPayload, Preset, SignedOp};
use core_node::{
    AgentRuntime, AppServerEndpoint, Node, NodeConfig, NodeError, Quiesce, RuntimeError,
    RuntimeHost, RuntimeInfo,
};
use core_proto::AgentId;
use core_proto::crypto::NodeKey;
use core_store::{MemoryStore, Store};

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

/// Node `n`'s genesis: a constellation of its own.
fn genesis(n: u8) -> SignedOp {
    SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: None,
                issuer: key(n).node_id(),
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
        &key(n),
    )
    .expect("genesis")
}

/// Starts node 1 of its own constellation on `store`.
async fn start_on(
    store: MemoryStore,
    temp: &tempfile::TempDir,
) -> Result<Node<MemoryStore>, NodeError> {
    let network = InProcessNetwork::new();
    let genesis = genesis(1);
    Node::start(
        NodeConfig::new(
            Arc::new(key(1)),
            temp.path().join("backend"),
            temp.path().join("data"),
            genesis.id(),
            vec![genesis],
        ),
        Arc::new(store),
        Arc::new(network.carrier(VerifiedPeer::Node(key(1).node_id()))),
        Arc::new(IdleHost),
    )
    .await
}

async fn read_cost(count: u64) -> (usize, usize) {
    use core_log::{AgentLog, EpochOpen, LogError, Payload, Reason, StructuralJudge};

    let temp = tempfile::tempdir().unwrap();
    let node = start_on(MemoryStore::counting_entries(), &temp)
        .await
        .unwrap();
    let agent = AgentId::new("agent-placement-read-cost");
    let log = AgentLog::for_agent(&agent, &StructuralJudge);
    let store = node.store();
    store
        .write(|txn| {
            log.genesis(
                txn,
                &key(1),
                EpochOpen {
                    agent_id: Some(agent.clone()),
                    reason: Reason::Genesis,
                    prior_epoch: None,
                    votes: Vec::new(),
                    store_format: 1,
                    runtime_parity: None,
                    prior_head_seen: None,
                    uncertain: Vec::new(),
                },
                0,
            )?;
            let key = key(1);
            for seq in 1..count {
                log.append(
                    txn,
                    &key,
                    &Payload::FileAppend {
                        path: "conversations/conv-1/messages.jsonl".into(),
                        offset: seq,
                        bytes: vec![b'x'],
                    },
                    seq,
                )?;
            }
            Ok::<_, LogError>(())
        })
        .unwrap();
    let before = store.entry_reads();
    let record = node.placement(&agent).unwrap().unwrap();
    let after_record = store.entry_reads();
    let (admission, _) = node.placement_for_admission(&agent).unwrap().unwrap();
    let after_admission = store.entry_reads();
    assert_eq!(record.tip.seq, count - 1);
    assert_eq!(record, admission);
    node.shutdown().await;
    (after_record - before, after_admission - after_record)
}

#[tokio::test]
async fn node_placement_lookup_cost_is_independent_of_entry_count() {
    let short = read_cost(100).await;
    assert_eq!(short, read_cost(10_000).await);
    assert_eq!(short, (3, 3));
}
