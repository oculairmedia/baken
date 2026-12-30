use super::*;

async fn next_placement_snapshot(
    views: &mut core_node::LocalPlacementSubscription<MemoryStore>,
    label: &str,
) -> Vec<core_node::LocalPlacement> {
    views.next().await.expect("open stream").expect(label)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_fences_restarted_sealed_source() {
    let temp = tempfile::tempdir().expect("tempdir");
    let mut cluster = Cluster::new(temp.path(), None);
    cluster.startup_probe = Duration::from_secs(3);
    let SealedMove {
        agent,
        source,
        target,
        ..
    } = crash_after_seal(&cluster).await;
    let a = cluster.start(1, Some(source)).await;
    let b = cluster.start(2, Some(target)).await;
    let mut source_views = a.node.subscribe_local_placements().expect("source stream");
    let mut target_views = b.node.subscribe_local_placements().expect("target stream");
    let first = next_placement_snapshot(&mut source_views, "source snapshot").await;
    assert_eq!(first.len(), 1);
    assert_eq!(first[0].gate, Some(Gate::NotHolder));
    let first = next_placement_snapshot(&mut target_views, "target snapshot").await;
    assert_eq!(first.len(), 1);
    assert!(first[0].recovering);
    assert_eq!(first[0].gate, Some(Gate::NotHolder));
    connect(&a, &b).await;
    connect(&b, &a).await;
    tokio::time::timeout(Duration::from_secs(20), async {
        loop {
            let rows = next_placement_snapshot(&mut target_views, "snapshot").await;
            if rows
                .iter()
                .any(|row| !row.recovering && row.gate == Some(Gate::Active))
            {
                break;
            }
        }
        loop {
            let rows = next_placement_snapshot(&mut source_views, "snapshot").await;
            assert!(rows.iter().all(|row| row.gate != Some(Gate::Active)));
            if rows.iter().any(|row| {
                row.record
                    .as_ref()
                    .is_some_and(|record| record.agent_id == agent && record.epoch.n == 2)
            }) {
                break;
            }
        }
    })
    .await
    .expect("target resumes and source observes the open");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_keeps_the_revoked_log_without_a_holder() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let node = cluster.start(2, None).await;
    let _agent = create_on(&node, &fixture()).await;
    let mut views = node.node.subscribe_local_placements().expect("stream");
    let first = views.next().await.expect("open stream").expect("snapshot");
    assert_eq!(first.len(), 1);
    assert_eq!(first[0].gate, Some(Gate::Active));
    let removal = op(
        OpPayload::Revoke {
            subject: id(2),
            reason: None,
        },
        BTreeSet::from([cluster.ops.last().expect("head").id()]),
        Some(cluster.constellation),
        4,
    );
    assert!(
        node.node
            .add_membership_ops(vec![removal])
            .await
            .expect("revoke")
    );
    let rows = tokio::time::timeout(Duration::from_secs(5), views.next())
        .await
        .expect("wake")
        .expect("open stream")
        .expect("snapshot");
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].log_id, first[0].log_id);
    assert!(rows[0].record.is_none());
    assert_eq!(rows[0].gate, None);
    node.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_includes_uncatalogued_agent_logs() {
    use core_log::payload::{EpochOpen, Reason};

    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let store = Arc::new(MemoryStore::new());
    let view = view(cluster.constellation, &cluster.ops);
    let judge = MembershipJudge::new(&view, None);
    let agents = BTreeSet::from([
        "agent-no-catalog-a",
        "agent-no-catalog-b",
        "agent-no-catalog-c",
    ]);
    for name in &agents {
        let agent = AgentId::new(*name);
        let log = AgentLog::new(core_log::hashes::log_id(&agent), &judge);
        let open = EpochOpen {
            agent_id: Some(agent),
            reason: Reason::Genesis,
            prior_epoch: None,
            votes: Vec::new(),
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: Vec::new(),
        };
        store
            .write(|txn| log.genesis(txn, &key(1), open, 1_764_300_000_000))
            .expect("genesis");
    }
    let node = cluster.start(2, Some(store)).await;
    assert!(
        node.node
            .held_agents()
            .await
            .expect("catalog holdings")
            .is_empty()
    );
    let mut views = node.node.subscribe_local_placements().expect("stream");
    let rows = views.next().await.expect("open stream").expect("snapshot");
    let names = rows
        .iter()
        .map(|row| {
            let record = row.record.as_ref().expect("valid record");
            assert_eq!(record.holder(), Some(id(1)));
            assert_eq!(row.gate, Some(Gate::NotHolder));
            record.agent_id.as_str()
        })
        .collect::<BTreeSet<_>>();
    assert_eq!(names, agents);
    node.node.shutdown().await;
}
