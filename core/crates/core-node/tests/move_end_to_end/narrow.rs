//! DJ-5: ordinary moves should not require a desktop preset or takeover authority.

use core_membership::capability::cap_set;
use core_membership::eval::{Reason, Rejection};

use super::*;

fn admission() -> Vec<SignedOp> {
    let genesis = SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: None,
                issuer: key(1).node_id(),
                parents: BTreeSet::new(),
                ts_ms: 1,
            },
            payload: OpPayload::Genesis {
                caps: Preset::FirstDevice.capabilities(),
                name: Some("node-a".into()),
                label: None,
                catalog_root: CatalogRoot([0; 16]),
            },
            extensions: BTreeMap::new(),
        },
        &key(1),
    )
    .expect("genesis");
    let constellation = genesis.id();
    let add = SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: Some(constellation),
                issuer: key(1).node_id(),
                parents: BTreeSet::from([constellation]),
                ts_ms: 2,
            },
            payload: OpPayload::Add {
                subject: key(2).node_id(),
                caps: cap_set(&["store", "node.replicate", "node.execute"]),
                name: Some("node-b".into()),
            },
            extensions: BTreeMap::new(),
        },
        &key(1),
    )
    .expect("add");
    vec![genesis, add]
}

fn revoke(ops: &[SignedOp], issuer: u8, subject: u8) -> SignedOp {
    SignedOp::sign(
        &Op {
            header: OpHeader {
                constellation: Some(ops[0].id()),
                issuer: key(issuer).node_id(),
                parents: BTreeSet::from([ops[1].id()]),
                ts_ms: 3,
            },
            payload: OpPayload::Revoke {
                subject: key(subject).node_id(),
                reason: None,
            },
            extensions: BTreeMap::new(),
        },
        &key(issuer),
    )
    .expect("sign revoke")
}

fn check_admission(ops: &[SignedOp]) {
    let mut log = MembershipLog::new(ops[0].id());
    for op in ops {
        log.insert(op.clone()).expect("insert");
    }
    assert!(log.evaluate().rejections.is_empty());
    let denied = revoke(ops, 2, 1);
    log.insert(denied.clone()).expect("valid signature");
    assert_eq!(
        log.evaluate().rejections.get(&denied.id()),
        Some(&Rejection::Unauthorized(Reason::IssuerLacksCapability))
    );
}

async fn transfer(from: &TestNode, to: &TestNode, agent: &AgentId, epoch: u64) {
    eventually("replica at source tip", || {
        tip(&to.node, agent).is_some() && tip(&to.node, agent) == tip(&from.node, agent)
    })
    .await;
    let answers = from
        .node
        .move_check(agent, vec![to.node.id()])
        .await
        .expect("holder check");
    let answer = answers[0].clone().expect("target answers");
    assert_eq!(answer.reason, None, "epoch {epoch}: {answer:?}");
    from.node
        .agent(agent)
        .move_to(
            to.node.id(),
            MoveOptions {
                quiesce_timeout_ms: 10_000,
                stop_turn: false,
            },
        )
        .await
        .unwrap_or_else(|err| panic!("move to epoch {epoch}: {err:?}"));
    gate_reads(&to.node, agent, Gate::Active, "target serving").await;
    gate_reads(&from.node, agent, Gate::NotHolder, "source fenced").await;
    assert!(from.node.agent(agent).flush().await.is_err());
    let record = to.node.placement(agent).expect("record").expect("placed");
    assert_eq!(record.epoch.n, epoch);
    assert_eq!(record.epoch.claimant, to.node.id());
}

fn projection_fixture() -> (FixtureStore, BTreeSet<String>) {
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
            .expect("fixture"),
    )
    .expect("json");
    let store = FixtureStore::from_json(&fixture);
    let never: BTreeSet<String> = fixture["never_exported"]
        .as_array()
        .expect("list")
        .iter()
        .map(|p| expand(p.as_str().expect("path"), &store.agent))
        .collect();
    (store, never)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn three_rights_round_trip() {
    let ops = admission();
    check_admission(&ops);
    let constellation = ops[0].id();
    let temp = tempfile::tempdir().expect("tempdir");
    // Restart before replication: same roots, keys and signed bootstrap, fresh transport.
    let first = start_node(
        2,
        temp.path(),
        &InProcessNetwork::new(),
        constellation,
        &ops,
    )
    .await;
    first.node.shutdown().await;
    let network = InProcessNetwork::new();
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    for node in [&a.node, &b.node] {
        assert_eq!(
            node.membership().view().capabilities_of(&b.node.id()),
            &cap_set(&["store", "node.replicate", "node.execute"])
        );
    }
    let (store, never) = projection_fixture();
    let agent = AgentId::new(store.agent.clone());

    // Node A holds the agent: letta-code's store is on its disk; genesis exports it.
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    a.node.create_agent(&agent).await.expect("create agent");
    assert_eq!(a.node.gate(&agent).expect("gate"), Gate::Active);

    // A turn through the runtime host, exported and journalled.
    a.host.turn(&a.backend, &store, 1);
    let handle_a = a.node.agent(&agent);
    handle_a.flush().await.expect("flush");
    let feed_seq = handle_a
        .append_feed(FeedEntry {
            conversation_id: ConversationId::new(format!("default:{}", store.agent)),
            turn: "turn-1".into(),
            kind: "turn_closed".into(),
            entry: br#"{"type":"turn_closed","turn":"turn-1"}"#.to_vec(),
            replaces_feed_seq: None,
        })
        .await
        .expect("feed");
    assert_eq!(feed_seq, 1);

    // Replication to B.
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate A's line", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;
    assert_eq!(b.node.gate(&agent).expect("gate"), Gate::NotHolder);

    assert!(matches!(
        b.node.agent(&agent).take_over().await,
        Err(NodeError::Refused(code)) if code == "no_takeover"
    ));
    transfer(&a, &b, &agent, 2).await;
    assert_rebuilt_store(&a, &b, &store, &never);
    b.host.turn(&b.backend, &store, 2);
    b.node.agent(&agent).flush().await.expect("flush on B");
    transfer(&b, &a, &agent, 3).await;
    let repo = |node: &TestNode| layout::to_native(&node.backend, &store.repo);
    assert!(repo(&a).join("turns/2.md").is_file());
    assert_eq!(tree(&repo(&a)), tree(&repo(&b)));

    let removal = revoke(&ops, 1, 2);
    for node in [&a.node, &b.node] {
        node.add_membership_ops(vec![removal.clone()])
            .await
            .expect("owner revokes");
        assert!(!node.membership().view().is_member(&b.node.id()));
    }
    assert!(
        b.node
            .create_agent(&AgentId::new("retired".to_owned()))
            .await
            .is_err()
    );
    assert!(b.node.agent(&agent).take_over().await.is_err());
    a.node.shutdown().await;
    b.node.shutdown().await;
}
