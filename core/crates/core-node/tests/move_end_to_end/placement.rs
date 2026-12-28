use super::*;

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_listener_joins_mid_move() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    // The first snapshot has to arrive before the move gives up.
    options.quiesce_timeout_ms = 10_000;
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "move to start").await;
    let mut views = a.node.subscribe_local_placements().expect("subscribe");
    let first = views.next().await.expect("open").expect("snapshot");
    assert!(
        first
            .iter()
            .any(|row| row.move_in_progress && row.gate == Some(Gate::Moving))
    );
    a.host.finish_turn();
    moved.await.expect("join").expect("move");
    for node in [&a.node, &b.node] {
        eventually("both copies know the target", || {
            node.local_placements()
                .expect("snapshot")
                .iter()
                .any(|row| {
                    !row.move_in_progress
                        && row.record.as_ref().is_some_and(|record| {
                            record.agent_id == agent
                                && record.epoch.n == 2
                                && record.holder() == Some(target)
                        })
                })
        })
        .await;
    }
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn local_placement_stream_reports_abort() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    // The first snapshot has to arrive before the move gives up.
    options.quiesce_timeout_ms = 5_000;
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, options).await });
    gate_reads(&a.node, &agent, Gate::Moving, "move to start").await;
    let mut views = a.node.subscribe_local_placements().expect("stream");
    let first = views.next().await.expect("open stream").expect("snapshot");
    assert!(first[0].move_in_progress);
    assert!(matches!(
        moved.await.expect("join"),
        Err(NodeError::MoveAborted { .. })
    ));
    let end = tokio::time::timeout(Duration::from_secs(5), views.next())
        .await
        .expect("wake")
        .expect("open stream")
        .expect("snapshot");
    assert!(!end[0].move_in_progress);
    assert_eq!(end[0].gate, Some(Gate::Active));
    a.node.shutdown().await;
    b.node.shutdown().await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn first_move_commits_joined_memory_on_an_unborn_master_branch() {
    use core_projection::{GitBackend as _, Head, NodeGitConfig};
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    let agent = AgentId::new("agent-joined-move");
    let record = layout::agent_record_path(agent.as_str());
    core_projection::testing::write_file(
        &a.backend,
        &record,
        br#"{"id":"agent-joined-move","model":"profile/main"}"#,
    )
    .expect("agent record");
    let repo = "memfs/agent-joined-move";
    let dir = a.backend.join(repo);
    Gitoxide
        .init(&dir, &NodeGitConfig::default())
        .expect("init");
    Gitoxide
        .set_refs(&dir, &[], Some(&Head::Symbolic("refs/heads/master".into())))
        .expect("unborn master");
    std::fs::write(dir.join("fixture.md"), "fixture").expect("fixture");
    a.node.create_agent(&agent).await.expect("create");
    std::fs::write(dir.join("host-writer.md"), "host wrote here").expect("writer");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B replica", || tip(&a.node, &agent) == tip(&b.node, &agent)).await;
    let options = MoveOptions {
        quiesce_timeout_ms: 10_000,
        stop_turn: false,
    };
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    for path in ["fixture.md", "host-writer.md"] {
        assert_eq!(
            std::fs::read(dir.join(path)).expect("source"),
            std::fs::read(b.backend.join(repo).join(path)).expect("target")
        );
    }
    a.node.shutdown().await;
    b.node.shutdown().await;
}
