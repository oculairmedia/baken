//! Remote endpoint shutdown (`Endpoint::close()` / `IrohNode::shutdown()`) emits QUIC
//! `ApplicationClosed(0, b"")`, which must surface to callers as `LinkClosure::Lost` rather than
//! looking like an orderly code-0 detach (`0 closed`).

use std::time::Duration;

use async_trait::async_trait;
use core_carrier::{AcceptedLink, AppClose, Carrier, LinkClosure, ProtocolHandler, Protocols};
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
