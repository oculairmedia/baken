//! Tests: the node.info core binding over the exported surface. A running node signs its binding to
//! a shell endpoint with its own key, which verifies for that endpoint only; a stopped node and a
//! malformed endpoint id are refused.

use std::sync::Arc;

use core_node::binding::{CoreBinding as SignedBinding, verify_core_binding};
use core_proto::NodeId;
use core_proto::crypto::Signature;

use super::{Hooks, IdleHost, constellation, options};
use crate::{CoreBinding, CoreError, CoreNode, InProcessNetwork, PlatformHooks, Transport};

fn verified(binding: &CoreBinding, endpoint: &str) -> Option<String> {
    let bytes: [u8; 64] = hex::decode(&binding.signature)
        .expect("hex")
        .try_into()
        .expect("64 bytes");
    let signed = SignedBinding {
        core_node_id: binding.core_node_id.parse().expect("core id"),
        signature: Signature::from_bytes(bytes),
    };
    let endpoint: NodeId = endpoint.parse().expect("endpoint");
    verify_core_binding(&signed, &endpoint).map(|id| id.to_hex())
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_running_core_binds_its_own_id_to_the_endpoint_it_is_given() {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let node = CoreNode::new(
        options(
            dir.path(),
            &constellation.id,
            vec![constellation.genesis.clone()],
        ),
        Transport::InProcess {
            network: InProcessNetwork::new(),
        },
        Arc::new(IdleHost),
        Hooks::new(1) as Arc<dyn PlatformHooks>,
    )
    .expect("node");
    let shell = "ab".repeat(32);
    assert!(matches!(
        node.core_binding(shell.clone()),
        Err(CoreError::NotRunning)
    ));

    let id = node.start().await.expect("start");
    let binding = node.core_binding(shell.clone()).expect("binding");
    assert_eq!(binding.core_node_id, id);
    assert_eq!(binding.signature.len(), 128);
    assert_eq!(verified(&binding, &shell), Some(id));
    assert_eq!(verified(&binding, &"cd".repeat(32)), None);
    for bad in ["AB".repeat(32), "ab".repeat(31), "local-shell".to_owned()] {
        assert!(matches!(
            node.core_binding(bad),
            Err(CoreError::InvalidArgument { .. })
        ));
    }
    node.stop().await.expect("stop");
    assert!(matches!(
        node.core_binding(shell),
        Err(CoreError::NotRunning)
    ));
}
