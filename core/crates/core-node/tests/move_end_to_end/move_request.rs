use super::{Gate, gate_reads, holder_with_a_turn_in_flight};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn repeated_requests_wait_for_the_busy_turn_without_interrupting_it() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, _) = holder_with_a_turn_in_flight(temp.path()).await;
    let target = b.node.id();
    let first = tokio::spawn(b.node.request_move(&agent, target));
    gate_reads(&a.node, &agent, Gate::Moving, "request reaches holder").await;
    let second = tokio::spawn(b.node.request_move(&agent, target));
    assert!(!first.is_finished());
    a.host.finish_turn();
    let epoch = first.await.expect("join").expect("move");
    assert_eq!(second.await.expect("join").expect("repeat"), epoch);
    assert!(!a.host.calls().iter().any(|call| call.starts_with("abort ")));
    a.node.shutdown().await;
    b.node.shutdown().await;
}
