use std::{collections::BTreeMap, sync::Arc, time::Duration};

use core_carrier::in_process::InProcessNetwork;
use core_membership::{Op, OpHeader, OpId, OpPayload, SignedOp};
use core_node::{DrainRemoval, DrainRemovalRequest, DrainStatus, NodeError};
use tokio::time::Instant;

use super::{AgentId, MemoryStore, NodeId, key, membership, start_node, start_node_with_store};

fn deadline() -> Instant {
    Instant::now() + Duration::from_secs(2)
}

fn sign_at(constellation: OpId, head: OpId, payload: OpPayload) -> SignedOp {
    SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: Some(constellation),
                issuer: key(1).node_id(),
                parents: [head].into(),
                ts_ms: 3,
            },
            payload,
            extensions: BTreeMap::new(),
        },
        &key(1),
    )
    .expect("sign")
}

fn revoke(constellation: OpId, head: OpId, subject: NodeId) -> SignedOp {
    sign_at(
        constellation,
        head,
        OpPayload::Revoke {
            subject,
            reason: None,
        },
    )
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn lift_and_revoke_cannot_both_win() {
    for lift_first in [true, false] {
        let temp = tempfile::tempdir().expect("tempdir");
        let network = InProcessNetwork::new();
        let (constellation, ops) = membership(None);
        let a = start_node(1, temp.path(), &network, constellation, &ops).await;
        let b = start_node(2, temp.path(), &network, constellation, &ops).await;
        let member = b.node.id();
        let DrainStatus::Drained { gate_epoch, head } = a
            .node
            .drain_member(member, deadline())
            .await
            .expect("drain")
        else {
            panic!("drained")
        };
        let remove = a.node.remove_drained(DrainRemovalRequest {
            member,
            signed_revoke: revoke(constellation, head, member),
            expected_head: head,
            gate_epoch,
        });
        let lift = a.node.lift_drain(member);
        let (removed, lifted) = if lift_first {
            let (lifted, removed) = tokio::join!(biased; lift, remove);
            (removed, lifted)
        } else {
            tokio::join!(biased; remove, lift)
        };
        if removed.expect("remove") == DrainRemoval::Removed {
            assert!(lifted.is_err());
            assert_eq!(
                b.node.create_agent(&AgentId::new("closed")).await,
                Err(NodeError::Refused("member_draining".into()))
            );
        } else {
            lifted.expect("lift wins");
            assert!(a.node.membership().view().is_member(&member));
        }
        a.node.shutdown().await;
        b.node.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn reopen_at_each_drain_boundary_and_replay_exactly_one_revoke() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let db = temp.path().join("requester.sqlite");
    let start = || {
        let store = core_store_sqlite::SqliteStore::open(&db).expect("open requester store");
        start_node_with_store(
            1,
            temp.path(),
            &network,
            (constellation, &ops),
            Arc::new(store),
        )
    };
    // This exercises persisted state across an in-process drop, not OS process-kill durability.
    let crash = |a: super::TestNode<core_store_sqlite::SqliteStore>| {
        network.stop(&a.node.id());
        drop(a);
    };
    let a = start().await;
    let member = key(2).node_id();
    assert_eq!(
        a.node
            .drain_member(member, deadline())
            .await
            .expect("offline"),
        DrainStatus::Unknown
    );
    crash(a);
    let a = start().await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    let DrainStatus::Drained { gate_epoch, head } = a
        .node
        .drain_member(member, deadline())
        .await
        .expect("drain")
    else {
        panic!("drained")
    };
    crash(a);
    let op = revoke(constellation, head, member);
    for expected in [DrainRemoval::Removed, DrainRemoval::AlreadyRemoved] {
        let a = start().await;
        assert_eq!(
            a.node
                .remove_drained(DrainRemovalRequest {
                    member,
                    signed_revoke: op.clone(),
                    expected_head: head,
                    gate_epoch
                },)
                .await
                .expect("remove"),
            expected
        );
        let log = a.node.membership().ops();
        assert_eq!(log.iter().filter(|op| matches!(&op.op().payload, OpPayload::Revoke { subject, .. } if *subject == member)).count(), 1);
        crash(a);
    }
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn changed_head_invalidates_a_drain_proof() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    let member = b.node.id();
    let DrainStatus::Drained { gate_epoch, head } = a
        .node
        .drain_member(member, deadline())
        .await
        .expect("drain")
    else {
        panic!("drained")
    };
    let change = revoke(constellation, head, key(9).node_id());
    let change_id = change.id();
    let mut hook_called = false;
    let result = a
        .node
        .remove_drained_after_attestation(
            DrainRemovalRequest {
                member,
                signed_revoke: revoke(constellation, head, member),
                expected_head: head,
                gate_epoch,
            },
            || {
                hook_called = true;
                tokio::task::block_in_place(|| {
                    assert!(
                        tokio::runtime::Handle::current()
                            .block_on(a.node.add_membership_ops(vec![change]))
                            .expect("change head")
                    );
                });
            },
        )
        .await
        .expect("remove");
    assert!(hook_called, "fresh attestation was accepted");
    assert_eq!(result, DrainRemoval::Conflict);
    assert_eq!(a.node.membership().heads(), [change_id]);
    assert!(a.node.membership().view().is_member(&member));
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn moves_racing_revoke_leave_the_agent_with_a_holder() {
    let (mut move_wins, mut revoke_wins) = (0, 0);
    for move_first in [true, false, true, false, true, false] {
        let temp = tempfile::tempdir().expect("tempdir");
        let (a, b, agent, options) = super::holder_with_a_turn_in_flight(temp.path()).await;
        a.host.finish_turn();
        let member = b.node.id();
        let constellation = membership(None).0;
        let head = a.node.membership().heads()[0];
        let handle = a.node.agent(&agent);
        let moves = futures::future::join_all((0..6).map(|_| handle.move_to(member, options)));
        let drain = || a.node.drain_member(member, deadline());
        // Control which operation crosses admission first; do not rely on TCP or scheduler timing.
        let (proof, attempts) = if move_first {
            let attempts = moves.await;
            (drain().await.expect("drain after move"), attempts)
        } else {
            let (proof, attempts) = tokio::join!(biased; drain(), moves);
            (proof.expect("concurrent drain"), attempts)
        };
        let gate_epoch = match proof {
            DrainStatus::Drained { gate_epoch, .. } => gate_epoch,
            DrainStatus::Blocked { .. } => 1,
            DrainStatus::Unknown => panic!("drain statement missing"),
        };
        let removed = a
            .node
            .remove_drained(DrainRemovalRequest {
                member,
                signed_revoke: revoke(constellation, head, member),
                expected_head: head,
                gate_epoch,
            })
            .await
            .expect("remove");
        let record = a
            .node
            .placement(&agent)
            .expect("placement")
            .expect("known agent");
        if attempts.iter().any(Result::is_ok) {
            assert_eq!(removed, DrainRemoval::Blocked);
            assert_eq!(record.holder(), Some(member));
            move_wins += 1;
        } else {
            assert_eq!(removed, DrainRemoval::Removed);
            assert_eq!(record.holder(), Some(a.node.id()));
            revoke_wins += 1;
        }
        a.node.shutdown().await;
        b.node.shutdown().await;
    }
    assert_eq!((move_wins, revoke_wins), (3, 3));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn revoked_member_rejects_raw_lift_before_and_after_restart() {
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let store = Arc::new(MemoryStore::new());
    let start = || {
        start_node_with_store(
            2,
            temp.path(),
            &network,
            (constellation, &ops),
            Arc::clone(&store),
        )
    };
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start().await;
    let member = b.node.id();
    let DrainStatus::Drained { gate_epoch, head } = a
        .node
        .drain_member(member, deadline())
        .await
        .expect("drain")
    else {
        panic!("drained")
    };
    let op = revoke(constellation, head, member);
    assert_eq!(
        a.node
            .remove_drained(DrainRemovalRequest {
                member,
                signed_revoke: op.clone(),
                expected_head: head,
                gate_epoch
            },)
            .await
            .expect("remove"),
        DrainRemoval::Removed
    );
    b.node
        .add_membership_ops(vec![op])
        .await
        .expect("deliver revoke");
    assert_revoked_gate_closed(&network, &b).await;
    b.node.shutdown().await;
    let b = start().await;
    assert_revoked_gate_closed(&network, &b).await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

async fn assert_revoked_gate_closed(network: &InProcessNetwork, member: &super::TestNode) {
    use core_carrier::{NodeAddr, VerifiedPeer};
    use core_node::wire::{PLACE_ALPN, send_one};
    use core_placement::PlaceMessage;
    let id = member.node.id();
    assert!(!member.node.membership().view().is_member(&id));
    for sender in [key(1).node_id(), key(9).node_id()] {
        let carrier = network.carrier(VerifiedPeer::Node(sender));
        let request = PlaceMessage::DrainRequest {
            nonce: 17,
            set: false,
        };
        let result = send_one(
            &carrier,
            &NodeAddr::new(id),
            PLACE_ALPN,
            request.encode_body(),
        )
        .await;
        if sender == key(1).node_id() {
            result.expect("owner reached revoked member");
        }
        assert_eq!(
            member.node.create_agent(&AgentId::new("closed")).await,
            Err(NodeError::Refused("member_draining".into()))
        );
    }
}
