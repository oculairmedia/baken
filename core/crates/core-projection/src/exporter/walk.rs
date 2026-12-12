//! One scan's walk of the backend (A1-1, A1-2): the replicated files of an agent tree, and the
//! unclassified paths found on the way.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};

use serde_json::Value;

use crate::layout::{
    self, CONVERSATIONS_DIR, ConversationKey, DirClass, PathClass, classify, classify_dir,
    conversation_key,
};

/// The paths one scan reads: the replicated files of the agents in scope, and the unclassified
/// paths it came across.
#[derive(Default)]
pub(super) struct Walk {
    pub(super) files: Vec<String>,
    pub(super) unclassified: Vec<String>,
}

/// Walks one backend, remembering the owner of each conversation whose record it has read.
pub(super) struct Walker {
    root: PathBuf,
    owners: BTreeMap<String, String>,
}

impl Walker {
    pub(super) const fn new(root: PathBuf) -> Self {
        Self {
            root,
            owners: BTreeMap::new(),
        }
    }

    /// The replicated files of the agents in `scope`, as backend-relative paths, and the
    /// unclassified paths of the backend's shared directories and the scope's conversations.
    pub(super) fn walk(&mut self, scope: &BTreeSet<String>) -> Walk {
        let mut walk = Walk::default();
        let records = scope.iter().map(|agent| layout::agent_record_path(agent));
        let settings = scope.iter().flat_map(|agent| layout::settings_paths(agent));
        for path in records.chain(settings) {
            if layout::to_native(&self.root, &path).is_file() && !walk.files.contains(&path) {
                walk.files.push(path);
            }
        }
        self.walk_dir("", scope, &mut walk);
        walk
    }

    /// Visits the entries of `dir` (backend-relative, `""` for the root) in name order.
    fn walk_dir(&mut self, dir: &str, scope: &BTreeSet<String>, walk: &mut Walk) {
        for (path, is_dir) in self.children(dir) {
            if is_dir {
                self.visit_dir(&path, scope, walk);
            } else {
                visit_file(path, walk);
            }
        }
    }

    /// The entries of `dir` as backend-relative paths, sorted, each with whether it is a
    /// directory. An unreadable directory has none.
    fn children(&self, dir: &str) -> Vec<(String, bool)> {
        let native = if dir.is_empty() {
            self.root.clone()
        } else {
            layout::to_native(&self.root, dir)
        };
        let Ok(entries) = std::fs::read_dir(&native) else {
            return Vec::new();
        };
        let mut children: Vec<(String, bool)> = entries
            .flatten()
            .map(|entry| {
                let name = entry.file_name().to_string_lossy().into_owned();
                let path = if dir.is_empty() {
                    name
                } else {
                    format!("{dir}/{name}")
                };
                (path, entry.file_type().is_ok_and(|kind| kind.is_dir()))
            })
            .collect();
        children.sort();
        children
    }

    fn visit_dir(&mut self, path: &str, scope: &BTreeSet<String>, walk: &mut Walk) {
        match classify_dir(path) {
            DirClass::Descend if self.in_scope(path, scope) => self.walk_dir(path, scope, walk),
            DirClass::Descend | DirClass::Memfs | DirClass::NodeLocal(_) => {}
            DirClass::Unclassified => walk.unclassified.push(format!("{path}/")),
        }
    }

    /// Whether the walk descends into `dir`: every directory but the conversation of an agent
    /// out of scope.
    fn in_scope(&mut self, dir: &str, scope: &BTreeSet<String>) -> bool {
        let inside = format!("{dir}/");
        conversation_dir_of(&inside)
            .is_none_or(|conversation| self.owns_conversation(conversation, scope))
    }

    /// Whether a conversation directory belongs to an agent in scope: the default conversation
    /// names its agent; another names it in `conversation.json` (`agent_id` or `agentId`).
    fn owns_conversation(&mut self, dir: &str, scope: &BTreeSet<String>) -> bool {
        let owner = match conversation_key(dir) {
            Some(ConversationKey::Default { agent }) => Some(agent),
            Some(ConversationKey::Conversation { .. }) => self.owner_of(dir),
            None => None,
        };
        owner.is_some_and(|owner| scope.contains(&owner))
    }

    fn owner_of(&mut self, dir: &str) -> Option<String> {
        if let Some(owner) = self.owners.get(dir) {
            return Some(owner.clone());
        }
        let record = self
            .root
            .join(CONVERSATIONS_DIR)
            .join(dir)
            .join("conversation.json");
        let owner = read_owner(&record)?;
        self.owners.insert(dir.to_owned(), owner.clone());
        Some(owner)
    }
}

fn visit_file(path: String, walk: &mut Walk) {
    match classify(&path) {
        PathClass::Unclassified => walk.unclassified.push(path),
        PathClass::Replicated if conversation_dir_of(&path).is_some() => walk.files.push(path),
        _ => {}
    }
}

/// The agent a conversation record names, if it can be read.
fn read_owner(record: &Path) -> Option<String> {
    let record: Value = serde_json::from_slice(&std::fs::read(record).ok()?).ok()?;
    ["agent_id", "agentId"]
        .iter()
        .find_map(|key| record.get(key).and_then(Value::as_str).map(str::to_owned))
}

/// The conversation directory a path inside `conversations/<dir>/` names.
fn conversation_dir_of(path: &str) -> Option<&str> {
    let rest = path.strip_prefix(&format!("{CONVERSATIONS_DIR}/"))?;
    rest.split_once('/').map(|(dir, _)| dir)
}
