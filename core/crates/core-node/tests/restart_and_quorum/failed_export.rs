//! A watcher burst names its files once. When the store refuses the export, those files must
//! still reach the log with the next burst, even though that burst names other files.

use std::sync::atomic::AtomicUsize;

use core_log::payload::Payload;
use core_projection::layout::ConversationKey;
use core_store::StoreError;

use super::*;

/// Refuses the executor's writes while `refuse` is set, and counts the refusals.
#[derive(Default)]
struct RefusingStore {
    inner: MemoryStore,
    refuse: AtomicBool,
    refused: AtomicUsize,
    refuse_once: AtomicBool,
    refuse_read: AtomicBool,
}

impl Store for RefusingStore {
    fn read<T, E: From<StoreError>>(
        &self,
        f: impl FnOnce(&dyn core_store::Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        if std::any::type_name::<E>() == std::any::type_name::<core_log::LogError>()
            && self.refuse_read.swap(false, Ordering::SeqCst)
        {
            return Err(StoreError::Corrupt("reseed read refused".into()).into());
        }
        self.inner.read(f)
    }

    fn write<T, E: From<StoreError>>(
        &self,
        f: impl FnOnce(&mut dyn core_store::Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        let executor = std::any::type_name::<E>() == std::any::type_name::<NodeError>();
        if executor && self.refuse_once.swap(false, Ordering::SeqCst) {
            self.refuse_read.store(true, Ordering::SeqCst);
            return Err(StoreError::Corrupt("one export write refused".into()).into());
        }
        if executor && self.refuse.load(Ordering::SeqCst) {
            self.refused.fetch_add(1, Ordering::SeqCst);
            return Err(StoreError::Corrupt("refused by the test".into()).into());
        }
        self.inner.write(f)
    }

    fn bindings(&self) -> &dyn core_store::BindingsStore {
        self.inner.bindings()
    }

    fn schema_version(&self) -> u32 {
        self.inner.schema_version()
    }
}

/// The files the agent's log holds content for.
fn exported(store: &RefusingStore, agent: &AgentId) -> BTreeSet<String> {
    log_payloads(store, agent)
        .into_iter()
        .filter_map(|(_, payload)| match payload {
            Payload::FilePut { path, .. } => Some(path),
            _ => None,
        })
        .collect()
}

fn log_payloads(store: &RefusingStore, agent: &AgentId) -> Vec<(u64, Payload)> {
    let log_id = core_log::hashes::log_id(agent);
    store
        .read(|txn| {
            let mut payloads = Vec::new();
            for seq in 0.. {
                let entries = txn.entries_at(&log_id, seq)?;
                if entries.is_empty() {
                    break;
                }
                payloads.extend(decode_payloads(txn, entries, seq)?);
            }
            Ok::<_, StoreError>(payloads)
        })
        .expect("read log")
}

fn decode_payloads(
    txn: &dyn core_store::Txn,
    entries: Vec<core_store::StoredEntry>,
    seq: u64,
) -> Result<Vec<(u64, Payload)>, StoreError> {
    entries
        .into_iter()
        .map(|entry| {
            let bytes = txn.blob(&entry.payload_hash)?.expect("payload");
            Ok((seq, Payload::decode(entry.kind, &bytes).expect("decode")))
        })
        .collect()
}

fn notify(backend: &std::path::Path, path: &str) {
    assert!(core_projection::testing::inject_watch_change(
        backend,
        core_projection::Change::Paths(vec![path.into()]),
    ));
}

async fn eventually(what: &str, mut done: impl FnMut() -> bool) {
    tokio::time::timeout(Duration::from_secs(10), async {
        while !done() {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap_or_else(|_| panic!("timed out: {what}"));
}

struct Fixture {
    _root: tempfile::TempDir,
    backend: std::path::PathBuf,
    store: Arc<RefusingStore>,
    node: Node<RefusingStore>,
    agent: AgentId,
    lost: String,
    next: String,
}

impl Fixture {
    async fn new() -> Self {
        let root = tempfile::tempdir().expect("test root");
        let (constellation, ops) = membership(None);
        let backend = root.path().join("backend");
        let agent = AgentId::new("refused-export");
        let transcript =
            |key: ConversationKey| format!("conversations/{}/messages.jsonl", key.dir_name());
        let lost = transcript(ConversationKey::Default {
            agent: agent.as_str().into(),
        });
        let other = ConversationKey::Conversation {
            id: "conv-other".into(),
        };
        let record = format!("conversations/{}/conversation.json", other.dir_name());
        let next = transcript(other);
        // Both directories exist before the watcher starts, so each write is one file event.
        for path in [&lost, &next] {
            std::fs::create_dir_all(layout::to_native(&backend, path).parent().expect("parent"))
                .expect("conversation directory");
        }
        let owner = format!(
            "{{\"id\":\"conv-other\",\"agent_id\":\"{}\"}}",
            agent.as_str()
        );
        write_file(&backend, &record, owner.as_bytes()).expect("record");

        let mut config = NodeConfig::new(
            Arc::new(key(1)),
            backend.clone(),
            root.path().join("data"),
            constellation,
            ops,
        );
        config.watch_debounce = Duration::from_hours(1);
        core_projection::testing::set_sweep_interval(backend.clone(), 3_600_000);
        core_projection::testing::control_watch_changes(backend.clone());
        let network = InProcessNetwork::new();
        let store = Arc::new(RefusingStore::default());
        let node = Node::start(
            config,
            Arc::clone(&store),
            Arc::new(network.carrier(VerifiedPeer::Node(id(1)))),
            Arc::new(FakeHost::default()),
        )
        .await
        .expect("start node");
        node.create_agent(&agent).await.expect("create agent");
        Self {
            _root: root,
            backend,
            store,
            node,
            agent,
            lost,
            next,
        }
    }
}

#[tokio::test]
async fn files_of_a_refused_export_reach_the_log_with_the_next_burst() {
    let Fixture {
        _root,
        backend,
        store,
        node,
        agent,
        lost,
        next,
    } = Fixture::new().await;

    store.refuse.store(true, Ordering::SeqCst);
    write_file(&backend, &lost, b"{\"text\":\"lost\"}\n").expect("lost");
    notify(&backend, &lost);
    // The burst's own export, then its full retry.
    eventually("both refusals", || {
        store.refused.load(Ordering::SeqCst) >= 2
    })
    .await;
    // No platform events are delivered; the next command runs after this burst.
    store.refuse.store(false, Ordering::SeqCst);
    assert!(!exported(&store, &agent).contains(&lost));

    write_file(&backend, &next, b"{\"text\":\"next\"}\n").expect("next");
    notify(&backend, &next);
    eventually("the next burst", || {
        exported(&store, &agent).contains(&next)
    })
    .await;
    assert!(exported(&store, &agent).contains(&lost));
    node.shutdown().await;
}

#[tokio::test]
async fn failed_reseed_does_not_hide_a_refused_export() {
    let Fixture {
        _root,
        backend,
        store,
        node,
        agent,
        lost,
        ..
    } = Fixture::new().await;

    write_file(&backend, &lost, b"{\"text\":\"lost\"}\n").expect("lost");
    store.refuse_once.store(true, Ordering::SeqCst);
    let handle = node.agent(&agent);
    let error = handle.checkpoint().await.expect_err("refused recovery");
    assert!(error.to_string().contains("reseed read refused"), "{error}");
    assert!(!exported(&store, &agent).contains(&lost));
    handle.flush().await.expect("retry flush");
    assert!(exported(&store, &agent).contains(&lost));
    node.shutdown().await;
}

#[tokio::test]
async fn periodic_checkpoint_repairs_out_of_step_exporter_without_pending_paths() {
    let Fixture {
        _root,
        backend,
        store,
        node,
        agent,
        lost,
        ..
    } = Fixture::new().await;

    write_file(&backend, &lost, b"{\"text\":\"lost\"}\n").expect("lost");
    store.refuse_once.store(true, Ordering::SeqCst);
    let handle = node.agent(&agent);
    let error = handle.checkpoint().await.expect_err("refused recovery");
    assert!(error.to_string().contains("reseed read refused"), "{error}");
    assert!(!exported(&store, &agent).contains(&lost));
    assert_eq!(export_positions(&store, &agent, &lost).1.len(), 1);
    for seq in 1..=500 {
        handle
            .append_feed(core_node::FeedEntry {
                conversation_id: core_proto::ConversationId::new("refused-export"),
                turn: format!("turn-{seq}"),
                kind: "turn_closed".into(),
                entry: br#"{"type":"turn_closed"}"#.to_vec(),
                replaces_feed_seq: None,
            })
            .await
            .expect("append feed");
    }
    eventually("periodic checkpoint", || {
        let (file, checkpoints) = export_positions(&store, &agent, &lost);
        checkpoints.len() > 1 && {
            assert!(
                file.is_some_and(|seq| seq < checkpoints[1]),
                "periodic checkpoint preceded file export"
            );
            true
        }
    })
    .await;
    node.shutdown().await;
}

fn export_positions(store: &RefusingStore, agent: &AgentId, path: &str) -> (Option<u64>, Vec<u64>) {
    let mut file = None;
    let mut checkpoints = Vec::new();
    for (seq, payload) in log_payloads(store, agent) {
        match payload {
            Payload::FilePut { path: exported, .. } if exported == path => file = Some(seq),
            Payload::Checkpoint(_) => checkpoints.push(seq),
            _ => {}
        }
    }
    (file, checkpoints)
}
