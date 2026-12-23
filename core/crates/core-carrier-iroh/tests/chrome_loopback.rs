//! Run with the sibling core-wasm crate's chrome-loopback.sh script.
use std::{net::Ipv4Addr, process::Command, time::Duration};

use core_carrier::{
    AcceptedLink, AppClose, Carrier, Frame, LinkClosure, NodeAddr, ProtocolHandler, Protocols,
    StreamLink,
};
use core_carrier_iroh::{IrohConfig, IrohNode};
use core_proto::alpn::Alpn;
use iroh_relay::server::{RelayConfig, Server, ServerConfig};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    sync::mpsc,
};

struct Peer(mpsc::UnboundedSender<&'static str>);

#[async_trait::async_trait]
impl ProtocolHandler for Peer {
    async fn serve(&self, mut session: AcceptedLink) {
        let auth = session.control.recv().await.unwrap();
        assert_eq!(auth.as_str(), r#"{"type":"auth"}"#);
        self.0.send("auth").unwrap();
        session.link.on_peer_capabilities(&["frame_part".into()]);
        session
            .link
            .send_control(Frame::new(
                r#"{"type":"auth_response","success":true,"capabilities":["frame_part"]}"#,
            ))
            .await
            .unwrap();
        session.link.push(Frame::new("initial push")).await.unwrap();
        let bulk = session.link.clone();
        let flood = tokio::spawn(async move {
            for _ in 0..256 {
                if bulk.push(Frame::new("x".repeat(65536))).await.is_err() {
                    break;
                }
            }
        });
        let mut call = session.calls.accept().await.unwrap();
        assert_eq!(call.source.recv().await.unwrap().as_str(), "call");
        call.sink.send(Frame::new("response")).await.unwrap();
        call.sink.finish().await.unwrap();
        self.0.send("call").unwrap();
        assert_eq!(session.control.recv().await.unwrap().len(), 1_048_577);
        self.0.send("large").unwrap();
        assert_eq!(session.control.recv().await.unwrap().as_str(), "ping");
        session.link.send_control(Frame::new("pong")).await.unwrap();
        self.0.send("pong").unwrap();
        session.link.closed().await;
        flood.abort();
        self.0.send("closed").unwrap();
    }
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "requires headless Chrome and optimized loopback-proof WASM"]
async fn chrome_loopback() {
    let mut config = ServerConfig::default();
    config.relay = Some(RelayConfig::new((Ipv4Addr::LOCALHOST, 0)));
    let relay = Server::spawn(config).await.unwrap();
    let port = relay.http_addr().unwrap().port();
    let mut config = IrohConfig::loopback([43; 32]);
    config.relays = vec![format!("http://127.0.0.1:{port}")];
    let (tx, mut events) = mpsc::unbounded_channel();
    let node = IrohNode::bind(
        config,
        Protocols::builder()
            .accept(Alpn::AppServer.as_bytes(), Peer(tx))
            .build(),
    )
    .await
    .unwrap();
    let html = std::env::var("LOOPBACK_HTML").unwrap();
    let url = format!("file://{html}#{}:{port}", node.id());
    let chrome = tokio::task::spawn_blocking(move || {
        Command::new("timeout")
            .args([
                "40s",
                "google-chrome",
                "--enable-logging=stderr",
                "--headless",
                "--no-sandbox",
                "--disable-background-networking",
                "--allow-file-access-from-files",
                &url,
            ])
            .output()
            .unwrap()
    });
    for event in ["auth", "call", "large", "pong", "closed"] {
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(3), events.recv())
                .await
                .unwrap(),
            Some(event)
        );
    }
    tokio::time::timeout(Duration::from_secs(15), prove_join(&node, port))
        .await
        .unwrap();
    let result = tokio::time::timeout(Duration::from_secs(45), chrome)
        .await
        .unwrap()
        .unwrap();
    let log = String::from_utf8_lossy(&result.stderr);
    assert!(log.contains("\"PROOF_OK\""), "{log}");
    node.shutdown().await;
}

async fn dial_join(node: &IrohNode, port: u16) -> StreamLink {
    let mut addr = NodeAddr::new(core_carrier_iroh::node_id_of_secret(&[44; 32]));
    addr.relay = Some(format!("http://127.0.0.1:{port}"));
    loop {
        let dial = node.carrier();
        let attempt = dial.dial_stream(&addr, b"meridian/join/1");
        if let Ok(Ok(link)) = tokio::time::timeout(Duration::from_secs(1), attempt).await {
            return link;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

async fn prove_join(node: &IrohNode, port: u16) {
    let mut join = dial_join(node, port).await;
    join.stream.write_all(b"\0\0\0\x07welcome").await.unwrap();
    let mut ack = [0; 7];
    join.stream.read_exact(&mut ack).await.unwrap();
    assert_eq!(&ack, b"\0\0\0\x03ack");
    join.stream.write_all(b"\0\0\0\x07release").await.unwrap();
    assert_eq!(
        join.control.closed().await,
        LinkClosure::App(AppClose::new(0, "join closed"))
    );
    let mut confirmation = dial_join(node, port).await;
    confirmation
        .stream
        .write_all(b"\0\0\0\x06closed")
        .await
        .unwrap();
    confirmation.control.closed().await;
}
