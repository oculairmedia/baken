use super::*;
use core_node::AgentHandle;

const LIMIT: Duration = Duration::from_secs(10);

async fn incoming(cluster: &Cluster) -> (TestNode, TestNode, AgentId, AgentHandle) {
    let a = cluster.start(1, None).await;
    let b = cluster.start(2, None).await;
    let agent = create_on(&a, &fixture()).await;
    let lookup = b.node.actor_probe(&agent, false);
    assert!(
        lookup().is_none(),
        "B has no actor before the incoming link"
    );
    assert!(tip(&a, &agent).is_some(), "A holds the agent");
    connect(&a, &b).await;
    let handle = tokio::time::timeout(LIMIT, async {
        loop {
            // The holder always has a tip, so equal tips also mean B has one.
            let synced = tip(&b, &agent) == tip(&a, &agent);
            if let Some(handle) = lookup().filter(|_| synced) {
                break handle;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("incoming link creates B's replica actor");
    (a, b, agent, handle)
}

async fn shutdown(node: Node<MemoryStore>) {
    let runtime = node.runtime();
    tokio::time::timeout(LIMIT, async {
        node.shutdown().await;
        while runtime.metrics().num_alive_tasks() != 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .expect("node shutdown and runtime task drain");
}

#[tokio::test]
async fn incoming_actor_runs_on_owner_and_survives_dialler_shutdown() {
    let temp = tempfile::tempdir().unwrap();
    let cluster = Cluster::new(
        temp.path(),
        Some(core_placement::FailoverSetting::Manual.policy_value()),
    );
    let (a, b, _, handle) = incoming(&cluster).await;
    assert_eq!(
        handle.actor_runtime_id().await.unwrap(),
        b.node.runtime().id(),
        "incoming actor must run on B's runtime, not A's dialler runtime"
    );
    shutdown(a.node).await;
    assert!(
        matches!(
            tokio::time::timeout(LIMIT, handle.flush()).await.unwrap(),
            Err(NodeError::Refused(_))
        ),
        "original replica actor must answer after dialler shutdown"
    );
    shutdown(b.node).await;
}

fn stops(host: &FakeHost, agent: &AgentId) -> usize {
    let stop = format!("stop {}", agent.as_str());
    host.calls
        .lock()
        .unwrap()
        .iter()
        .filter(|call| **call == stop)
        .count()
}

#[tokio::test]
async fn incoming_actor_holds_until_its_owner_stops_it_once() {
    let temp = tempfile::tempdir().unwrap();
    let cluster = Cluster::new(
        temp.path(),
        Some(core_placement::FailoverSetting::Manual.policy_value()),
    );
    let (a, b, agent, handle) = incoming(&cluster).await;
    cluster.partition(1, 2);
    tokio::time::timeout(LIMIT, handle.take_over())
        .await
        .expect("takeover answers")
        .expect("incoming actor becomes holder");
    shutdown(a.node).await;
    assert!(
        tokio::time::timeout(LIMIT, handle.flush())
            .await
            .unwrap()
            .is_ok(),
        "original holder actor must answer after dialler shutdown"
    );
    assert_eq!(b.node.gate(&agent).unwrap(), core_placement::Gate::Active);
    assert_eq!(stops(&b.host, &agent), 0);
    shutdown(b.node).await;
    assert_eq!(stops(&b.host, &agent), 1);
}

#[tokio::test]
async fn late_actor_request_cannot_start_an_actor_during_shutdown() {
    let temp = tempfile::tempdir().unwrap();
    let cluster = Cluster::new(temp.path(), None);
    let host = Arc::new(FakeHost {
        stop_gate: Some(Default::default()),
        ..FakeHost::default()
    });
    let b = cluster.start_with_host(2, None, Arc::clone(&host)).await;
    create_on(&b, &fixture()).await;
    let late = b.node.actor_probe(&AgentId::new("late"), true);
    let stopping = tokio::spawn(shutdown(b.node));
    let (entered, release) = host.stop_gate.as_ref().unwrap();
    tokio::time::timeout(LIMIT, entered.notified())
        .await
        .expect("holder entered stop");
    let response = tokio::time::timeout(LIMIT, late().unwrap().actor_runtime_id()).await;
    release.notify_one();
    stopping.await.unwrap();
    assert_eq!(
        response.unwrap(),
        Err(NodeError::Stopped),
        "late actor request must return a closed handle"
    );
}
