//! Tests: manual takeover and the failover setting over the exported surface. Two desktop nodes on
//! one in-process network replicate an agent; with the link cut, B takes the agent over by hand and
//! its refusals name stable codes; the failover setting reads back what the constellation signed.

use std::sync::Arc;

use super::{Hooks, ReadyHost, constellation, eventually, move_pair, options};
use crate::{
    CoreError, CoreNode, FailoverPolicyRequest, FailoverSetting, GenesisRequest, InProcessNetwork,
    Transport, sign_failover_policy, sign_genesis_op,
};

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_user_takes_the_agent_over_by_hand_and_the_old_holder_is_fenced() {
    const AGENT: &str = "agent-takeover";
    let pair = move_pair(AGENT, None).await;
    // The holder is refused: it already holds the agent. The replica is not.
    assert!(matches!(
        pair.a.take_over_agent(AGENT.into()).await,
        Err(CoreError::Refused { reason }) if reason == "already_holder"
    ));
    let before = pair
        .b
        .placement(AGENT.into())
        .await
        .expect("placement")
        .expect("replicated");

    let taken = pair
        .b
        .take_over_agent(AGENT.into())
        .await
        .expect("take over");
    assert_eq!(taken.epoch_n, before.epoch_n + 1);
    assert_eq!(taken.epoch_claimant, pair.id_b);
    assert!(taken.uncertain.is_empty());
    let after = pair
        .b
        .placement(AGENT.into())
        .await
        .expect("placement")
        .expect("held");
    assert_eq!(after.holder_node_id.as_deref(), Some(pair.id_b.as_str()));
    super::wait_for_gate(&pair.b, AGENT, "active").await;
    // A learns the higher epoch over the live link and stops executing.
    eventually("A to be fenced", || async {
        pair.a
            .placement(AGENT.into())
            .await
            .ok()
            .flatten()
            .is_some_and(|status| status.gate != "active")
    })
    .await;
    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_takeover_of_an_agent_the_node_never_saw_is_refused_unknown_agent() {
    let constellation = constellation();
    let dir = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let node = CoreNode::new(
        options(
            dir.path(),
            &constellation.id,
            vec![constellation.genesis.clone()],
        ),
        Transport::InProcess { network },
        Arc::new(ReadyHost::default()),
        Hooks::new(1),
    )
    .expect("node");
    assert!(matches!(
        node.take_over_agent("agent-nobody".into()).await,
        Err(CoreError::NotRunning)
    ));
    node.start().await.expect("start");
    assert!(matches!(
        node.take_over_agent("agent-nobody".into()).await,
        Err(CoreError::Refused { reason }) if reason == "unknown_agent"
    ));
    assert_eq!(
        node.failover_setting("agent-nobody".into())
            .await
            .expect("read"),
        None
    );
    node.stop().await.expect("stop");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_signed_setting_is_what_the_replica_that_would_claim_reads_back() {
    const AGENT: &str = "agent-setting";
    let pair = move_pair(AGENT, None).await;
    // B is the replica that would claim. Between two desktop nodes the default is automatic with
    // the five minute window. (The holder cannot say: the core never learns its peers' classes,
    // so from A's side no other node is an automatic candidate, placement-v1 P-40.)
    assert_eq!(
        pair.b.failover_setting(AGENT.into()).await.expect("read"),
        Some(FailoverSetting::Automatic { after_ms: 300_000 })
    );
    let constellation = constellation().id;
    for setting in [
        FailoverSetting::Manual,
        FailoverSetting::Automatic { after_ms: 60_000 },
    ] {
        let parents = pair.a.membership_heads().expect("heads");
        let signed = sign_failover_policy(
            vec![1; 32],
            FailoverPolicyRequest {
                constellation: constellation.clone(),
                parents,
                setting,
                ts_ms: 10,
            },
        )
        .expect("signed");
        assert!(
            pair.a
                .add_membership_ops(vec![signed.envelope])
                .await
                .expect("applied")
        );
        eventually("the setting to reach the replica", || async {
            pair.b.failover_setting(AGENT.into()).await.ok().flatten() == Some(setting)
        })
        .await;
    }
    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
}

#[test]
fn a_policy_signer_rejects_a_bad_key_and_a_bad_parent() {
    let genesis = sign_genesis_op(
        vec![1; 32],
        GenesisRequest {
            node_name: None,
            label: None,
            catalog_root: vec![0; 16],
            ts_ms: 1,
        },
    )
    .expect("genesis");
    let request = |parents: Vec<String>| FailoverPolicyRequest {
        constellation: genesis.op_id.clone(),
        parents,
        setting: FailoverSetting::Manual,
        ts_ms: 2,
    };
    assert!(matches!(
        sign_failover_policy(vec![1; 5], request(vec![genesis.op_id.clone()])),
        Err(CoreError::InvalidArgument { .. })
    ));
    assert!(matches!(
        sign_failover_policy(vec![1; 32], request(vec!["not-hex".into()])),
        Err(CoreError::InvalidArgument { .. })
    ));
    assert!(sign_failover_policy(vec![1; 32], request(vec![genesis.op_id.clone()])).is_ok());
}
