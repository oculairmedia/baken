use super::*;

#[derive(Clone, Copy)]
enum SourceRestart {
    Prepared,
    CheckpointWritten,
    Committed,
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_restart_prepared_source() {
    restart_source_with_listener(SourceRestart::Prepared).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_restart_checkpointed_source() {
    restart_source_with_listener(SourceRestart::CheckpointWritten).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_restart_committed_source() {
    restart_source_with_listener(SourceRestart::Committed).await;
}

async fn restart_source_with_listener(stage: SourceRestart) {
    let temp = tempfile::tempdir().expect("tempdir");
    let mut cluster = Cluster::new(temp.path(), None);
    cluster.startup_probe = Duration::from_secs(3);
    let (a, mut source) = Exchange::start(&cluster, 1).await;
    let (b, mut target) = Exchange::start(&cluster, 2).await;
    let agent = create_on(&a, &fixture()).await;
    connect(&a, &b).await;
    eventually("genesis replicated", || tip(&a, &agent) == tip(&b, &agent)).await;
    let before = tip(&a, &agent).expect("tip");
    let moving = start_move(&a, &agent);
    let prepare = source.next().await;
    assert!(matches!(prepare, PlaceMessage::Prepare { .. }));
    source.deliver(&b, &prepare).await;
    let prepared = target.next().await;
    assert!(matches!(prepared, PlaceMessage::Prepared { .. }));

    if matches!(stage, SourceRestart::Prepared) {
        let entered = a.host.blocked_drain.get_or_init(tokio::sync::Notify::new);
        target.deliver(&a, &prepared).await;
        timeout(WAIT, entered.notified())
            .await
            .expect("prepared source entered quiesce");
        assert_eq!(a.node.gate(&agent).expect("quiescing gate"), Gate::Moving);
        assert_eq!(tip(&a, &agent), Some(before));
    } else {
        target.deliver(&a, &prepared).await;
        let verified = target.next().await;
        let PlaceMessage::Verified { checkpoint, .. } = &verified else {
            panic!("expected verified checkpoint");
        };
        assert_ne!(*checkpoint, before);
        assert_eq!(tip(&a, &agent), Some(*checkpoint));
        if matches!(stage, SourceRestart::Committed) {
            target.deliver(&a, &verified).await;
            let commit = source.next().await;
            assert!(matches!(commit, PlaceMessage::Commit { .. }));
            source.deliver(&b, &commit).await;
            let epoch = timeout(WAIT, moving)
                .await
                .expect("open deadline")
                .expect("move task")
                .expect("move committed");
            assert_eq!(epoch.claimant, id(2));
            eventually("target serving", || {
                b.node.gate(&agent).ok() == Some(Gate::Active)
            })
            .await;
        }
    }

    let store = Arc::clone(&a.store);
    cluster.network.stop(&id(1));
    if matches!(stage, SourceRestart::Prepared) {
        // Drop the runtime rather than waiting for the blocked quiesce to abort.
        drop(a.node);
    } else {
        a.node.shutdown().await;
    }
    let a = cluster.start(1, Some(store)).await;
    let winner = if matches!(stage, SourceRestart::Committed) {
        2
    } else {
        1
    };
    observe_restart([&a, &b], &agent, winner, (winner == 1).then_some(1)).await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_restart_opened_target_before_serving() {
    let temp = tempfile::tempdir().expect("tempdir");
    let mut cluster = Cluster::new(temp.path(), None);
    cluster.startup_probe = Duration::from_secs(3);
    let super::super::SealedMove {
        agent,
        source,
        target,
        ..
    } = super::super::crash_after_seal(&cluster).await;
    let blocker = temp.path().join("node2/backend/agents");
    std::fs::write(&blocker, b"keep").expect("block installation");
    let b = cluster.start(2, Some(Arc::clone(&target))).await;
    super::super::assert_install_blocked(&b, &agent).await;
    assert_eq!(record(&b, &agent).expect("open").epoch.n, 2);
    cluster.network.stop(&id(2));
    b.node.shutdown().await;
    std::fs::rename(&blocker, temp.path().join("saved-blocker")).expect("unblock installation");

    let a = cluster.start(1, Some(source)).await;
    let b = cluster.start(2, Some(target)).await;
    observe_restart([&a, &b], &agent, 2, Some(2)).await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

async fn observe_restart([a, b]: [&TestNode; 2], agent: &AgentId, winner: u8, probing: Option<u8>) {
    let mut source = a.node.subscribe_local_placements().expect("source stream");
    let mut target = b.node.subscribe_local_placements().expect("target stream");
    let mut rows = [
        source
            .next()
            .await
            .expect("source stream")
            .expect("source snapshot"),
        target
            .next()
            .await
            .expect("target stream")
            .expect("target snapshot"),
    ];
    let find = |rows: &[core_node::LocalPlacement]| {
        rows.iter()
            .position(|row| {
                row.record
                    .as_ref()
                    .is_some_and(|record| &record.agent_id == agent)
            })
            .expect("agent row")
    };
    if let Some(n) = probing {
        let copy = &rows[usize::from(n - 1)];
        let first = &copy[find(copy)];
        assert!(first.recovering);
        assert_eq!(first.gate, Some(Gate::Moving));
    }
    connect(a, b).await;
    timeout(WAIT, async {
        loop {
            let winner_id = id(winner);
            let mut ready = [false; 2];
            let mut converged = true;
            for (i, copy) in rows.iter().enumerate() {
                let row = &copy[find(copy)];
                let local = if i == 0 { id(1) } else { id(2) };
                let record = row.record.as_ref().expect("placement");
                ready[i] = !row.recovering && row.gate == Some(Gate::Active)
                    && record.holder() == Some(local);
                assert!(row.gate != Some(Gate::Active) || local == winner_id, "unexpected local admission: {row:?}");
                converged &= !row.recovering && record.holder() == Some(winner_id)
                    && record.epoch.n == u64::from(winner);
            }
            assert!(!(ready[0] && ready[1]), "both nodes admitted the agent");
            if converged && ready[usize::from(winner - 1)] {
                break;
            }
            tokio::select! {
                next = source.next() => rows[0] = next.expect("source stream").expect("source snapshot"),
                next = target.next() => rows[1] = next.expect("target stream").expect("target snapshot"),
            }
        }
    }).await.expect("placement listeners converge after restart");
}
