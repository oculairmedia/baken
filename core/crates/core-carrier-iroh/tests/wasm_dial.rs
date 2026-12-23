//! Exercise dial setup and cleanup without a Tokio runtime or external relay.
#![cfg(all(target_family = "wasm", target_os = "unknown"))]

use std::time::Duration;

use core_carrier::runtime::{spawn, timeout};
use core_carrier::{Carrier, NodeAddr, Protocols};
use core_carrier_iroh::{IrohConfig, IrohNode, NO_RELAYS, node_id_of_secret};
use core_proto::alpn::Alpn;
use wasm_bindgen_test::wasm_bindgen_test;

#[wasm_bindgen_test]
async fn dial_with_no_transport_fails_without_a_tokio_runtime() {
    timeout(
        Duration::from_secs(5),
        spawn(async {
            let mut config = IrohConfig::loopback([1; 32]);
            config.relays = vec![NO_RELAYS.to_owned()];
            let node = IrohNode::bind(config, Protocols::builder().build())
                .await
                .expect("bind dial-only endpoint");
            let addr = NodeAddr::new(node_id_of_secret(&[2; 32]));
            let result = node.carrier().dial(&addr, Alpn::AppServer.as_bytes()).await;
            assert!(result.is_err(), "no address or relay is configured");
            node.shutdown().await;
        }),
    )
    .await
    .expect("dial test timed out")
    .expect("dial task failed");
}
