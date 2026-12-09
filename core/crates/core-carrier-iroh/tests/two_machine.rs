//! Networked binds: addresses on an unspecified bind, discovery staying off on loopback, and the
//! two-machine check.
//!
//! The first tests need no internet: two endpoints in this process bind `0.0.0.0` with relays
//! off and connect over the interface addresses `addr()` returns. The two-machine test is skipped
//! unless `BAKEN_TWO_MACHINE_PEER` holds the peer text a remote `two_machine serve` printed
//! (`<hex>` alone, or `<hex>@<ip:port>,...|<relay>`); `BAKEN_TWO_MACHINE_TOKEN` overrides the
//! token. How to run it is in `docs/reference/contracts/node-carrier/rust-carrier-notes-v1.md`.

mod support;

use core_carrier::{Carrier, CarrierError, NodeAddr, Protocols};
use core_carrier_iroh::{IrohConfig, IrohNode, NO_RELAYS};
use support::two_machine::{auth_and_health, health_node, parse_peer};

const PEER_ENV: &str = "BAKEN_TWO_MACHINE_PEER";
const TOKEN_ENV: &str = "BAKEN_TWO_MACHINE_TOKEN";
const TOKEN: &str = "baken-two-machine-token";

async fn bind(bind: &str, relays: &[&str], protocols: Protocols) -> IrohNode {
    let config = IrohConfig {
        secret_key: IrohConfig::random_secret_key(),
        bind: bind.parse().expect("a socket address"),
        relays: relays.iter().map(|relay| (*relay).to_owned()).collect(),
    };
    IrohNode::bind(config, protocols).await.expect("bind")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_unspecified_bind_reports_interface_addresses_and_is_dialled_over_them() {
    let node = bind("0.0.0.0:0", &[NO_RELAYS], health_node(Some(TOKEN.into()))).await;
    let shell = bind("0.0.0.0:0", &[NO_RELAYS], Protocols::none()).await;
    let addr = node.addr();
    assert!(!addr.direct.is_empty(), "direct addresses: {addr:?}");
    assert!(
        addr.direct
            .iter()
            .all(|socket| !socket.ip().is_unspecified()),
        "no unspecified address: {addr:?}"
    );
    assert_eq!(addr.relay, None, "relays are off: {addr:?}");
    auth_and_health(&shell.carrier(), &addr, TOKEN)
        .await
        .expect("auth and health.check over the interface addresses");
    shell.shutdown().await;
    node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_loopback_endpoint_has_no_address_lookup_so_a_bare_node_id_is_unreachable() {
    let node = bind("127.0.0.1:0", &[], health_node(None)).await;
    let shell = bind("127.0.0.1:0", &[], Protocols::none()).await;
    let bare = NodeAddr::new(node.id());
    let dialed = shell
        .carrier()
        .dial(&bare, core_proto::alpn::Alpn::AppServer.as_bytes())
        .await;
    assert!(
        matches!(dialed, Err(CarrierError::Unreachable(_))),
        "a loopback endpoint does not look addresses up"
    );
    assert_eq!(node.addr().relay, None, "no relay on loopback");
    shell.shutdown().await;
    node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_remote_node_answers_by_address_and_by_node_id_alone() {
    let Ok(peer) = std::env::var(PEER_ENV) else {
        eprintln!(
            "skipped: set {PEER_ENV} to the BAKEN_PEER line a remote `two_machine serve` printed"
        );
        return;
    };
    let token = std::env::var(TOKEN_ENV).unwrap_or_else(|_| TOKEN.to_owned());
    let target = parse_peer(&peer).expect("peer text");
    let dialler = bind("0.0.0.0:0", &[], Protocols::none()).await;
    let carrier = dialler.carrier();
    if !target.direct.is_empty() || target.relay.is_some() {
        auth_and_health(&carrier, &target, &token)
            .await
            .expect("by address");
    }
    auth_and_health(&carrier, &NodeAddr::new(target.id), &token)
        .await
        .expect("by NodeId alone, through address lookup");
    dialler.shutdown().await;
}
