use super::*;

fn request_move(
    node: &TestNode,
    agent: &AgentId,
    to: u8,
    quiesce_timeout_ms: u64,
) -> tokio::task::JoinHandle<Result<Epoch, NodeError>> {
    let writer = node.node.agent(agent);
    tokio::spawn(async move {
        writer
            .move_to_epoch(
                id(to),
                MoveOptions {
                    quiesce_timeout_ms,
                    stop_turn: false,
                },
            )
            .await
    })
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_identity_delayed_abort_cannot_cancel_retry() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let (a, mut source) = Exchange::start(&cluster, 1).await;
    let (b, mut target) = Exchange::start(&cluster, 2).await;
    let agent = create_on(&a, &fixture()).await;
    connect(&a, &b).await;
    eventually("replica", || tip(&a, &agent) == tip(&b, &agent)).await;
    let first = request_move(&a, &agent, 2, 0);
    let old_prepare = source.next().await;
    source.deliver(&b, &old_prepare).await;
    let old_reply = target.next().await;
    target.deliver(&a, &old_reply).await;
    let abort = source.next().await;
    assert!(matches!(&abort,PlaceMessage::Abort{reason,..} if reason=="quiesce_timeout"));
    assert!(first.await.expect("first").is_err());
    let second = start_move(&a, &agent);
    let retry = source.next().await;
    source.deliver(&b, &retry).await;
    let reply = target.next().await;
    assert!(matches!(reply, PlaceMessage::Prepared { .. }));
    source.deliver(&b, &abort).await;
    // Queue a barrier on the same actor, without advancing the source checkpoint.
    let _ = b.node.agent(&agent).flush().await;
    assert!(
        b.node.local_placements().expect("target")[0].move_in_progress,
        "delayed abort discarded the second target"
    );
    target.deliver(&a, &old_reply).await;
    let _ = a.node.agent(&agent).flush().await;
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    target.deliver(&a, &reply).await;
    let verified = target.next().await;
    target.deliver(&a, &verified).await;
    timeout(WAIT, second)
        .await
        .expect("retry finished")
        .expect("task")
        .expect("moved");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

async fn interleaved_moves(opposite: bool) {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let (a, mut left) = Exchange::start(&cluster, 1).await;
    let (b, mut right) = Exchange::start(&cluster, 2).await;
    let first = AgentId::new("agent-interleaved-one");
    let second = AgentId::new("agent-interleaved-two");
    let origin = if opposite { &b } else { &a };
    a.node.create_agent(&first).await.expect("first");
    origin.node.create_agent(&second).await.expect("second");
    connect(&a, &b).await;
    eventually("both copies", || {
        tip(&a, &first) == tip(&b, &first) && tip(&a, &second) == tip(&b, &second)
    })
    .await;
    let first_move = start_move(&a, &first);
    let first_prepare = left.next().await;
    let second_move = request_move(origin, &second, if opposite { 1 } else { 2 }, 10_000);
    let second_prepare = if opposite {
        right.next().await
    } else {
        left.next().await
    };
    left.deliver(&b, &first_prepare).await;
    let first_prepared = right.next().await;
    let second_prepared = if opposite {
        right.deliver(&a, &second_prepare).await;
        left.next().await
    } else {
        left.deliver(&b, &second_prepare).await;
        right.next().await
    };
    right.deliver(&a, &first_prepared).await;
    let first_verified = right.next().await;
    assert!(matches!(first_verified, PlaceMessage::Verified { .. }));
    let second_verified = if opposite {
        left.deliver(&b, &second_prepared).await;
        left.next().await
    } else {
        right.deliver(&a, &second_prepared).await;
        right.next().await
    };
    assert!(matches!(second_verified, PlaceMessage::Verified { .. }));
    if opposite {
        left.deliver(&b, &second_verified).await;
    } else {
        right.deliver(&a, &second_verified).await;
    }
    right.deliver(&a, &first_verified).await;
    for task in [first_move, second_move] {
        timeout(WAIT, task)
            .await
            .expect("finished")
            .expect("task")
            .expect("move");
    }
    a.node.shutdown().await;
    b.node.shutdown().await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_identity_interleaved_same_direction() {
    interleaved_moves(false).await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_identity_interleaved_opposite_directions() {
    interleaved_moves(true).await;
}
