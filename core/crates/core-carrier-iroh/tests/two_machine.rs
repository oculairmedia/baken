//! Networked binds: addresses on an unspecified bind, a bare NodeId failing between loopback
//! endpoints, and the two-machine check.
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
        idle_timeout: None,
    };
    IrohNode::bind(config, protocols).await.expect("bind")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn loopback_traffic_is_cumulative_across_carriers_of_one_endpoint() {
    let node = bind("127.0.0.1:0", &[], health_node(Some(TOKEN.into()))).await;
    let shell = bind("127.0.0.1:0", &[], Protocols::none()).await;
    let carrier = shell.carrier();
    let before = carrier.endpoint_counters().expect("shell counters");
    assert_eq!(before.node_id, shell.id());
    let startup = uuid::Uuid::parse_str(&before.startup_id).expect("startup id");
    assert_eq!(startup.get_version(), Some(uuid::Version::Random));
    assert_eq!(before.startup_id, startup.hyphenated().to_string());
    let serving = node.carrier().endpoint_counters().expect("node counters");
    assert_ne!(serving.startup_id, before.startup_id);
    let mut sent = before.bytes_sent;
    for _ in 0..2 {
        auth_and_health(&carrier, &node.addr(), TOKEN)
            .await
            .expect("loopback health check");
        let after = shell.carrier().endpoint_counters().expect("new handle");
        assert_eq!(after.startup_id, before.startup_id);
        assert!(after.bytes_sent > sent);
        sent = after.bytes_sent;
    }
    assert!(
        node.carrier()
            .endpoint_counters()
            .expect("node replies")
            .bytes_sent
            > serving.bytes_sent
    );
    shell.shutdown().await;
    node.shutdown().await;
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
async fn a_loopback_endpoint_cannot_be_dialled_by_a_bare_node_id() {
    // Loopback endpoints neither announce nor resolve on the LAN.
    let node = bind("127.0.0.1:0", &[], health_node(None)).await;
    let shell = bind("127.0.0.1:0", &[], Protocols::none()).await;
    let bare = NodeAddr::new(node.id());
    let dialed = shell
        .carrier()
        .dial(&bare, core_proto::alpn::Alpn::AppServer.as_bytes())
        .await;
    assert!(
        matches!(dialed, Err(CarrierError::Unreachable(_))),
        "a bare NodeId between loopback endpoints is unreachable"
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
    if !target.direct.is_empty() || target.relay.is_some() {
        let by_address = dial_from_a_fresh_endpoint(&target, &token).await;
        by_address.expect("by address");
    }
    let by_id = dial_from_a_fresh_endpoint(&NodeAddr::new(target.id), &token).await;
    by_id.expect("by NodeId alone, through address lookup");
}

/// One check from a new dialler, so the NodeId-only check cannot reuse the address an earlier
/// check's endpoint learned and has to go through the address lookup.
async fn dial_from_a_fresh_endpoint(target: &NodeAddr, token: &str) -> Result<(), String> {
    let relays: &[&str] = if std::env::var("BAKEN_TWO_MACHINE_LAN_ONLY").as_deref() == Ok("1") {
        &[NO_RELAYS]
    } else {
        &[]
    };
    let dialler = bind("0.0.0.0:0", relays, Protocols::none()).await;
    let outcome = auth_and_health(&dialler.carrier(), target, token).await;
    dialler.shutdown().await;
    outcome
}
