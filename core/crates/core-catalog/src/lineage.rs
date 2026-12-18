//! Client branches in the session tree (catalog-v1 §3.4, §6.4): the forks, edits, reruns and
//! asides a person makes from a conversation. The agent's holder records each one as a child of the
//! conversation it came from, so every node and every shell reads one lineage. Nothing on a client
//! keeps it.
//!
//! A branch whose parent the tree does not hold yet (a conversation older than the tree) also
//! inserts that parent as a `root`. Recording the same branch again changes nothing; recording a
//! conversation already in the tree under another parent or kind is refused, because node
//! identity fields are immutable.

use automerge::transaction::Transactable;
use serde::Deserialize;
use serde_json::Value;

use crate::canonical::{canonical_view, values_of, winner};
use crate::error::CatalogError;
use crate::model::{ActorRef, Detail, ForkPoint, NewNode, NodeKind};
use crate::write::{check_node, ensure_live, put_node};

/// What a holder records for one client branch.
#[derive(Clone, Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct BranchRequest {
    /// The agent whose tree holds both conversations.
    pub agent_id: String,
    /// The new conversation.
    pub conversation_id: String,
    /// The conversation it was made from.
    pub parent_id: String,
    /// `fork`, `edit`, `rerun` or `aside`.
    pub kind: NodeKind,
    /// The message the person acted on: the fork's last shared message, the replaced or re-sent
    /// prompt, or the aside's anchor. Required for `edit` and `rerun`.
    pub message_id: Option<String>,
}

/// Who records a branch, and when.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Recorder {
    /// The recording node.
    pub by: ActorRef,
    /// The node's wall clock.
    pub at_ms: i64,
}

/// The kinds a client branch may take.
pub const CLIENT_KINDS: [NodeKind; 4] = [
    NodeKind::Fork,
    NodeKind::Edit,
    NodeKind::Rerun,
    NodeKind::Aside,
];

/// The session-tree node for `request`.
///
/// # Errors
///
/// [`CatalogError::Schema`] for a kind that is not a client branch, a blank or self-referencing
/// id, or an edit or rerun without its message.
pub fn branch_node(request: &BranchRequest, recorder: &Recorder) -> Result<NewNode, CatalogError> {
    let ids = [
        &request.agent_id,
        &request.conversation_id,
        &request.parent_id,
    ];
    if ids.iter().any(|id| id.trim().is_empty()) {
        return Err(CatalogError::Schema(
            "a branch needs its agent and both conversations".into(),
        ));
    }
    if request.conversation_id == request.parent_id {
        return Err(CatalogError::Schema(
            "a conversation cannot branch from itself".into(),
        ));
    }
    let message = request
        .message_id
        .clone()
        .filter(|id| !id.trim().is_empty());
    let detail = detail(request.kind, message.clone())?;
    let shares_message = matches!(request.kind, NodeKind::Fork | NodeKind::Aside);
    Ok(NewNode {
        id: request.conversation_id.clone(),
        agent_id: request.agent_id.clone(),
        parent_id: Some(request.parent_id.clone()),
        kind: request.kind,
        fork_point: Some(ForkPoint {
            last_shared_message_id: message.filter(|_| shares_message),
            ..ForkPoint::default()
        }),
        created_by: recorder.by.clone(),
        created_at_ms: recorder.at_ms,
        title: None,
        title_source: None,
        last_activity_at_ms: None,
        deleted_at_ms: None,
        detail,
    })
}

fn detail(kind: NodeKind, message: Option<String>) -> Result<Detail, CatalogError> {
    let needs_message = || CatalogError::Schema(format!("a {} needs its message", kind.as_str()));
    match kind {
        NodeKind::Fork => Ok(Detail::None {}),
        NodeKind::Edit => Ok(Detail::Edit {
            replaced_message_id: message.ok_or_else(needs_message)?,
        }),
        NodeKind::Rerun => Ok(Detail::Rerun {
            rerun_message_id: message.ok_or_else(needs_message)?,
        }),
        NodeKind::Aside => Ok(Detail::Aside {
            anchor_message_id: message,
            returned_at_ms: None,
            summary_message_id: None,
        }),
        other => Err(CatalogError::Schema(format!(
            "{} is not a client branch",
            other.as_str()
        ))),
    }
}

/// The `root` node a branch's parent gets when the tree does not hold it yet.
fn root_of(child: &NewNode, parent: &str) -> NewNode {
    NewNode {
        id: parent.to_owned(),
        parent_id: None,
        kind: NodeKind::Root,
        fork_point: None,
        detail: Detail::None {},
        ..child.clone()
    }
}

/// Records `child` in the agent document of `tree`, inserting its parent as a root when the tree
/// lacks it. Returns whether anything was written.
///
/// # Errors
///
/// [`CatalogError::Schema`] for another agent's document, a node that is not a client branch, or a
/// conversation already recorded under another parent or kind; a refused value; an Automerge error.
pub fn record_branch<T: Transactable>(
    doc: &mut T,
    tree: &str,
    child: &NewNode,
) -> Result<bool, CatalogError> {
    ensure_live(doc)?;
    if !CLIENT_KINDS.contains(&child.kind) {
        return Err(CatalogError::Schema("expected a client branch".into()));
    }
    let root = canonical_view(doc);
    if root["agentId"].as_str() != Some(tree) || child.agent_id != tree {
        return Err(CatalogError::Schema("another agent's conversation".into()));
    }
    if let Some(existing) = recorded(&root, &child.id) {
        return same_branch(existing, child)
            .then_some(false)
            .ok_or_else(|| {
                CatalogError::Schema(format!("conversation {} is already recorded", child.id))
            });
    }
    let parent = child.parent_id.as_deref().unwrap_or_default();
    // Check both nodes first, so a refused value never leaves the parent written alone.
    let missing_root = (!held(&root, parent)).then(|| root_of(child, parent));
    check_node(child)?;
    if let Some(parent) = &missing_root {
        check_node(parent)?;
        put_node(doc, parent)?;
    }
    put_node(doc, child)?;
    Ok(true)
}

/// The winning node map stored under `id`, if any concurrent container holds one.
fn recorded<'a>(root: &'a Value, id: &str) -> Option<&'a Value> {
    values_of(&root["conversations"])
        .into_iter()
        .find_map(|map| map.get(id))
        .map(winner)
}

/// Whether the tree holds `id` live, deleted or retired.
fn held(root: &Value, id: &str) -> bool {
    ["conversations", "deleted", crate::replay::KEY]
        .into_iter()
        .any(|key| {
            values_of(&root[key])
                .iter()
                .any(|map| map.get(id).is_some())
        })
}

fn same_branch(existing: &Value, child: &NewNode) -> bool {
    let field = |key: &str| existing.get(key).map(winner).and_then(Value::as_str);
    field("parentId") == child.parent_id.as_deref() && field("kind") == Some(child.kind.as_str())
}
