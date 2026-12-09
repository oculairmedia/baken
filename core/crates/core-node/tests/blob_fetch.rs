//! `baken/blob/1` between two nodes on the in-process carrier (log-v1 §9.8, node-v1 N-7a): node A
//! holds a log whose `file_put` is too large to travel inline; node B replicates the log over
//! `baken/log/1`, gets the put by hash, fetches the payload from A, verifies it and stores it. A
//! payload whose bytes on A do not hash to the entry's payload hash is refused and stays missing.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::InProcessNetwork;
use core_carrier::{NodeAddr, VerifiedPeer};
use core_log::payload::Payload;
use core_log::{AgentLog, EpochOpen, MAX_INLINE_PAYLOAD, Reason, StructuralJudge};
use core_membership::{CatalogRoot, Op, OpHeader, OpPayload, Preset, SignedOp};
use core_node::{
    AgentRuntime, AppServerEndpoint, Node, NodeConfig, NodeError, Quiesce, RuntimeError,
    RuntimeHost, RuntimeInfo,
};
use core_proto::AgentId;
use core_proto::crypto::NodeKey;
use core_store::{EntryHash, MemoryStore, PayloadState, Store, StoredEntry};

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

/// Node 1 founds the constellation; node 2 joins as a desktop node.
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
    (constellation, vec![genesis, add])
}

async fn start_node(
    n: u8,
    root: &std::path::Path,
    network: &InProcessNetwork,
    ops: &(core_membership::OpId, Vec<SignedOp>),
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
        Arc::new(network.carrier(VerifiedPeer::Node(id))),
        Arc::new(IdleHost),
    )
    .await
    .expect("start node");
    network.serve(id, node.protocols());
    node
}

fn big_put(fill: u8) -> Payload {
    let content = vec![fill; MAX_INLINE_PAYLOAD + 8_192];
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
    let agent = AgentId::new(agent);
    let judge = StructuralJudge;
    let log = AgentLog::new(core_log::hashes::log_id(&agent), &judge);
    let put = big_put(fill);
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
            log.append(txn, &key(1), &put, 1_001)
        })
        .expect("write log");
    (entry.hash(), bytes)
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
