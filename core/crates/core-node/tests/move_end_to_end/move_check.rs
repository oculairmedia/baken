//! The read-only move check (placement-v1 A2, bead letta-mobile-d0oir.125 stage 2): what the holder learns and that
//! nothing else changes (MV-1, MV-2, MV-3).

use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::in_process::InProcessNetwork;
use core_carrier::{NodeAddr, Protocols, StreamHandler, StreamLink, VerifiedPeer};
use core_node::wire::{PLACE_ALPN, encode_place, read_one, send_one};
use core_placement::PlaceMessage;

use super::{
    AgentId, Gate, Gitoxide, MoveOptions, NodeId, Path, TestNode, Value, contract_path, eventually,
    expand, gate_reads, layout, membership, start_node, tip,
};
use core_projection::testing::FixtureStore;

/// A holder (A) and an online member (B) that replicates A's line, idle (no turn in flight).
async fn holder_and_member(root: &Path) -> (TestNode, TestNode, AgentId, InProcessNetwork) {
    holder_and_member_with_policy(root, None).await
}

async fn holder_and_member_with_policy(
    root: &Path,
    policy: Option<core_proto::bcbor::Value>,
) -> (TestNode, TestNode, AgentId, InProcessNetwork) {
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    let store = FixtureStore::from_json(&fixture);
    let agent = AgentId::new(store.agent.clone());
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(policy);
    let a = start_node(1, root, &network, constellation, &ops).await;
    let b = start_node(2, root, &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate A's line", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    eventually("A to see B online", || {
        a.node
            .presence()
            .view()
            .iter()
            .any(|p| p.node == b.node.id() && p.online)
    })
    .await;
    (a, b, agent, network)
}

/// A2-3: a member that would accept a prepare answers with no reason; one that would refuse answers its P-31 code.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_check_answers_what_prepare_would() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, _network) = holder_and_member(temp.path()).await;
    let answers = a
        .node
        .move_check(&agent, vec![b.node.id()])
        .await
        .expect("holder");
    let answer = answers[0].clone().expect("B answers");
    assert_eq!(answer.reason, None, "{answer:?}");

    let path = expand(
        "conversations/{conv:local-conv-86c8046a-9245-4fd3-9a06-6fd7c3167c83}/conversation.json",
        agent.as_str(),
    );
    let live = layout::to_native(&b.backend, &path);
    std::fs::create_dir_all(live.parent().expect("parent")).expect("directory");
    std::fs::write(&live, br#"{"agent_id":"agent-other"}"#).expect("foreign record");
    a.node.agent(&agent).checkpoint().await.expect("new tip");
    eventually("B to replicate the new tip", || {
        tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    let answers = a
        .node
        .move_check(&agent, vec![b.node.id()])
        .await
        .expect("holder");
    let refused = answers[0].clone().expect("B answers");
    assert_eq!(refused.reason.as_deref(), Some("path_conflicts"));
    assert!(refused.detail.contains(&path), "{refused:?}");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// MV-1/MV-2: a check stages nothing on the target, notes no move and changes no gate or placement row on either
/// node; a real move right after it goes through.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_check_stages_nothing_and_notes_no_move() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, _network) = holder_and_member(temp.path()).await;
    let before = (
        a.node.placement(&agent).expect("A"),
        b.node.placement(&agent).expect("B"),
    );
    for _ in 0..3 {
        let answers = a
            .node
            .move_check(&agent, vec![b.node.id()])
            .await
            .expect("holder");
        assert!(answers[0].is_some());
    }
    let after = (
        a.node.placement(&agent).expect("A"),
        b.node.placement(&agent).expect("B"),
    );
    assert_eq!(before, after, "no placement row changed");
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    let staging = b
        .backend
        .parent()
        .expect("node dir")
        .join("data")
        .join("staging");
    assert!(
        std::fs::read_dir(&staging).map_or(true, |mut e| e.next().is_none()),
        "B staged nothing"
    );
    let options = MoveOptions {
        quiesce_timeout_ms: 10_000,
        stop_turn: false,
    };
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("a real move still goes through");
    gate_reads(&b.node, &agent, Gate::Active, "B to hold").await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// The frames a raw peer received on `baken/place/1`.
#[derive(Clone, Default)]
struct Recorder(Arc<Mutex<Vec<PlaceMessage>>>);

#[async_trait]
impl StreamHandler for Recorder {
    async fn serve(&self, link: StreamLink) {
        if let Some(body) = read_one(link.stream).await
            && let Ok(message) = PlaceMessage::decode_body(&body)
        {
            self.0
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .push(message);
        }
    }
}

impl Recorder {
    fn results(&self) -> usize {
        let seen = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        seen.iter()
            .filter(|m| matches!(m, PlaceMessage::MoveCheckResult { .. }))
            .count()
    }
}

/// Speaks for member `as_node` on the network and records the `baken/place/1` frames sent to it from now on (its real
/// node stops receiving them).
fn speak_as(
    network: &InProcessNetwork,
    as_node: NodeId,
) -> (Recorder, core_carrier::in_process::InProcessCarrier) {
    let recorder = Recorder::default();
    network.serve(
        as_node,
        Protocols::builder()
            .accept_stream(PLACE_ALPN, recorder.clone())
            .build(),
    );
    (recorder, network.carrier(VerifiedPeer::Node(as_node)))
}

fn check_of(agent: &AgentId, nonce: u64) -> PlaceMessage {
    PlaceMessage::MoveCheck {
        log_id: core_log::hashes::log_id(agent),
        store_format: core_log::allowlist::STORE_FORMAT,
        runtime_parity: "letta-code@0.0.0+lcp:00".into(),
        nonce,
    }
}

/// MV-3/A2-2: a member answers only the holder of record. A member that may not append to the log (here B asking A,
/// the holder) gets no answer, so no refusal detail leaks to it; the holder asking B is answered.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_check_answers_only_the_holder_of_record() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, network) = holder_and_member(temp.path()).await;
    assert!(
        a.node
            .move_check(&agent, vec![b.node.id()])
            .await
            .expect("holder")[0]
            .is_some(),
        "the holder is answered"
    );
    assert!(
        b.node.move_check(&agent, vec![a.node.id()]).await.is_err(),
        "a replica is not the holder"
    );
    let (recorder, as_b) = speak_as(&network, b.node.id());
    send_one(
        &as_b,
        &NodeAddr::new(a.node.id()),
        PLACE_ALPN,
        encode_place(&check_of(&agent, 1)),
    )
    .await
    .expect("delivered");
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert_eq!(
        recorder.results(),
        0,
        "A stays silent to a member that may not append"
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// MV-1/A2-5: a result for a nonce the holder never sent, or from a member it was not sent to, drives nothing; a move
/// running at the same time completes on its own frames.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_late_check_result_never_drives_a_move() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, network) = holder_and_member(temp.path()).await;
    let carrier = network.carrier(VerifiedPeer::Node(b.node.id()));
    let refusal = PlaceMessage::MoveCheckResult {
        nonce: 1,
        reason: "no_replica".into(),
        detail: Vec::new(),
    };
    for nonce in [1_u64, 2, u64::MAX] {
        let forged = match &refusal {
            PlaceMessage::MoveCheckResult { reason, detail, .. } => PlaceMessage::MoveCheckResult {
                nonce,
                reason: reason.clone(),
                detail: detail.clone(),
            },
            other => other.clone(),
        };
        send_one(
            &carrier,
            &NodeAddr::new(a.node.id()),
            PLACE_ALPN,
            encode_place(&forged),
        )
        .await
        .expect("delivered");
    }
    let options = MoveOptions {
        quiesce_timeout_ms: 10_000,
        stop_turn: false,
    };
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("the move ignores check results");
    gate_reads(&b.node, &agent, Gate::Active, "B to hold").await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// A2-6: a node that predates A2 drops type 13 and answers nothing, so the holder reads it as no answer (unconfirmed)
/// within the timeout instead of refused.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_old_node_drops_the_check_and_reads_unconfirmed() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, network) = holder_and_member(temp.path()).await;
    // B still has a session with A (it reads online), but no longer answers baken/place/1: an older node.
    network.serve(b.node.id(), Protocols::builder().build());
    let started = std::time::Instant::now();
    let answers = a
        .node
        .move_check(&agent, vec![b.node.id()])
        .await
        .expect("holder");
    assert_eq!(
        answers,
        vec![None],
        "no answer is unconfirmed, never refused"
    );
    assert!(started.elapsed() < core_node::CHECK_TIMEOUT + Duration::from_secs(1));
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn move_request_cannot_name_a_different_target() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, network) = holder_and_member(temp.path()).await;
    let carrier = network.carrier(VerifiedPeer::Node(a.node.id()));
    send_one(
        &carrier,
        &NodeAddr::new(a.node.id()),
        PLACE_ALPN,
        encode_place(&PlaceMessage::MoveRequest {
            log_id: core_log::hashes::log_id(&agent),
            target: b.node.id(),
        }),
    )
    .await
    .expect("delivered");
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn failed_dial_returns_before_the_request_deadline() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, network) = holder_and_member(temp.path()).await;
    network.stop(&a.node.id());
    let result = tokio::time::timeout(
        Duration::from_secs(2),
        b.node.request_move(&agent, b.node.id()),
    )
    .await
    .expect("definitive failure returns early");
    assert_eq!(result, Err(core_node::NodeError::HolderNotReachable));
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn observed_request_without_a_move_waits_until_the_deadline() {
    use core_proto::bcbor::Value as Cbor;
    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(std::collections::BTreeMap::from([(8, Cbor::Uint(100))]));
    let (a, b, agent, network) = holder_and_member_with_policy(temp.path(), Some(policy)).await;
    let recorder = Recorder::default();
    network.serve(
        a.node.id(),
        Protocols::builder()
            .accept_stream(PLACE_ALPN, recorder.clone())
            .build(),
    );
    let started = std::time::Instant::now();
    let result = tokio::time::timeout(
        Duration::from_secs(15),
        b.node.request_move(&agent, b.node.id()),
    )
    .await
    .expect("request bounded by deadline");
    assert_eq!(result, Err(core_node::NodeError::MoveRequestTimedOut));
    assert!(started.elapsed() >= Duration::from_millis(10_100));
    assert!(
        recorder
            .0
            .lock()
            .expect("frames")
            .iter()
            .any(|message| matches!(message, PlaceMessage::MoveRequest { .. }))
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}
