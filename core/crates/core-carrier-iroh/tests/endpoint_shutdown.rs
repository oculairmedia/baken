//! Remote endpoint shutdown (`Endpoint::close()` / `IrohNode::shutdown()`) emits QUIC
//! `ApplicationClosed(0, b"")`, which must surface to callers as `LinkClosure::Lost` rather than
//! looking like an orderly code-0 detach (`0 closed`).

use std::time::Duration;

use async_trait::async_trait;
use core_carrier::{
    AcceptedLink, AppClose, Carrier, LinkClosure, NodeAddr, ProtocolHandler, Protocols,
};
use core_carrier_iroh::{IrohConfig, IrohNode};

const TEST_ALPN: &[u8] = b"baken/test-shutdown/1";

struct HoldOpen;

#[async_trait]
impl ProtocolHandler for HoldOpen {
    async fn serve(&self, accepted: AcceptedLink) {
        let _ = accepted.link.closed().await;
    }
}

async fn loopback(protocols: Protocols) -> IrohNode {
    IrohNode::bind(
        IrohConfig::loopback(IrohConfig::random_secret_key()),
        protocols,
    )
    .await
    .expect("bind loopback endpoint")
}

#[tokio::test]
async fn remote_endpoint_shutdown_surfaces_as_lost() {
    let node = loopback(Protocols::builder().accept(TEST_ALPN, HoldOpen).build()).await;
    let shell = loopback(Protocols::none()).await;

    let dialed = shell
        .carrier()
        .dial(&node.addr(), TEST_ALPN)
        .await
        .expect("dial loopback node");

    // Shut down the remote endpoint without calling link.close(AppClose::closed()).
    node.shutdown().await;

    let closed = tokio::time::timeout(Duration::from_secs(5), dialed.link.closed())
        .await
        .expect("remote endpoint shutdown should close the link");
    assert_eq!(
        closed,
        LinkClosure::Lost,
        "peer endpoint shutdown must surface as LinkClosure::Lost, not App(0, \"\")"
    );

    shell.shutdown().await;
}

#[tokio::test]
async fn orderly_link_close_before_shutdown_stays_app_closed() {
    let node = loopback(Protocols::builder().accept(TEST_ALPN, HoldOpen).build()).await;
    let shell = loopback(Protocols::none()).await;

    let dialed = shell
        .carrier()
        .dial(&node.addr(), TEST_ALPN)
        .await
        .expect("dial loopback node");

    // Explicit orderly detach before endpoint teardown must remain App(0, "closed").
    dialed.link.close(AppClose::closed());
    assert_eq!(
        dialed.link.closed().await,
        LinkClosure::App(AppClose::closed())
    );

    node.shutdown().await;
    shell.shutdown().await;
}

struct Observe(tokio::sync::mpsc::UnboundedSender<NodeAddr>);

#[async_trait]
impl ProtocolHandler for Observe {
    async fn serve(&self, accepted: AcceptedLink) {
        let _ = self
            .0
            .send(accepted.link.remote_addr().expect("authenticated path"));
        let _ = accepted.link.closed().await;
    }
}

fn hold_open() -> Protocols {
    Protocols::builder().accept(TEST_ALPN, HoldOpen).build()
}

async fn reverse_dial_after_rebind(explicit_hint: bool) {
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
    let server = loopback(Protocols::builder().accept(TEST_ALPN, Observe(tx)).build()).await;
    let config = IrohConfig::loopback(IrohConfig::random_secret_key());
    let first = IrohNode::bind(config.clone(), hold_open())
        .await
        .expect("first bind");
    let _first_session = first
        .carrier()
        .dial(&server.addr(), TEST_ALPN)
        .await
        .expect("first session");
    let old = tokio::time::timeout(Duration::from_secs(3), rx.recv())
        .await
        .expect("first inbound session")
        .expect("first address");

    // Reserve a distinct port before releasing the old one, with the same node identity.
    let rebound = IrohNode::bind(config, hold_open()).await.expect("rebind");
    first.shutdown().await;
    let _session = rebound
        .carrier()
        .dial(&server.addr(), TEST_ALPN)
        .await
        .expect("new session");
    let fresh = tokio::time::timeout(Duration::from_secs(3), rx.recv())
        .await
        .expect("new inbound session")
        .expect("fresh address");
    assert_eq!(old.id, fresh.id);
    assert_ne!(old.direct, fresh.direct);
    assert_eq!(fresh.id, rebound.id());

    // Exercise ID-only resolution separately: a prior successful dial would prime Iroh.
    let target = if explicit_hint {
        fresh
    } else {
        NodeAddr::new(fresh.id)
    };
    let _reverse = tokio::time::timeout(
        Duration::from_secs(3),
        server.carrier().dial(&target, TEST_ALPN),
    )
    .await
    .expect("reverse dial did not stall on old path")
    .expect("dial new binding");
    server.shutdown().await;
    rebound.shutdown().await;
}

#[tokio::test]
async fn immediate_reverse_dial_after_member_rebind() {
    reverse_dial_after_rebind(true).await;
}

#[tokio::test]
async fn iroh_id_only_reverse_dial_after_member_rebind() {
    reverse_dial_after_rebind(false).await;
}

#[tokio::test]
async fn dials_with_dead_hint_in_either_position() {
    let server = loopback(hold_open()).await;
    // Keep the socket bound but silent, so the dead path cannot answer or be reused.
    let silent = std::net::UdpSocket::bind("127.0.0.1:0").expect("bind silent socket");
    for stale_first in [true, false] {
        let client = loopback(Protocols::none()).await;
        let mut target = server.addr();
        let stale = silent.local_addr().expect("silent address");
        if stale_first {
            target.direct.insert(0, stale);
        } else {
            target.direct.push(stale);
        }
        tokio::time::timeout(
            Duration::from_secs(3),
            client.carrier().dial(&target, TEST_ALPN),
        )
        .await
        .expect("dead hint must not block live hint")
        .expect("dial live member");
        client.shutdown().await;
    }
    server.shutdown().await;
}
