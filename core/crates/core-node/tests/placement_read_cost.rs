//! Node placement and admission do not replay the log.

#[path = "support/idle_host.rs"]
mod idle_host;
#[path = "support/standalone.rs"]
mod standalone;

use core_proto::AgentId;
use core_store::{MemoryStore, Store};
use standalone::{key, start_on};

async fn read_cost(count: u64) -> (usize, usize) {
    use core_log::{AgentLog, EpochOpen, LogError, Payload, Reason, StructuralJudge};

    let temp = tempfile::tempdir().unwrap();
    let node = start_on(MemoryStore::counting_entries(), &temp)
        .await
        .unwrap();
    let agent = AgentId::new("agent-placement-read-cost");
    let log = AgentLog::for_agent(&agent, &StructuralJudge);
    let store = node.store();
    store
        .write(|txn| {
            log.genesis(
                txn,
                &key(1),
                EpochOpen {
                    agent_id: Some(agent.clone()),
                    reason: Reason::Genesis,
                    prior_epoch: None,
                    votes: Vec::new(),
                    store_format: 1,
                    runtime_parity: None,
                    prior_head_seen: None,
                    uncertain: Vec::new(),
                },
                0,
            )?;
            let key = key(1);
            for seq in 1..count {
                log.append(
                    txn,
                    &key,
                    &Payload::FileAppend {
                        path: "conversations/conv-1/messages.jsonl".into(),
                        offset: seq,
                        bytes: vec![b'x'],
                    },
                    seq,
                )?;
            }
            Ok::<_, LogError>(())
        })
        .unwrap();
    let before = store.entry_reads();
    let record = node.placement(&agent).unwrap().unwrap();
    let after_record = store.entry_reads();
    let (admission, _) = node.placement_for_admission(&agent).unwrap().unwrap();
    let after_admission = store.entry_reads();
    assert_eq!(record.tip.seq, count - 1);
    assert_eq!(record, admission);
    node.shutdown().await;
    (after_record - before, after_admission - after_record)
}

#[tokio::test]
async fn node_placement_lookup_cost_is_independent_of_entry_count() {
    let short = read_cost(100).await;
    assert_eq!(short, read_cost(10_000).await);
    assert_eq!(short, (3, 3));
}
