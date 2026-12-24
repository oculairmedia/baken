use super::*;
use crate::{DesktopLinkEvent as Event, PeerAddress};
use std::net::UdpSocket;

fn address() -> String {
    let ip = std::env::var("BAKEN_TEST_DIRECT_IP").unwrap_or_else(|_| "127.0.0.1".into());
    UdpSocket::bind(format!("{ip}:0"))
        .expect("bind")
        .local_addr()
        .expect("local")
        .to_string()
}
fn peer(seed: u8, socket: &str) -> PeerAddress {
    PeerAddress {
        node_id: node_id_of_secret_key(vec![seed; 32]).expect("peer"),
        direct: vec![socket.to_owned()],
        relay: None,
    }
}
async fn event(node: &CoreNode, session: &str) -> Option<Event> {
    tokio::time::timeout(
        Duration::from_secs(15),
        node.next_desktop_event(session.to_owned()),
    )
    .await
    .expect("event timeout")
    .expect("event")
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn desktop_direct_generation() {
    let group = constellation();
    let dir = tempfile::tempdir().expect("dir");
    let a = address();
    let b = address();
    let session = "1".repeat(32);
    let add = "2".repeat(64);
    let make = |seed, bind_addr| {
        CoreNode::new(
            options(
                &dir.path().join(format!("node-{seed}")),
                &group.id,
                vec![group.genesis.clone(), group.add.clone()],
            ),
            Transport::Iroh {
                bind_addr,
                relays: vec![],
            },
            Arc::new(IdleHost),
            Hooks::new(seed),
        )
        .expect("node")
    };
    let host = make(1, a.clone());
    let pc = make(2, b.clone());
    host.start_desktop(peer(2, &b), session.clone(), add.clone(), false)
        .await
        .expect("accept");
    assert!(host.authorize_desktop(session.clone()).is_err());
    assert!(host.connect(peer(2, &b)).await.is_err());
    pc.start_desktop(peer(1, &a), session.clone(), add.clone(), true)
        .await
        .expect("dial");
    for node in [&host, &pc] {
        assert_eq!(event(node, &session).await, Some(Event::Matched));
    }
    assert!(host.connect(peer(2, &b)).await.is_err());
    for node in [&host, &pc] {
        node.authorize_desktop(session.clone()).expect("authorize");
    }
    assert!(host.connect(peer(1, &b)).await.is_err());
    assert!(host.connect(peer(2, &a)).await.is_err());
    host.connect(peer(2, &b)).await.expect("connect");
    pc.end_desktop(session.clone()).expect("end");
    for node in [&pc, &host] {
        assert_eq!(event(node, &session).await, Some(Event::Disconnected));
        assert_eq!(event(node, &session).await, None);
        assert!(node.authorize_desktop(session.clone()).is_err());
        node.stop().await.expect("stop");
    }
    assert!(
        host.start_desktop(peer(2, &b), session, add, false)
            .await
            .is_err()
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn desktop_reconnect() {
    let group = constellation();
    let dir = tempfile::tempdir().expect("dir");
    let a = address();
    let b = address();
    let session = "1".repeat(32);
    let add = "2".repeat(64);
    let make = |seed, bind_addr| {
        CoreNode::new(
            options(
                &dir.path().join(format!("node-{seed}")),
                &group.id,
                vec![group.genesis.clone(), group.add.clone()],
            ),
            Transport::Iroh {
                bind_addr,
                relays: vec![],
            },
            Arc::new(ReadyHost::default()),
            Hooks::new(seed),
        )
        .expect("node")
    };
    let host = make(1, a.clone());
    let pc = make(2, b.clone());
    host.start_desktop(peer(2, &b), session.clone(), add.clone(), false)
        .await
        .expect("accept");
    assert!(host.authorize_desktop(session.clone()).is_err());
    assert!(host.connect(peer(2, &b)).await.is_err());
    pc.start_desktop(peer(1, &a), session.clone(), add.clone(), true)
        .await
        .expect("dial");
    for node in [&host, &pc] {
        assert_eq!(event(node, &session).await, Some(Event::Matched));
    }
    assert!(host.connect(peer(2, &b)).await.is_err());
    for node in [&host, &pc] {
        node.authorize_desktop(session.clone()).expect("authorize");
    }
    let agent = "agent-test".to_string();
    host.create_agent(agent.clone()).await.expect("create");
    assert!(
        host.set_desktop_readiness(agent.clone(), session.clone(), "ready".into())
            .is_err()
    );
    assert!(
        host.set_desktop_readiness("unknown".into(), session.clone(), "READY".into())
            .is_err()
    );
    host.set_desktop_readiness(agent.clone(), session.clone(), "READY".into())
        .expect("ready");
    for node in [&host, &pc] {
        node.stop().await.expect("stop");
    }
    let fresh = "3".repeat(32);
    host.start_desktop(peer(2, &b), fresh.clone(), add.clone(), false)
        .await
        .expect("accept");
    pc.start_desktop(peer(1, &a), fresh.clone(), add, true)
        .await
        .expect("dial");
    for node in [&host, &pc] {
        assert_eq!(event(node, &fresh).await, Some(Event::Matched));
        node.authorize_desktop(fresh.clone()).expect("authorize");
    }
    assert!(
        host.set_desktop_readiness(agent.clone(), session, "READY".into())
            .is_err()
    );
    host.set_desktop_readiness(agent, fresh, "READY".into())
        .expect("fresh");
    for node in [&host, &pc] {
        node.stop().await.expect("stop");
    }
}
