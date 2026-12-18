//! catalog-v1 §6.4: client branches recorded in the session tree, from the shared
//! `lineage/branches.json` fixture the Kotlin client also reads, and two writers that record
//! branches while apart and converge on one tree once their changes meet.

mod common;

use automerge::AutoCommit;
use common::{doc, fixture_path, node};
use core_catalog::lineage::{BranchRequest, Recorder, branch_node, record_branch};
use core_catalog::model::ActorRef;
use core_catalog::model::NodeKind::{Aside, Edit, Fork, Rerun};
use core_catalog::view::AgentView;
use core_catalog::write::{self, Genesis};
use core_catalog::{CatalogError, CatalogView, DocClass, ViewContext, view};
use serde_json::{Value, json};

fn fixture() -> Value {
    let text = std::fs::read_to_string(fixture_path("lineage/branches.json")).expect("fixture");
    serde_json::from_str(&text).expect("json")
}

fn agent_doc(n: u8, agent: &str) -> AutoCommit {
    let mut d = doc(n);
    write::genesis(
        &mut d,
        DocClass::Agent,
        &Genesis {
            constellation_id: "c".repeat(64),
            created_at_ms: 0,
            agent_id: Some(agent.to_owned()),
            name: None,
        },
    )
    .expect("genesis");
    d.commit();
    d
}

fn recorder(n: u8) -> Recorder {
    Recorder {
        by: ActorRef::node(node(n).to_hex()),
        at_ms: 1_000,
    }
}

fn record(
    d: &mut AutoCommit,
    tree: &str,
    request: &BranchRequest,
    n: u8,
) -> Result<bool, CatalogError> {
    let child = branch_node(request, &recorder(n))?;
    let written = record_branch(d, tree, &child)?;
    d.commit();
    Ok(written)
}

fn tree_of(d: &AutoCommit) -> AgentView {
    let root = core_catalog::canonical::canonical_view(d);
    match view(DocClass::Agent, &root, &ViewContext::default()) {
        CatalogView::Agent(agent) => agent,
        other => panic!("not an agent view: {other:?}"),
    }
}

fn shape(tree: &AgentView) -> Value {
    let nodes: serde_json::Map<String, Value> = tree
        .conversations
        .iter()
        .map(|(id, node)| {
            (
                id.clone(),
                json!({ "parentId": node.parent_id, "kind": node.kind.as_str() }),
            )
        })
        .collect();
    Value::Object(nodes)
}

#[test]
fn the_holder_records_every_client_branch_in_the_tree() {
    let script = fixture();
    let tree = script["agentId"].as_str().expect("agent");
    let mut d = agent_doc(1, tree);
    for step in script["steps"].as_array().expect("steps") {
        let request: BranchRequest =
            serde_json::from_value(step["request"].clone()).expect("request decodes");
        let outcome = match record(&mut d, tree, &request, 1) {
            Ok(true) => "recorded",
            Ok(false) => "unchanged",
            Err(_) => "refused",
        };
        assert_eq!(outcome, step["expect"].as_str().expect("expect"), "{step}");
    }
    let view = tree_of(&d);
    assert_eq!(shape(&view), script["expectedTree"]);
    assert!(view.violations.is_empty(), "{:?}", view.violations);
    let edit = &view.conversations["conv-edit"];
    assert_eq!(edit.detail["replacedMessageId"], "message-5");
    let fork = &view.conversations["conv-fork"];
    let point = fork.fork_point.as_ref().expect("fork point");
    assert_eq!(point.last_shared_message_id.as_deref(), Some("message-3"));
    assert_eq!(
        view.conversations["conv-aside"].detail["anchorMessageId"],
        "message-4"
    );
}

#[test]
fn a_branch_carrying_a_secret_or_a_host_path_is_refused() {
    let mut d = agent_doc(1, "agent-a");
    for message in [
        "sk-abcdefghijklmnopqrstuvwxyz0123456789",
        "/home/someone/notes.txt",
    ] {
        let request = BranchRequest {
            agent_id: "agent-a".into(),
            conversation_id: "conv-fork".into(),
            parent_id: "conv-root".into(),
            kind: Edit,
            message_id: Some(message.into()),
        };
        assert!(
            matches!(
                record(&mut d, "agent-a", &request, 1),
                Err(CatalogError::Refused { .. })
            ),
            "{message}"
        );
    }
    assert!(tree_of(&d).conversations.is_empty());
}

#[test]
fn two_writers_branching_while_apart_converge_on_one_tree() {
    let mut base = agent_doc(1, "agent-a");
    let mut a = base.fork().with_actor(common::actor(1));
    let mut b = base.fork().with_actor(common::actor(2));
    let branch = |id: &str, parent: &str, kind| BranchRequest {
        agent_id: "agent-a".into(),
        conversation_id: id.into(),
        parent_id: parent.into(),
        kind,
        message_id: Some("message-1".into()),
    };
    // Both record the same root and the same fork, and each its own branches.
    record(&mut a, "agent-a", &branch("conv-1", "conv-root", Fork), 1).expect("a fork");
    record(&mut a, "agent-a", &branch("conv-2", "conv-1", Edit), 1).expect("a edit");
    record(&mut b, "agent-a", &branch("conv-1", "conv-root", Fork), 2).expect("b fork");
    record(&mut b, "agent-a", &branch("conv-3", "conv-root", Rerun), 2).expect("b rerun");
    record(&mut b, "agent-a", &branch("conv-4", "conv-3", Aside), 2).expect("b aside");
    let mut left = a.fork();
    left.merge(&mut b.fork()).expect("merge");
    let mut right = b.fork();
    right.merge(&mut a.fork()).expect("merge");
    assert_eq!(left.get_heads(), right.get_heads());
    let (l, r) = (tree_of(&left), tree_of(&right));
    assert_eq!(l, r);
    assert_eq!(
        shape(&l),
        json!({
            "conv-root": { "parentId": null, "kind": "root" },
            "conv-1": { "parentId": "conv-root", "kind": "fork" },
            "conv-2": { "parentId": "conv-1", "kind": "edit" },
            "conv-3": { "parentId": "conv-root", "kind": "rerun" },
            "conv-4": { "parentId": "conv-3", "kind": "aside" },
        })
    );
    // The same branch from both sides is one node, never an orphan or a flagged change.
    assert!(l.conversations.values().all(|node| !node.orphan));
    assert!(
        l.violations.iter().all(|v| v.reason != "immutable_changed"),
        "{:?}",
        l.violations
    );
}
