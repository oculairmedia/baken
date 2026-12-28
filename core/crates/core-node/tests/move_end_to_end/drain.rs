use std::time::Duration;

use core_carrier::{Protocols, StreamHandler, StreamLink, in_process::InProcessNetwork};
use core_node::{DrainStatus, NodeError, wire::PLACE_ALPN};
use core_placement::PlaceMessage;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::Instant;

use super::{AgentId, Gate, gate_reads, holder_with_a_turn_in_flight, key, membership, start_node};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn empty_member_attests_and_rejects_moves_until_lifted() {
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
    gate_reads(&a.node, &agent, Gate::Active, "settle installation").await;
    super::eventually("move completes on both peers", || {
        [&a.node, &b.node].into_iter().all(|node| {
            node.local_placements()
                .expect("placements")
                .iter()
                .all(|p| !p.move_in_progress && !p.recovering)
        })
    })
    .await;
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

#[derive(Clone)]
struct StatementPeer {
    head: [u8; 32],
    foreign_nonce: bool,
    delay: Duration,
    redirect: Option<InProcessNetwork>,
}

#[async_trait::async_trait]
impl StreamHandler for StatementPeer {
    async fn serve(&self, mut link: StreamLink) {
        let mut frame = [0; 64];
        let Ok(size) = link.stream.read_u32().await else {
            return;
        };
        let Some(body) = frame.get_mut(..usize::try_from(size).expect("size")) else {
            return;
        };
        if link.stream.read_exact(body).await.is_err() {
            return;
        }
        let Ok(PlaceMessage::DrainRequest { nonce, set: true }) = PlaceMessage::decode_body(body)
        else {
            return;
        };
        tokio::time::sleep(self.delay).await;
        let reply = PlaceMessage::DrainStatement {
            nonce: nonce ^ u64::from(self.foreign_nonce),
            held: 0,
            open: 0,
            unresolved: 0,
            membership_head: self.head,
            gate_epoch: 1,
        };
        if let Some(net) = &self.redirect {
            use core_carrier::{NodeAddr, VerifiedPeer};
            let requester = key(1).node_id();
            let carrier = net.carrier(VerifiedPeer::Node(requester));
            core_node::wire::send_one(
                &carrier,
                &NodeAddr::new(requester),
                PLACE_ALPN,
                reply.encode_body(),
            )
            .await
            .expect("statement on a differently authenticated stream");
            return;
        }
        let _ = link
            .stream
            .write_all(&reply.encode_frame().expect("frame"))
            .await;
        let _ = link.stream.read_u8().await;
        let _ = link.stream.shutdown().await;
    }
}

fn deadline() -> Instant {
    Instant::now() + Duration::from_secs(2)
}

fn invalid_cases(head: [u8; 32], old_head: [u8; 32]) -> [([u8; 32], bool, Duration, Duration); 4] {
    [
        (head, true, Duration::ZERO, Duration::from_secs(2)),
        (old_head, false, Duration::ZERO, Duration::from_secs(2)),
        (
            head,
            false,
            Duration::from_millis(100),
            Duration::from_millis(20),
        ),
        (
            head,
            true,
            Duration::from_millis(150),
            Duration::from_secs(2),
        ),
    ]
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn foreign_nonce_old_head_wrong_peer_and_late_statement_are_unknown() {
    let temp = tempfile::tempdir().expect("tempdir");
    let net = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &net, constellation, &ops).await;
    let b = start_node(2, temp.path(), &net, constellation, &ops).await;
    let member = b.node.id();
    let head = *ops.last().expect("head").id().as_bytes();
    let proof = a
        .node
        .drain_member(member, deadline())
        .await
        .expect("close both gates");
    assert!(matches!(proof, DrainStatus::Drained { .. }));
    for (head, foreign_nonce, delay, budget) in invalid_cases(head, *constellation.as_bytes()) {
        net.serve(
            member,
            Protocols::builder()
                .accept_stream(
                    PLACE_ALPN,
                    StatementPeer {
                        head,
                        foreign_nonce,
                        delay,
                        redirect: None,
                    },
                )
                .build(),
        );
        let status = a
            .node
            .drain_member(member, Instant::now() + budget)
            .await
            .expect("request");
        assert_eq!(status, DrainStatus::Unknown);
        assert_eq!(
            b.node.create_agent(&AgentId::new("still-closed")).await,
            Err(NodeError::Refused("member_draining".into()))
        );
    }
    assert_wrong_peer_statement_is_unknown(&net, &a, member, head).await;
    net.serve(member, b.node.protocols());
    assert_eq!(
        a.node
            .drain_member(member, deadline())
            .await
            .expect("repeat"),
        proof
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

async fn assert_wrong_peer_statement_is_unknown(
    net: &InProcessNetwork,
    a: &super::TestNode,
    member: super::NodeId,
    head: [u8; 32],
) {
    net.serve(
        member,
        Protocols::builder()
            .accept_stream(
                PLACE_ALPN,
                StatementPeer {
                    head,
                    foreign_nonce: false,
                    delay: Duration::ZERO,
                    redirect: Some(net.clone()),
                },
            )
            .build(),
    );
    assert_eq!(
        a.node
            .drain_member(member, deadline())
            .await
            .expect("wrong peer"),
        DrainStatus::Unknown
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn concurrent_drains_and_member_restart_keep_the_same_epoch() {
    let temp = tempfile::tempdir().expect("tempdir");
    let net = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &net, constellation, &ops).await;
    let b = start_node(2, temp.path(), &net, constellation, &ops).await;
    let member = b.node.id();
    let (left, right) = tokio::join!(
        a.node.drain_member(member, deadline()),
        a.node.drain_member(member, deadline())
    );
    let proof = left.expect("left");
    assert!(matches!(proof, DrainStatus::Drained { gate_epoch: 1, .. }));
    assert_eq!(right.expect("right"), proof);
    b.node.shutdown().await;
    let b = start_node(2, temp.path(), &net, constellation, &ops).await;
    assert_eq!(
        b.node.create_agent(&AgentId::new("still-closed")).await,
        Err(NodeError::Refused("member_draining".into()))
    );
    assert_eq!(
        a.node
            .drain_member(member, deadline())
            .await
            .expect("after restart"),
        proof
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn requester_restart_preserves_gate_after_missing_statement() {
    let temp = tempfile::tempdir().expect("tempdir");
    let net = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &net, constellation, &ops).await;
    let member = key(2).node_id();
    let result = a
        .node
        .drain_member(member, deadline())
        .await
        .expect("offline");
    assert_eq!(result, DrainStatus::Unknown);
    a.node.shutdown().await;
    let a = start_node(1, temp.path(), &net, constellation, &ops).await;
    let fixture =
        std::fs::read_to_string(super::contract_path("projection/projection-v1-store.json"))
            .expect("fixture");
    let store = core_projection::testing::FixtureStore::from_json(
        &serde_json::from_str(&fixture).expect("json"),
    );
    let agent = AgentId::new(store.agent.clone());
    store
        .write(&super::Gitoxide, &a.backend)
        .expect("fixture store");
    a.node.create_agent(&agent).await.expect("create");
    let answers = a
        .node
        .move_check(&agent, vec![member])
        .await
        .expect("check");
    assert_eq!(
        answers[0]
            .as_ref()
            .and_then(|answer| answer.reason.as_deref()),
        Some("member_draining")
    );
    a.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn remove_checks_subject_and_replays_the_committed_revoke() {
    use core_node::{DrainRemoval, DrainRemovalRequest};
    let temp = tempfile::tempdir().expect("tempdir");
    let net = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &net, constellation, &ops).await;
    let b = start_node(2, temp.path(), &net, constellation, &ops).await;
    let member = b.node.id();
    let DrainStatus::Drained { gate_epoch, head } = a
        .node
        .drain_member(member, deadline())
        .await
        .expect("drain")
    else {
        panic!("drained")
    };
    assert_eq!(
        a.node
            .remove_drained(DrainRemovalRequest {
                member,
                signed_revoke: sign_removal_revoke(constellation, head, key(9).node_id()),
                expected_head: head,
                gate_epoch
            },)
            .await
            .expect("wrong subject"),
        DrainRemoval::Conflict
    );
    let op = sign_removal_revoke(constellation, head, member);
    assert_eq!(
        a.node
            .remove_drained(DrainRemovalRequest {
                member,
                signed_revoke: op.clone(),
                expected_head: head,
                gate_epoch
            },)
            .await
            .expect("commit"),
        DrainRemoval::Removed
    );
    assert_eq!(
        a.node
            .remove_drained(DrainRemovalRequest {
                member,
                signed_revoke: op,
                expected_head: head,
                gate_epoch
            },)
            .await
            .expect("retry"),
        DrainRemoval::AlreadyRemoved
    );
    assert!(a.node.lift_drain(member).await.is_err());
    a.node.shutdown().await;
    b.node.shutdown().await;
}

fn sign_removal_revoke(
    constellation: core_membership::OpId,
    head: core_membership::OpId,
    subject: super::NodeId,
) -> core_membership::SignedOp {
    use core_membership::{Op, OpHeader, OpPayload, SignedOp};
    SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: Some(constellation),
                issuer: key(1).node_id(),
                parents: [head].into(),
                ts_ms: 3,
            },
            payload: OpPayload::Revoke {
                subject,
                reason: None,
            },
            extensions: std::collections::BTreeMap::new(),
        },
        &key(1),
    )
    .expect("sign")
}
