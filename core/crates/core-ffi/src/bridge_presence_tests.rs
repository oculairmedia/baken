//! Tests: presence-v1 over the exported surface. Two members on one in-process network: before they
//! connect neither lists the other; once A dials B both list each other online; when B stops, A's
//! view flips B offline with a last-seen time no earlier than when it came online, in one update
//! per transition.

use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use super::{Hooks, IdleHost, constellation, eventually, options};
use crate::{
    CoreError, CoreNode, InProcessNetwork, PeerPresence, PlatformHooks, PresenceListener, Transport,
};

struct Presences(Mutex<Sender<Vec<PeerPresence>>>);

impl PresenceListener for Presences {
    fn on_presence(&self, peers: Vec<PeerPresence>) {
        let _ = self
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .send(peers);
    }
}

/// The first presence view on `views` that `accept` takes.
fn await_presence(
    views: &Receiver<Vec<PeerPresence>>,
    accept: impl Fn(&[PeerPresence]) -> bool,
) -> Vec<PeerPresence> {
    loop {
        let view = views
            .recv_timeout(Duration::from_secs(20))
            .expect("a presence view in time");
        if accept(&view) {
            return view;
        }
    }
}

/// The view a node holds of the single peer `node_id`.
fn only(node_id: &str, online: bool, last_seen_ms: u64) -> Vec<PeerPresence> {
    vec![PeerPresence {
        node_id: node_id.to_owned(),
        online,
        last_seen_ms: Some(last_seen_ms),
    }]
}

/// The last-seen time of the single peer in `view`.
fn seen(view: &[PeerPresence]) -> u64 {
    view.first()
        .and_then(|peer| peer.last_seen_ms)
        .expect("a time")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn presence_flips_online_on_connect_and_offline_when_the_peer_stops() {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let node = |name: &str, seed: u8| {
        CoreNode::new(
            options(
                &dir.path().join(name),
                &constellation.id,
                vec![constellation.genesis.clone(), constellation.add.clone()],
            ),
            Transport::InProcess {
                network: Arc::clone(&network),
            },
            Arc::new(IdleHost),
            Hooks::new(seed) as Arc<dyn PlatformHooks>,
        )
        .expect("node")
    };
    let a = node("a", 1);
    let b = node("b", 2);
    assert!(matches!(a.presence(), Err(CoreError::NotRunning)));
    let id_a = a.start().await.expect("start a");
    let id_b = b.start().await.expect("start b");
    assert_eq!(
        a.presence().expect("presence"),
        Vec::new(),
        "no session yet"
    );

    let (sender, views) = channel();
    let stream = a
        .subscribe_presence(Arc::new(Presences(Mutex::new(sender))))
        .expect("subscribe");
    assert_eq!(await_presence(&views, |_| true), Vec::new());

    a.connect(b.address().expect("address"))
        .await
        .expect("connect");
    let online = await_presence(&views, |view| !view.is_empty());
    let came = seen(&online);
    assert_eq!(online, only(&id_b, true, came));
    eventually("B lists A online", || {
        let view = b.presence().expect("presence");
        let expected = id_a.clone();
        async move {
            view.iter()
                .any(|peer| peer.node_id == expected && peer.online)
        }
    })
    .await;

    b.stop().await.expect("stop b");
    let offline = tokio::task::spawn_blocking(move || {
        await_presence(&views, |view| view.iter().any(|peer| !peer.online))
    })
    .await
    .expect("views");
    let went = seen(&offline);
    assert!(went >= came, "went offline at {went}, before {came}");
    assert_eq!(offline, only(&id_b, false, went));
    assert_eq!(a.presence().expect("presence"), offline);
    stream.cancel();
    a.stop().await.expect("stop a");
}
