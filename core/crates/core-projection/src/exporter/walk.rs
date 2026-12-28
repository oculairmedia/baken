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

/// Extract the conversation directory from a valid watcher path, including directory events.
pub(super) fn dirty_conversation(path: &str) -> Option<&str> {
    let relative = path.strip_prefix("conversations/")?;
    let dir = relative.split('/').next()?;
    (core_log::allowlist::is_well_formed(path) && conversation_key(dir).is_some()).then_some(dir)
}

/// Walks one backend, remembering the owner of each conversation whose record it has read.
pub(super) struct Walker {
    root: PathBuf,
    owners: BTreeMap<String, String>,
    pub(super) incomplete: bool,
}

impl Walker {
    pub(super) const fn new(root: PathBuf) -> Self {
        Self {
            root,
            owners: BTreeMap::new(),
            incomplete: false,
        }
    }

    /// The replicated files of the agents in `scope`, as backend-relative paths, and the
    /// unclassified paths of the backend's shared directories and the scope's conversations.
    pub(super) fn walk(&mut self, scope: &BTreeSet<String>) -> Walk {
        // Conversation records can change owners or become agent-free between scans.
        self.owners.clear();
        self.incomplete = false;
        let mut walk = Walk::default();
        let records = scope.iter().map(|agent| layout::agent_record_path(agent));
        let settings = scope.iter().flat_map(|agent| layout::settings_paths(agent));
        for path in records.chain(settings) {
            match layout::to_native(&self.root, &path).metadata() {
                Ok(meta) if meta.is_file() && !walk.files.contains(&path) => walk.files.push(path),
                Err(e) if e.kind() != std::io::ErrorKind::NotFound => self.incomplete = true,
                _ => {}
            }
        }
        self.walk_dir("", scope, &mut walk);
        walk
    }

    pub(super) fn walk_conversations(
        &mut self,
        scope: &BTreeSet<String>,
        dirs: &BTreeSet<&str>,
    ) -> Result<Walk, crate::ProjectionError> {
        let mut walk = Walk::default();
        let parent = self.root.join(CONVERSATIONS_DIR);
        if !is_directory(&parent)? {
            return Ok(walk);
        }
        self.owners.clear();
        self.incomplete = false;
        for dir in dirs {
            let relative = format!("{CONVERSATIONS_DIR}/{dir}");
            match parent.join(dir).symlink_metadata() {
                Ok(meta) if meta.is_dir() && self.owns_conversation(dir, scope) => {
                    self.walk_dirty_dir(&relative, &mut walk)?;
                }
                Ok(meta) if !meta.is_dir() => visit_file(relative, &mut walk),
                Ok(_) => {}
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                Err(error) => return Err(crate::ProjectionError::io(&parent.join(dir), &error)),
            }
        }
        walk.files.sort();
        Ok(walk)
    }

    fn walk_dirty_dir(&self, dir: &str, walk: &mut Walk) -> Result<(), crate::ProjectionError> {
        let native = layout::to_native(&self.root, dir);
        let io = |error| crate::ProjectionError::io(&native, &error);
        for entry in std::fs::read_dir(&native).map_err(io)? {
            let entry = entry.map_err(io)?;
            let path = format!("{dir}/{}", entry.file_name().to_string_lossy());
            if entry.file_type().map_err(io)?.is_dir() {
                match classify_dir(&path) {
                    DirClass::Descend => self.walk_dirty_dir(&path, walk)?,
                    DirClass::Unclassified => walk.unclassified.push(format!("{path}/")),
                    DirClass::Memfs | DirClass::NodeLocal(_) => {}
                }
            } else {
                visit_file(path, walk);
            }
        }
        Ok(())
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
    fn children(&mut self, dir: &str) -> Vec<(String, bool)> {
        let native = if dir.is_empty() {
            self.root.clone()
        } else {
            layout::to_native(&self.root, dir)
        };
        let Ok(entries) = std::fs::read_dir(&native) else {
            self.incomplete = true;
            return Vec::new();
        };
        let mut children: Vec<(String, bool)> = entries
            .filter_map(|entry| {
                let Ok(entry) = entry else {
                    self.incomplete = true;
                    return None;
                };
                let name = entry.file_name().to_string_lossy().into_owned();
                let path = if dir.is_empty() {
                    name
                } else {
                    format!("{dir}/{name}")
                };
                let directory = if let Ok(kind) = entry.file_type() {
                    kind.is_dir()
                } else {
                    self.incomplete = true;
                    false
                };
                Some((path, directory))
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
        let owner = match try_owner(&record) {
            Ok(Owner::Agent(owner)) => owner,
            Err(error) if error.kind() != std::io::ErrorKind::NotFound => {
                // Unknown ownership alone cannot block another agent. The recovery
                // caller independently checks records named by its sealed manifest.
                eprintln!("conversation owner unreadable: {}", error.kind());
                return None;
            }
            _ => return None,
        };
        self.owners.insert(dir.to_owned(), owner.clone());
        Some(owner)
    }
}

fn is_directory(path: &Path) -> Result<bool, crate::ProjectionError> {
    match path.symlink_metadata() {
        Ok(meta) => Ok(meta.is_dir()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(error) => Err(crate::ProjectionError::io(path, &error)),
    }
}

fn visit_file(path: String, walk: &mut Walk) {
    match classify(&path) {
        PathClass::Unclassified => walk.unclassified.push(path),
        PathClass::Replicated if conversation_dir_of(&path).is_some() => walk.files.push(path),
        _ => {}
    }
}

enum Owner {
    Agent(String),
    AgentFree,
    Unknown,
}

fn read_owner(record: &Path) -> Owner {
    try_owner(record).unwrap_or(Owner::Unknown)
}

fn try_owner(record: &Path) -> std::io::Result<Owner> {
    if !record.symlink_metadata()?.is_file() {
        return Ok(Owner::Unknown);
    }
    let Ok(record) = serde_json::from_slice::<Value>(&std::fs::read(record)?) else {
        return Ok(Owner::Unknown);
    };
    Ok(
        match ["agent_id", "agentId"]
            .iter()
            .find_map(|key| record.get(key).and_then(Value::as_str))
        {
            Some(id) if !id.trim().is_empty() => Owner::Agent(id.to_owned()),
            None if record.get("agent_free") == Some(&Value::Bool(true)) => Owner::AgentFree,
            _ => Owner::Unknown,
        },
    )
}

/// Backend-wide orphan findings in path order. Explicitly agent-free records remain node-local.
///
/// # Errors
/// Returns an I/O error if the conversations directory cannot be enumerated.
pub fn orphan_findings(root: &Path) -> std::io::Result<Vec<String>> {
    let directory = root.join(CONVERSATIONS_DIR);
    match directory.symlink_metadata() {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(error) => return Err(error),
        Ok(meta) if !meta.is_dir() => return Err(std::io::ErrorKind::InvalidData.into()),
        Ok(_) => {}
    }
    let mut findings = Vec::new();
    for entry in std::fs::read_dir(directory)? {
        if let Some(path) = orphan_path(root, &entry?)? {
            findings.push(path);
        }
    }
    findings.sort();
    Ok(findings)
}

/// Classify just this directory, without changing any agent's export scope.
fn orphan_path(root: &Path, entry: &std::fs::DirEntry) -> std::io::Result<Option<String>> {
    if !entry.file_type()?.is_dir() {
        return Ok(None);
    }
    let Ok(name) = entry.file_name().into_string() else {
        return Ok(None);
    };
    let owner = match conversation_key(&name) {
        Some(ConversationKey::Default { agent }) => Owner::Agent(agent),
        Some(ConversationKey::Conversation { .. }) => {
            read_owner(&entry.path().join("conversation.json"))
        }
        None => return Ok(None),
    };
    let orphan = match owner {
        Owner::Agent(id) => !root
            .join(layout::agent_record_path(&id))
            .symlink_metadata()
            .is_ok_and(|meta| meta.is_file()),
        Owner::AgentFree => false,
        Owner::Unknown => true,
    };
    Ok(orphan.then(|| format!("O:{CONVERSATIONS_DIR}/{name}/")))
}

/// The conversation directory a path inside `conversations/<dir>/` names.
fn conversation_dir_of(path: &str) -> Option<&str> {
    let rest = path.strip_prefix(&format!("{CONVERSATIONS_DIR}/"))?;
    rest.split_once('/').map(|(dir, _)| dir)
}
