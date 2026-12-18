//! A target's refusal at prepare (placement-v1 P-31) reaches the caller with its code and leaves
//! both nodes as they were (bead letta-mobile-d0oir.125, invariant MV-2).

use super::{Gate, NodeError, Path, expand, gate_reads, holder_with_a_turn_in_flight, layout, tip};

/// MV-2: a refused prepare changes no placement row, staging, gate or runtime on either node. The
/// refusal is a path conflict on B, decided before anything is staged; afterwards the same move goes
/// through once the conflict is gone, so no target state, closed gate or pending reply was left behind.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refused_prepare_changes_nothing_on_either_node() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    let path = expand(
        "conversations/{conv:local-conv-86c8046a-9245-4fd3-9a06-6fd7c3167c83}/conversation.json",
        agent.as_str(),
    );
    let live = layout::to_native(&b.backend, &path);
    std::fs::create_dir_all(live.parent().expect("parent")).expect("directory");
    std::fs::write(&live, br#"{"agent_id":"agent-other"}"#).expect("foreign record");
    a.host.finish_turn();
    let before = (
        a.node.placement(&agent).expect("record on A"),
        b.node.placement(&agent).expect("record on B"),
    );

    let refused = a.node.agent(&agent).move_to(b.node.id(), options).await;

    assert!(
        matches!(&refused, Err(NodeError::MoveAborted { reason, refusal, .. })
            if reason == "refused" && refusal.as_deref() == Some("path_conflicts")),
        "{refused:?}"
    );
    let after = (
        a.node.placement(&agent).expect("record on A"),
        b.node.placement(&agent).expect("record on B"),
    );
    assert_eq!(before, after, "no placement row changed on either node");
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    assert!(
        no_staging(&b.backend),
        "B staged nothing for the refused move"
    );
    assert!(!b.host.calls().iter().any(|call| call.starts_with("start")));

    std::fs::remove_file(&live).expect("remove the conflict");
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("the same move goes through: nothing was left behind");
    gate_reads(&b.node, &agent, Gate::Active, "B to hold the agent").await;
    super::eventually("A to replicate B's epoch open", || {
        tip(&a.node, &agent) == tip(&b.node, &agent)
    })
    .await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// D1: the target's P-31 code crosses to the caller; a local abort carries none.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_abort_carries_the_refusal_code() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let timed_out = a.node.agent(&agent).move_to(b.node.id(), options).await;
    assert!(
        matches!(&timed_out, Err(NodeError::MoveAborted { reason, refusal: None, detail })
            if reason == "quiesce_timeout" && detail.is_empty()),
        "{timed_out:?}"
    );

    a.host.finish_turn();
    std::fs::write(a.backend.join("mystery.db"), b"unclassified").expect("finding");
    a.node.agent(&agent).checkpoint().await.expect("checkpoint");
    super::eventually("B to replicate the finding", || {
        tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    let refused = a.node.agent(&agent).move_to(b.node.id(), options).await;
    assert!(
        matches!(&refused, Err(NodeError::MoveAborted { reason, refusal, detail })
            if reason == "refused"
                && refusal.as_deref() == Some("h1_violations")
                && detail.iter().any(|path| path == "U:mystery.db")),
        "{refused:?}"
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// Whether `backend`'s node has no staging directory with anything in it. Staging sits in the
/// node's data directory, beside the backend.
fn no_staging(backend: &Path) -> bool {
    let staging = backend
        .parent()
        .expect("node dir")
        .join("data")
        .join("staging");
    std::fs::read_dir(&staging).map_or(true, |mut entries| entries.next().is_none())
}

/// ffi-v1 F-8b: a request the holder cannot begin names its cause. A target that is not an
/// eligible member is `target_ineligible` and a node that does not hold the agent is `not_holder`;
/// neither touches the agent, so the move that follows goes through.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_move_that_cannot_begin_names_ineligible_or_not_holder() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, mut options) = holder_with_a_turn_in_flight(temp.path()).await;
    options.quiesce_timeout_ms = 10_000;
    let stranger = super::key(9).node_id();
    let refused = |result: Result<_, NodeError>| match result {
        Err(NodeError::Refused(code)) => code,
        other => panic!("expected a refusal, got {other:?}"),
    };
    assert_eq!(
        refused(a.node.agent(&agent).move_to(stranger, options).await),
        "target_ineligible"
    );
    assert_eq!(
        refused(b.node.agent(&agent).move_to(a.node.id(), options).await),
        "not_holder"
    );
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("the move goes through");
    a.node.shutdown().await;
    b.node.shutdown().await;
}
