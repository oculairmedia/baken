//! Manual takeover on real nodes: a user takes an agent over by hand while the constellation's
//! failover is manual, the claim names the actions left uncertain, and the refusals are the
//! judge's (placement-v1 P-45).

use std::collections::{BTreeMap, BTreeSet};
use std::time::Duration;

use core_log::payload::{Action, ActionState, Payload, kind};
use core_log::{AgentLog, EpochOpen, Reason};
use core_membership::{Capability, OpPayload};
use core_node::NodeError;
use core_placement::{FailoverSetting, Gate, MembershipJudge};
use core_proto::bcbor::Value as Cbor;
use core_proto::{AgentId, ConversationId};
use core_store::Store;

use super::{
    Cluster, TestNode, connect, create_on, eventually, fixture, id, key, op, quorum_of_three,
    record, tip, view,
};

/// A replicates the agent to B (and C when given); then every link between the holder and the
/// others is cut.
async fn replicated(cluster: &Cluster, policy_nodes: usize) -> (Vec<TestNode>, AgentId) {
    let mut nodes = Vec::new();
    for n in 1..=u8::try_from(policy_nodes).expect("few nodes") {
        nodes.push(cluster.start(n, None).await);
    }
    let agent = create_on(&nodes[0], &fixture()).await;
    for to in &nodes[1..] {
        connect(&nodes[0], to).await;
        connect(to, &nodes[0]).await;
    }
    eventually("every replica to hold A's line", || {
        nodes[1..]
            .iter()
            .all(|n| tip(n, &agent).is_some() && tip(n, &agent) == tip(&nodes[0], &agent))
    })
    .await;
    (nodes, agent)
}

fn cut_from_holder(cluster: &Cluster, others: &[u8]) {
    for other in others {
        cluster.partition(1, *other);
    }
}

fn manual_policy() -> Cbor {
    FailoverSetting::Manual.policy_value()
}

/// The last `epoch_open` on `node`'s canonical line.
fn last_open(cluster: &Cluster, node: &TestNode, agent: &AgentId) -> EpochOpen {
    let membership = view(cluster.constellation, &cluster.ops);
    let judge = MembershipJudge::new(&membership, Some(agent));
    let log = AgentLog::for_agent(agent, &judge);
    node.store
        .read(|txn| -> Result<EpochOpen, core_store::StoreError> {
            let line = log
                .canonical_line(txn)
                .map_err(|e| core_store::StoreError::Invalid(e.to_string()))?;
            let open = line
                .iter()
                .rev()
                .find(|e| e.kind == kind::EPOCH_OPEN)
                .expect("an open");
            let bytes = txn.blob(&open.payload_hash)?.expect("payload");
            match Payload::decode(open.kind, &bytes).expect("decodes") {
                Payload::EpochOpen(open) => Ok(open),
                _ => unreachable!("kind says epoch_open"),
            }
        })
        .expect("read")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_manual_constellation_never_fails_over_but_a_user_can_take_over() {
    let temp = tempfile::tempdir().expect("tempdir");
    // A short window: if the mode were not manual, B would claim within a second.
    let mut policy = BTreeMap::new();
    policy.insert(0, Cbor::Uint(0));
    policy.insert(1, Cbor::Uint(500));
    policy.insert(3, Cbor::Array(vec![Cbor::Bytes(id(2).as_bytes().to_vec())]));
    let cluster = Cluster::new(temp.path(), Some(Cbor::Map(policy)));
    let (nodes, agent) = replicated(&cluster, 2).await;
    let (a, b) = (&nodes[0], &nodes[1]);
    let before = record(b, &agent).expect("record");
    cut_from_holder(&cluster, &[2]);

    tokio::time::sleep(Duration::from_secs(3)).await;
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    assert!(!b.host.started(), "manual mode never fails over by itself");

    let taken = b.node.agent(&agent).take_over().await.expect("take over");
    assert_eq!(taken.epoch.n, before.epoch.n + 1);
    assert_eq!(taken.epoch.claimant, b.node.id());
    assert!(taken.uncertain.is_empty());
    eventually("B to hold and run the agent", || {
        b.node.gate(&agent).ok() == Some(Gate::Active) && b.host.started()
    })
    .await;
    assert_eq!(last_open(&cluster, b, &agent).reason, Reason::Takeover);

    // The old holder learns of the higher epoch when the link heals and stops executing.
    cluster.heal(1, 2);
    eventually("A to be fenced", || {
        a.node.gate(&agent).ok() != Some(Gate::Active)
    })
    .await;
    for node in nodes {
        node.node.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_automatic_constellation_fails_over_by_itself_after_the_window() {
    let temp = tempfile::tempdir().expect("tempdir");
    let mut policy = BTreeMap::new();
    policy.insert(0, Cbor::Uint(1));
    policy.insert(1, Cbor::Uint(500));
    policy.insert(2, Cbor::Uint(100));
    policy.insert(3, Cbor::Array(vec![Cbor::Bytes(id(2).as_bytes().to_vec())]));
    let cluster = Cluster::new(temp.path(), Some(Cbor::Map(policy)));
    let (nodes, agent) = replicated(&cluster, 2).await;
    cut_from_holder(&cluster, &[2]);
    let b = &nodes[1];
    eventually("B to fail over", || {
        b.node.gate(&agent).ok() == Some(Gate::Active) && b.host.started()
    })
    .await;
    assert_eq!(last_open(&cluster, b, &agent).reason, Reason::Failover);
    for node in nodes {
        node.node.shutdown().await;
    }
}

fn started(key_text: &str, call: &str, conversation: &str, state: ActionState) -> Payload {
    Payload::ActionStatus {
        idempotency_key: key_text.into(),
        tool_call_id: call.into(),
        conversation_id: ConversationId::new(conversation),
        state,
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_takeover_lists_the_actions_the_old_holder_left_unfinished() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), Some(manual_policy()));
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    // The holder started two tool calls and finished one before it went away.
    let membership = view(cluster.constellation, &cluster.ops);
    let judge = MembershipJudge::new(&membership, Some(&agent));
    let log = AgentLog::for_agent(&agent, &judge);
    a.store
        .write(|txn| {
            for payload in [
                started("k-mail", "call-mail", "conv-1", ActionState::Started),
                started("k-read", "call-read", "conv-1", ActionState::Started),
                started("k-read", "call-read", "conv-1", ActionState::Finished),
            ] {
                log.append(txn, &key(1), &payload, 1_764_300_000_000)?;
            }
            Ok::<_, core_log::LogError>(())
        })
        .expect("signed statuses");
    let b = cluster.start(2, None).await;
    connect(&a, &b).await;
    connect(&b, &a).await;
    eventually("B to replicate the statuses", || {
        tip(&b, &agent).is_some() && tip(&b, &agent) == tip(&a, &agent)
    })
    .await;
    cluster.partition(1, 2);

    let taken = b.node.agent(&agent).take_over().await.expect("take over");
    let listed: Vec<&str> = taken
        .uncertain
        .iter()
        .map(|action| action.idempotency_key.as_str())
        .collect();
    assert_eq!(listed, ["k-mail"]);
    let Action {
        tool_call_id,
        conversation_id,
        ..
    } = &taken.uncertain[0];
    assert_eq!(tool_call_id, "call-mail");
    assert_eq!(*conversation_id, ConversationId::new("conv-1"));
    // The same list is in the signed claim, so every device reads it from the log.
    assert_eq!(last_open(&cluster, &b, &agent).uncertain, taken.uncertain);
    a.node.shutdown().await;
    b.node.shutdown().await;
}

async fn refusal(node: &TestNode, agent: &AgentId) -> String {
    match node.node.agent(agent).take_over().await {
        Err(NodeError::Refused(code)) => code,
        other => panic!("expected a refusal, got {other:?}"),
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_takeover_is_refused_with_the_reason_a_user_can_act_on() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), Some(manual_policy()));
    let (nodes, agent) = replicated(&cluster, 2).await;
    let (a, b) = (&nodes[0], &nodes[1]);
    let c = cluster.start(3, None).await;

    assert_eq!(refusal(a, &agent).await, "already_holder");
    assert_eq!(refusal(&c, &agent).await, "unknown_agent");

    let removal = |capability: &str| {
        op(
            OpPayload::Grant {
                subject: id(2),
                caps_add: BTreeSet::new(),
                caps_remove: BTreeSet::from([Capability::new(capability).expect("capability")]),
            },
            BTreeSet::from([cluster.ops.last().expect("head").id()]),
            Some(cluster.constellation),
            5,
        )
    };
    assert!(
        b.node
            .membership()
            .insert([removal(Capability::NODE_TAKEOVER)])
            .expect("withdraw takeover")
    );
    assert_eq!(refusal(b, &agent).await, "no_takeover");
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);
    assert!(!b.host.started());
    c.node.shutdown().await;
    for node in nodes {
        node.node.shutdown().await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_takeover_under_a_quorum_policy_is_refused_until_it_can_gather_a_certificate() {
    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(BTreeMap::from([(5, quorum_of_three())]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let (nodes, agent) = replicated(&cluster, 2).await;
    assert_eq!(refusal(&nodes[1], &agent).await, "quorum_unsupported");
    assert_eq!(nodes[1].node.gate(&agent).expect("gate"), Gate::NotHolder);
    for node in nodes {
        node.node.shutdown().await;
    }
}
