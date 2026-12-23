//! A watcher burst names its files once. When the store refuses the export, those files must
//! still reach the log with the next burst, even though that burst names other files.

use std::sync::atomic::AtomicUsize;

use core_log::payload::Payload;
use core_projection::layout::ConversationKey;
use core_store::StoreError;

use super::*;

const DEBOUNCE: Duration = Duration::from_millis(50);

/// Refuses the executor's writes while `refuse` is set, and counts the refusals.
#[derive(Default)]
struct RefusingStore {
    inner: MemoryStore,
    refuse: AtomicBool,
    refused: AtomicUsize,
}

impl Store for RefusingStore {
    fn read<T, E: From<StoreError>>(
        &self,
        f: impl FnOnce(&dyn core_store::Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        self.inner.read(f)
    }

    fn write<T, E: From<StoreError>>(
        &self,
        f: impl FnOnce(&mut dyn core_store::Txn) -> Result<T, E>,
    ) -> Result<T, E> {
        let executor = std::any::type_name::<E>() == std::any::type_name::<NodeError>();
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
    let log_id = core_log::hashes::log_id(agent);
    store
        .read(|txn| {
            let mut paths = BTreeSet::new();
            for seq in 0.. {
                let entries = txn.entries_at(&log_id, seq)?;
                if entries.is_empty() {
                    break;
                }
                collect_exported_paths(txn, entries, &mut paths)?;
            }
            Ok::<_, StoreError>(paths)
        })
        .expect("read log")
}

fn collect_exported_paths(
    txn: &dyn core_store::Txn,
    entries: Vec<core_store::StoredEntry>,
    paths: &mut BTreeSet<String>,
) -> Result<(), StoreError> {
    for entry in entries {
        let bytes = txn.blob(&entry.payload_hash)?.expect("payload");
        if let Payload::FilePut { path, .. } = Payload::decode(entry.kind, &bytes).expect("decode")
        {
            paths.insert(path);
        }
    }
    Ok(())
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

#[tokio::test]
async fn files_of_a_refused_export_reach_the_log_with_the_next_burst() {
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
    config.watch_debounce = DEBOUNCE;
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

    store.refuse.store(true, Ordering::SeqCst);
    write_file(&backend, &lost, b"{\"text\":\"lost\"}\n").expect("lost");
    // The burst's own export, then its full retry.
    eventually("both refusals", || {
        store.refused.load(Ordering::SeqCst) >= 2
    })
    .await;
    // Let any trailing event of the same write be refused too.
    tokio::time::sleep(DEBOUNCE * 4).await;
    store.refuse.store(false, Ordering::SeqCst);
    assert!(!exported(&store, &agent).contains(&lost));

    write_file(&backend, &next, b"{\"text\":\"next\"}\n").expect("next");
    eventually("the next burst", || {
        exported(&store, &agent).contains(&next)
    })
    .await;
    assert!(exported(&store, &agent).contains(&lost));
    node.shutdown().await;
}
