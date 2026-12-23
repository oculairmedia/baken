use super::*;
use core_projection::testing::{count_transcript_opens, inject_watch_error, set_sweep_interval};
use std::sync::atomic::Ordering;

struct Fixture {
    _root: tempfile::TempDir,
    backend: std::path::PathBuf,
    node: Node<MemoryStore>,
    agent: AgentId,
}

impl Fixture {
    async fn start(interval: u64) -> Self {
        let root = tempfile::tempdir().unwrap();
        let backend = root.path().join("backend");
        std::fs::create_dir(&backend).unwrap();
        let (constellation, ops) = membership(None);
        let mut cfg = NodeConfig::new(
            Arc::new(key(1)),
            backend.clone(),
            root.path().join("data"),
            constellation,
            ops,
        );
        cfg.tick = Duration::from_millis(10);
        cfg.watch_debounce = Duration::from_hours(1);
        set_sweep_interval(backend.clone(), interval);
        let agent = AgentId::new("sweep-fixture");
        let network = InProcessNetwork::new();
        let node = Node::start(
            cfg,
            Arc::new(MemoryStore::new()),
            Arc::new(network.carrier(VerifiedPeer::Node(id(1)))),
            Arc::new(FakeHost::default()),
        )
        .await
        .unwrap();
        node.create_agent(&agent).await.unwrap();
        Self {
            _root: root,
            backend,
            node,
            agent,
        }
    }

    fn tip(&self) -> Pos {
        self.node.placement(&self.agent).unwrap().unwrap().tip
    }

    fn transcript(&self) -> String {
        let dir = layout::ConversationKey::Default {
            agent: self.agent.as_str().into(),
        }
        .dir_name();
        format!("conversations/{dir}/messages.jsonl")
    }

    async fn wait_for(&self, seq: u64) {
        tokio::time::timeout(Duration::from_secs(3), async {
            while self.tip().seq < seq {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .expect("signed log did not advance");
        assert_eq!(self.tip().seq, seq);
    }
}

#[tokio::test]
async fn first_sweep_repairs_change_and_deletion_without_watcher() {
    let f = Fixture::start(600).await;
    let initial = f.tip().seq;
    let transcript = f.transcript();
    write_file(&f.backend, &transcript, b"{}\n").unwrap();
    f.wait_for(initial + 1).await;
    let dir = layout::ConversationKey::Conversation {
        id: "vanishing".into(),
    }
    .dir_name();
    let record = format!("conversations/{dir}/conversation.json");
    let bytes = format!("{{\"agent_id\":\"{}\"}}", f.agent.as_str());
    write_file(&f.backend, &record, bytes.as_bytes()).unwrap();
    let before = f.tip().seq;
    f.wait_for(before + 1).await;
    write_file(&f.backend, &transcript, b"{\"changed\":true}\n").unwrap();
    std::fs::remove_dir_all(f.backend.join("conversations").join(dir)).unwrap();
    f.wait_for(before + 3).await;
    f.node.shutdown().await;
}

#[tokio::test]
async fn watcher_error_reconciles_once_even_with_sweeps_and_checkpoint() {
    let f = Fixture::start(100).await;
    write_file(&f.backend, &f.transcript(), b"{}\n").unwrap();
    f.node.agent(&f.agent).checkpoint().await.unwrap();
    tokio::time::sleep(Duration::from_millis(250)).await;
    let opens = count_transcript_opens(f.backend.clone());
    assert!(inject_watch_error(&f.backend));
    let handle = f.node.agent(&f.agent);
    let seq = f.tip().seq;
    for n in 0..500 {
        handle
            .append_feed(core_node::FeedEntry {
                conversation_id: core_proto::ConversationId::new("sweep-fixture"),
                turn: format!("turn-{n}"),
                kind: "turn_closed".into(),
                entry: br#"{"type":"turn_closed"}"#.to_vec(),
                replaces_feed_seq: None,
            })
            .await
            .unwrap();
    }
    f.wait_for(seq + 501).await;
    tokio::time::sleep(Duration::from_millis(350)).await;
    assert_eq!(opens.load(Ordering::Relaxed), 1);
    f.node.shutdown().await;
}

#[tokio::test]
async fn idle_tip_does_not_change_over_checkpoint_interval() {
    let f = Fixture::start(60_000).await;
    let initial = f.tip();
    tokio::time::pause();
    for _ in 0..12 {
        tokio::time::advance(Duration::from_mins(1)).await;
        tokio::task::yield_now().await;
    }
    assert_eq!(f.tip(), initial);
    tokio::time::resume();
    f.node.shutdown().await;
}
