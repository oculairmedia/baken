//! Starts a standalone node on a caller-provided store.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;

use core_carrier::VerifiedPeer;
use core_carrier::in_process::InProcessNetwork;
use core_membership::{CatalogRoot, Op, OpHeader, OpPayload, Preset, SignedOp};
use core_node::{Node, NodeConfig, NodeError};
use core_proto::crypto::NodeKey;
use core_store::MemoryStore;

use super::idle_host::IdleHost;

pub(super) fn key(n: u8) -> NodeKey {
    NodeKey::from_seed(&[n; 32])
}

/// Node `n`'s genesis: a constellation of its own.
pub(super) fn genesis(n: u8) -> SignedOp {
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
pub(super) async fn start_on(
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
