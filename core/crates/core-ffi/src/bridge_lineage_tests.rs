//! Tests: catalog-v1 §6.4 client branches over the exported surface. The agent's holder records a
//! branch in the session tree; a member that is not the holder is refused, and reads the branch
//! from its own replica once the tree has reached it.

use super::{eventually, move_pair};
use crate::{CoreError, CoreNode};

const AGENT: &str = "agent-branch";

/// The `BranchRequest` JSON for a fork `conversation` made from `conv-root`.
fn fork_request(conversation: &str) -> String {
    serde_json::json!({
        "agentId": AGENT, "conversationId": conversation, "parentId": "conv-root",
        "kind": "fork", "messageId": "message-1",
    })
    .to_string()
}

/// How a call to record ended, as one comparable value.
fn outcome(result: Result<bool, CoreError>) -> &'static str {
    match result {
        Ok(true) => "recorded",
        Ok(false) => "unchanged",
        Err(CoreError::InvalidArgument { .. }) => "invalid",
        Err(CoreError::Refused { .. }) => "refused",
        Err(_) => "other error",
    }
}

/// `conv-a`'s parent in `node`'s replica of the agent's tree, if it has arrived.
async fn parent_of_conv_a(node: &CoreNode) -> Option<String> {
    let json = node
        .catalog_session_tree_json(AGENT.into())
        .await
        .ok()
        .flatten()?;
    let view: serde_json::Value = serde_json::from_str(&json).expect("agent JSON");
    view["conversations"]["conv-a"]["parentId"]
        .as_str()
        .map(str::to_owned)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_holder_records_a_branch_that_every_member_reads_in_the_tree() {
    let pair = move_pair(AGENT, None).await;
    let outcomes = [
        outcome(pair.a.catalog_record_branch("{}".into()).await),
        outcome(pair.b.catalog_record_branch(fork_request("conv-b")).await),
        outcome(pair.a.catalog_record_branch(fork_request("conv-a")).await),
        outcome(pair.a.catalog_record_branch(fork_request("conv-a")).await),
    ];
    assert_eq!(outcomes, ["invalid", "refused", "recorded", "unchanged"]);

    eventually("B to read conv-a's parent from its replica", || async {
        parent_of_conv_a(&pair.b).await.as_deref() == Some("conv-root")
    })
    .await;
    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
}
