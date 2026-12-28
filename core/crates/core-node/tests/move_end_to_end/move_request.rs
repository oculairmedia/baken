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

use core_carrier::in_process::InProcessNetwork;
use core_carrier::{NodeAddr, VerifiedPeer};
use core_membership::{Capability, Op, OpHeader, OpPayload, Preset, SignedOp};
use core_node::wire::{PLACE_ALPN, encode_place, send_one};
use core_placement::PlaceMessage;
use core_projection::testing::FixtureStore;
use std::collections::{BTreeMap, BTreeSet};
use std::time::Duration;

use super::{AgentId, Gitoxide, contract_path, key, membership, start_node, tip};

fn restricted_membership() -> (core_membership::OpId, Vec<SignedOp>) {
    let (constellation, mut ops) = membership(None);
    let mut payloads = vec![OpPayload::Revoke {
        subject: key(2).node_id(),
        reason: None,
    }];
    for (node, omitted) in [(3, Capability::NODE_EXECUTE), (4, Capability::STORE)] {
        let mut caps = Preset::DesktopNode.capabilities();
        caps.retain(|cap| cap.as_str() != omitted);
        payloads.push(OpPayload::Add {
            subject: key(node).node_id(),
            caps,
            name: None,
        });
    }
    for (index, payload) in (3_u64..).zip(payloads) {
        let parent = ops.last().expect("parent").id();
        let op = Op {
            header: OpHeader {
                constellation: Some(constellation),
                issuer: key(1).node_id(),
                parents: BTreeSet::from([parent]),
                ts_ms: index,
            },
            payload,
            extensions: BTreeMap::new(),
        };
        ops.push(SignedOp::sign(&op, &key(1)).expect("sign"));
    }
    (constellation, ops)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unauthorized_requests_leave_the_holder_and_running_turn_unchanged() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = restricted_membership();
    let holder = start_node(1, temp.path(), &network, constellation, &ops).await;
    let fixture = std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
        .expect("fixture");
    let store = FixtureStore::from_json(&serde_json::from_str(&fixture).expect("json"));
    let agent = AgentId::new(store.agent.clone());
    store.write(&Gitoxide, &holder.backend).expect("store");
    holder
        .node
        .create_agent(&agent)
        .await
        .expect("create agent");
    holder.host.begin_turn();
    let epoch = tip(&holder.node, &agent).expect("initial epoch and holder");
    let calls = holder.host.calls();
    for n in [5, 2, 3, 4] {
        let target = key(n).node_id();
        let request = PlaceMessage::MoveRequest {
            log_id: core_log::hashes::log_id(&agent),
            target,
        };
        let carrier = network.carrier(VerifiedPeer::Node(target));
        let result = send_one(
            &carrier,
            &NodeAddr::new(holder.node.id()),
            PLACE_ALPN,
            encode_place(&request),
        )
        .await;
        assert_eq!(
            result.is_ok(),
            (3..=4).contains(&n),
            "placement admission for node {n}"
        );
        tokio::time::sleep(Duration::from_millis(200)).await;
        assert_eq!(tip(&holder.node, &agent), Some(epoch));
        assert_eq!(holder.node.gate(&agent).expect("gate"), Gate::Active);
        assert_eq!(holder.host.calls(), calls);
        assert!(
            holder
                .host
                .turn_in_flight
                .load(std::sync::atomic::Ordering::SeqCst)
        );
    }
    holder.host.finish_turn();
    holder.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn drain_blocks_new_moves_until_lifted() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let target = b.node.id();
    a.node.set_member_draining(target, true).expect("gate");
    assert_eq!(
        a.node.member_drain_status(target).expect("status"),
        core_node::DrainStatus::Unknown
    );
    assert_eq!(
        a.node.agent(&agent).move_to(target, options).await,
        Err(core_node::NodeError::Refused("member_draining".into()))
    );
    a.node.set_member_draining(target, false).expect("lift");
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(target, options)
        .await
        .expect("move");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn self_drain_rejects_creation_but_allows_evacuating_a_holder() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    a.node
        .set_member_draining(a.node.id(), true)
        .expect("close own gate");
    assert_eq!(
        a.node
            .create_agent(&AgentId::new(String::from("new-while-draining")))
            .await,
        Err(core_node::NodeError::Refused("member_draining".into()))
    );
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("evacuate");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn empty_member_attests_and_rejects_moves_until_lifted() {
    use core_node::{DrainStatus, NodeError};
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let target = b.node.id();
    let first = a
        .node
        .drain_member(target, tokio::time::Instant::now() + Duration::from_secs(2))
        .await
        .expect("drain");
    assert!(matches!(first, DrainStatus::Drained { gate_epoch: 1, .. }));
    assert_eq!(
        a.node
            .drain_member(target, tokio::time::Instant::now() + Duration::from_secs(2))
            .await
            .expect("repeat"),
        first
    );
    assert_eq!(
        b.node.create_agent(&AgentId::new("blocked")).await,
        Err(NodeError::Refused("member_draining".into()))
    );
    assert_eq!(
        a.node.agent(&agent).move_to(target, options).await,
        Err(NodeError::Refused("member_draining".into()))
    );
    a.node.lift_drain(target).await.expect("remote lift");
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(target, options)
        .await
        .expect("move after lift");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn drain_reports_holdings_until_the_member_empties() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    a.host.finish_turn();
    let target = b.node.id();
    a.node
        .agent(&agent)
        .move_to(target, options)
        .await
        .expect("move out");
    gate_reads(&a.node, &agent, Gate::NotHolder, "replicate move out").await;
    let deadline = || tokio::time::Instant::now() + Duration::from_secs(2);
    assert!(matches!(
        a.node
            .drain_member(target, deadline())
            .await
            .expect("drain"),
        core_node::DrainStatus::Blocked { held: 1, .. }
    ));
    a.node
        .request_move(&agent, a.node.id())
        .await
        .expect("evacuate");
    gate_reads(&b.node, &agent, Gate::NotHolder, "replicate return").await;
    assert!(matches!(
        a.node
            .drain_member(target, deadline())
            .await
            .expect("drain"),
        core_node::DrainStatus::Drained { .. }
    ));
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unavailable_and_non_admin_peers_cannot_supply_drain_proof() {
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, _, _) = holder_with_a_turn_in_flight(temp.path()).await;
    let deadline = || tokio::time::Instant::now() + Duration::from_secs(2);
    assert_eq!(
        b.node
            .drain_member(a.node.id(), deadline())
            .await
            .expect("non-admin"),
        core_node::DrainStatus::Unknown
    );
    assert_eq!(
        a.node
            .drain_member(key(9).node_id(), deadline())
            .await
            .expect("offline"),
        core_node::DrainStatus::Unknown
    );
    a.host.finish_turn();
    a.node.shutdown().await;
    b.node.shutdown().await;
}
