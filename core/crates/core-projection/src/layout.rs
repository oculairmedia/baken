//! The letta-code local-backend layout as files (store_format 1), and the H1 split between what
//! replicates and what stays on the node (projection-v1 section 2, amendment A1).
//!
//! Paths are relative to the backend root and use `/`. Replicated files are the store_format 1
//! allowlist (`core_log::allowlist`): agent and conversation records, transcripts, attachments and
//! each agent's reflection settings and metadata. Memfs repositories replicate as git objects and
//! refs only; their working tree, `.git/config`, `.git/index` and `.git/hooks` stay node-local, as
//! do the letta-code caches, legacy sidecars, grants, settings, runtime state and housekeeping
//! files. Every other path is unclassified: the exporter reports it (A1-2) and never exports it.

use std::path::{Path, PathBuf};

use base64::Engine as _;
use base64::engine::general_purpose::{STANDARD, URL_SAFE, URL_SAFE_NO_PAD};
use core_log::allowlist::{is_os_metadata, is_replicated, is_well_formed};

/// The directory of agent records.
pub const AGENTS_DIR: &str = "agents";
/// The directory of conversations.
pub const CONVERSATIONS_DIR: &str = "conversations";
/// The directory of memfs repositories.
pub const MEMFS_DIR: &str = "memfs";
/// The transcript file of a conversation.
pub const TRANSCRIPT: &str = "messages.jsonl";
/// The directory of per-agent reflection settings.
pub const REFLECTION_SETTINGS_DIR: &str = "reflection-settings";
/// The directory of per-agent metadata Meridian keeps for the App Server.
pub const AGENT_METADATA_DIR: &str = "meridian/agent-metadata";

/// A transcript is a direct child of a conversation. A blob may share its filename.
pub(crate) fn is_transcript(path: &str) -> bool {
    let mut parts = path.split('/');
    matches!(
        (parts.next(), parts.next(), parts.next(), parts.next()),
        (Some(CONVERSATIONS_DIR), Some(_), Some(TRANSCRIPT), None)
    )
}

/// What a backend path is, for the exporter and the watcher.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PathClass {
    /// On the replicated allowlist: exported as `file_*` entries.
    Replicated,
    /// Inside a memfs repository's git directory, where objects or refs live: a change there
    /// means the repository's refs may have moved.
    MemfsGit {
        /// The repository, as its backend-relative directory.
        repo: String,
    },
    /// Node-local under H1; the reason names the rule.
    NodeLocal(NodeLocal),
    /// No rule names it (A1-2): reported as a finding, never exported.
    Unclassified,
}

/// Why a path never replicates (H1).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NodeLocal {
    /// `.git/hooks`: every node generates its own (I3).
    GitHooks,
    /// `.git/config`, `.git/index` and other per-checkout git state (I3, I4).
    GitLocalState,
    /// The memfs working tree: checked out from refs on materialize.
    WorkingTree,
    /// A letta-code cache that rebuilds (`system-prompt.json`, `manifest.json`).
    Cache,
    /// A per-conversation sidecar older tools wrote beside the transcript.
    LegacySidecar,
    /// Approvals, permissions and the local App Server capability stay on the issuing node (X3).
    Grants,
    /// `settings.json`, `bindings.json`, provider credentials, mods and the root-level
    /// `variables-<id>.json` files of letta-code's local variables store.
    Settings,
    /// Everything under `secrets/`: letta-code's MCP OAuth entries (`mcp-oauth/<hash>/<key>`, its
    /// `.backend` and `.lock` files and their temporary files) and `local-agent-secrets.json`.
    /// Credentials are never replicated and never exported.
    Credentials,
    /// Run records, search indexes, client read cursors and the runtime database.
    Runtime,
    /// Locks, ids, trash, backups, temporary files and operating-system metadata files.
    Housekeeping,
}

impl NodeLocal {
    /// A stable name for logs, tests and the contract fixture.
    #[must_use]
    pub const fn name(self) -> &'static str {
        match self {
            Self::GitHooks => "git_hooks",
            Self::GitLocalState => "git_local_state",
            Self::WorkingTree => "working_tree",
            Self::Cache => "cache",
            Self::LegacySidecar => "legacy_sidecar",
            Self::Grants => "grants",
            Self::Settings => "settings",
            Self::Credentials => "credentials",
            Self::Runtime => "runtime",
            Self::Housekeeping => "housekeeping",
        }
    }
}

impl PathClass {
    /// The class as the contract fixture spells it: `replicated`, `memfs_git`,
    /// `node_local:<reason>` or `unclassified`.
    #[must_use]
    pub fn name(&self) -> String {
        match self {
            Self::Replicated => "replicated".to_owned(),
            Self::MemfsGit { .. } => "memfs_git".to_owned(),
            Self::NodeLocal(reason) => format!("node_local:{}", reason.name()),
            Self::Unclassified => "unclassified".to_owned(),
        }
    }
}

/// Classifies a backend-relative file path (A1-1; the first matching rule wins).
#[must_use]
pub fn classify(path: &str) -> PathClass {
    if !is_well_formed(path) {
        return PathClass::Unclassified;
    }
    if is_replicated(path) {
        return PathClass::Replicated;
    }
    let segments: Vec<&str> = path.split('/').collect();
    if let [MEMFS_DIR, rest @ ..] = segments.as_slice()
        && let Some(class) = classify_memfs(rest)
    {
        return class;
    }
    if let Some(reason) = node_local_file(&segments) {
        return PathClass::NodeLocal(reason);
    }
    if segments.iter().any(|segment| is_housekeeping(segment)) {
        return PathClass::NodeLocal(NodeLocal::Housekeeping);
    }
    PathClass::Unclassified
}

/// The named node-local rows of A1-1, outside memfs.
fn node_local_file(segments: &[&str]) -> Option<NodeLocal> {
    let reason = match segments {
        ["settings.json" | "bindings.json"] | ["providers" | "mods", _, ..] => NodeLocal::Settings,
        [file] if is_variables_file(file) => NodeLocal::Settings,
        ["secrets", _, ..] => NodeLocal::Credentials,
        ["approvals.json" | "permissions.json" | "ws-token"] => NodeLocal::Grants,
        ["runs" | "search" | "mobile-conversation-cursors", _, ..]
        | ["state.db" | "state.db-wal" | "state.db-shm" | "state.db-journal"] => NodeLocal::Runtime,
        [".baken-node.lock" | ".baken-cron-fence.json" | ".shim-server-id"] => {
            NodeLocal::Housekeeping
        }
        [CONVERSATIONS_DIR, _, "system-prompt.json" | "manifest.json"] => NodeLocal::Cache,
        [
            CONVERSATIONS_DIR,
            _,
            "_real-times.json" | "_real-times.jsonl" | "_otid-map.json",
        ] => NodeLocal::LegacySidecar,
        [CONVERSATIONS_DIR, _, file] if is_transcript_sidecar(file) => NodeLocal::LegacySidecar,
        _ => return None,
    };
    Some(reason)
}

/// `variables-<id>.json` at the backend root: letta-code's local variables store.
fn is_variables_file(file: &str) -> bool {
    file.strip_prefix("variables-")
        .and_then(|rest| rest.strip_suffix(".json"))
        .is_some_and(|id| !id.is_empty())
}

/// `messages.jsonl.<suffix>`: a rotated or backed-up transcript beside the live one.
fn is_transcript_sidecar(file: &str) -> bool {
    file.strip_prefix(TRANSCRIPT)
        .and_then(|rest| rest.strip_prefix('.'))
        .is_some_and(|suffix| !suffix.is_empty())
}

/// A housekeeping name: trash (`.trash-…`), a backup (`….bak…`), a temporary file (`….tmp`) or an
/// operating-system metadata file (`.DS_Store`, `Thumbs.db`, `desktop.ini`).
fn is_housekeeping(segment: &str) -> bool {
    segment.starts_with(".trash-")
        || segment.contains(".bak")
        || segment
            .strip_suffix(".tmp")
            .is_some_and(|stem| !stem.is_empty())
        || is_os_metadata(segment)
}

/// What lies below a backend directory, for the exporter's walk (A1-2).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum DirClass {
    /// Its entries are classified one by one.
    Descend,
    /// Every path below it has a memfs class (a repository or its working tree).
    Memfs,
    /// Everything below it is node-local for this reason.
    NodeLocal(NodeLocal),
    /// No rule can match a path below it.
    Unclassified,
}

/// Classifies a backend-relative directory.
#[must_use]
pub fn classify_dir(path: &str) -> DirClass {
    if !is_well_formed(path) {
        return DirClass::Unclassified;
    }
    let segments: Vec<&str> = path.split('/').collect();
    match segments.as_slice() {
        [AGENTS_DIR | CONVERSATIONS_DIR | MEMFS_DIR | REFLECTION_SETTINGS_DIR | "meridian"]
        | [CONVERSATIONS_DIR, _]
        | [CONVERSATIONS_DIR, _, "blobs"]
        | ["meridian", "agent-metadata"] => DirClass::Descend,
        [MEMFS_DIR, _, ..] => DirClass::Memfs,
        ["providers" | "mods", ..] => DirClass::NodeLocal(NodeLocal::Settings),
        ["runs" | "search" | "mobile-conversation-cursors", ..] => {
            DirClass::NodeLocal(NodeLocal::Runtime)
        }
        ["secrets", ..] => DirClass::NodeLocal(NodeLocal::Credentials),
        _ if segments.iter().any(|segment| is_housekeeping(segment)) => {
            DirClass::NodeLocal(NodeLocal::Housekeeping)
        }
        _ => DirClass::Unclassified,
    }
}

/// The agent a per-agent settings file belongs to (A1-3): `reflection-settings/<agent>.json` or
/// `meridian/agent-metadata/<agent>.json`, where `<agent>` is the base64url of the agent id, or
/// the id itself when it starts `agent-`.
#[must_use]
pub fn settings_owner(path: &str) -> Option<String> {
    let name = path
        .strip_prefix(&format!("{REFLECTION_SETTINGS_DIR}/"))
        .or_else(|| path.strip_prefix(&format!("{AGENT_METADATA_DIR}/")))?
        .strip_suffix(".json")
        .filter(|name| !name.is_empty() && !name.contains('/'))?;
    if name.starts_with("agent-") {
        return Some(name.to_owned());
    }
    decode_name(name)
}

/// The per-agent settings paths an agent's files may sit at, base64url spelling first.
#[must_use]
pub fn settings_paths(agent: &str) -> Vec<String> {
    let encoded = URL_SAFE_NO_PAD.encode(agent);
    [REFLECTION_SETTINGS_DIR, AGENT_METADATA_DIR]
        .into_iter()
        .flat_map(|dir| {
            [
                format!("{dir}/{encoded}.json"),
                format!("{dir}/{agent}.json"),
            ]
        })
        .collect()
}

fn decode_name(name: &str) -> Option<String> {
    [&URL_SAFE_NO_PAD, &URL_SAFE, &STANDARD]
        .iter()
        .find_map(|engine| engine.decode(name).ok())
        .and_then(|bytes| String::from_utf8(bytes).ok())
}

/// The class of a path under `memfs/`, or `None` for a file directly in `memfs/`.
fn classify_memfs(rest: &[&str]) -> Option<PathClass> {
    // `memfs/<agent>/memory/.git/...` (letta-code's layout) or `memfs/<agent>/.git/...`.
    let (repo_len, git) = match rest {
        [_, "memory", ".git", git @ ..] => (3, git),
        [_, ".git", git @ ..] => (2, git),
        [] | [_] => return None,
        _ => return Some(PathClass::NodeLocal(NodeLocal::WorkingTree)),
    };
    let repo = format!("{MEMFS_DIR}/{}", rest[..repo_len - 1].join("/"));
    Some(match git {
        ["hooks", ..] => PathClass::NodeLocal(NodeLocal::GitHooks),
        ["HEAD" | "packed-refs"] | ["refs" | "objects", ..] => PathClass::MemfsGit { repo },
        _ => PathClass::NodeLocal(NodeLocal::GitLocalState),
    })
}

/// The memfs repositories under `root`, as backend-relative directories (`memfs/<agent>/memory`
/// when letta-code's nested layout is used, else `memfs/<agent>`), sorted.
#[must_use]
pub fn memfs_repos(root: &Path) -> Vec<String> {
    let mut repos = Vec::new();
    let Ok(entries) = std::fs::read_dir(root.join(MEMFS_DIR)) else {
        return repos;
    };
    for entry in entries.flatten() {
        let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        if let Some(repo) = memfs_repo_of(root, &name) {
            repos.push(repo);
        }
    }
    repos.sort();
    repos
}

/// Resolve the memory repository before a move. Unlike the discovery scan, a read error
/// must stop the checkpoint. Never follow a link to a different agent's working tree.
///
/// # Errors
///
/// A repository path cannot be inspected or a component is not a plain directory.
pub fn checked_memory_repo(
    root: &Path,
    agent: &str,
) -> Result<Option<PathBuf>, crate::ProjectionError> {
    if !is_well_formed(agent) || agent.contains(['/', ':']) {
        return Err(crate::ProjectionError::Io("invalid memory owner".into()));
    }
    let parent = root.join(MEMFS_DIR);
    let flat = parent.join(agent);
    if !plain_dir(&parent)? || !plain_dir(&flat)? {
        return Ok(None);
    }
    select_memory_repo(flat, agent)
}

fn select_memory_repo(
    flat: PathBuf,
    agent: &str,
) -> Result<Option<PathBuf>, crate::ProjectionError> {
    let nested = flat.join("memory");
    let has_nested = plain_dir(&nested)?;
    let nested_repo = has_nested && plain_dir(&nested.join(".git"))?;
    let flat_repo = plain_dir(&flat.join(".git"))?;
    // Without its own repository, memory/ is included in the flat snapshot.
    let nested_present = nested_has_memory(&nested, has_nested && !flat_repo, nested_repo)?;
    let flat_memory = flat_unversioned_memory(&flat, flat_repo, nested_repo)?;
    let flat_present = flat_repo || flat_memory.is_some();
    if nested_present && flat_present {
        return Err(crate::ProjectionError::MemoryMoveRefused(format!(
            "memory checkpoint for agent {agent}: ambiguous memory in ./ and memory/; consolidate them into one memory repository before retrying"
        )));
    }
    match (nested_repo, flat_repo) {
        (true, _) => Ok(Some(nested)),
        (_, true) => Ok(Some(flat)),
        _ => require_no_unversioned_memory(agent, &nested, flat_memory, has_nested),
    }
}

fn nested_has_memory(
    nested: &Path,
    has_nested: bool,
    nested_repo: bool,
) -> Result<bool, crate::ProjectionError> {
    match (has_nested, nested_repo) {
        (_, true) => Ok(true),
        (true, false) => has_files(nested),
        (false, false) => Ok(false),
    }
}

fn flat_unversioned_memory(
    flat: &Path,
    flat_repo: bool,
    nested_repo: bool,
) -> Result<Option<String>, crate::ProjectionError> {
    if flat_repo {
        return Ok(None);
    }
    first_memory_path(
        flat,
        |entry| flat_entry(entry, nested_repo),
        is_markdown_or_link,
    )
}

fn has_files(dir: &Path) -> Result<bool, crate::ProjectionError> {
    Ok(first_memory_path(dir, |_| true, |_| true)?.is_some())
}

fn require_no_unversioned_memory(
    agent: &str,
    nested: &Path,
    flat_memory: Option<String>,
    has_nested: bool,
) -> Result<Option<PathBuf>, crate::ProjectionError> {
    let path = match flat_memory {
        Some(path) => Some(path),
        None if has_nested => first_memory_path(nested, |_| true, is_markdown_or_link)?,
        None => None,
    };
    if let Some(path) = path {
        return Err(crate::ProjectionError::MemoryMoveRefused(format!(
            "memory checkpoint for agent {agent}: Markdown memory has no Git repository; initialize the memory repository and commit the files before retrying (found {path})"
        )));
    }
    Ok(None)
}

fn flat_entry(entry: &walkdir::DirEntry, nested_repo: bool) -> bool {
    if entry.depth() != 1 {
        return true;
    }
    if entry.file_name() == "memory" {
        return false;
    }
    !nested_repo
        || entry.file_name() == "system"
        || (!entry.file_type().is_dir() && markdown_name(entry))
}

fn markdown_name(entry: &walkdir::DirEntry) -> bool {
    entry.file_name().as_encoded_bytes().ends_with(b".md")
}

fn is_markdown_or_link(entry: &walkdir::DirEntry) -> bool {
    entry.file_type().is_symlink() || markdown_name(entry)
}

fn first_memory_path(
    dir: &Path,
    descend: impl FnMut(&walkdir::DirEntry) -> bool,
    matches: impl Fn(&walkdir::DirEntry) -> bool,
) -> Result<Option<String>, crate::ProjectionError> {
    for entry in walkdir::WalkDir::new(dir)
        .sort_by_file_name()
        .into_iter()
        .filter_entry(descend)
    {
        let entry = entry.map_err(|error| crate::ProjectionError::Io(error.to_string()))?;
        if !entry.file_type().is_dir() && matches(&entry) {
            return Ok(Some(
                entry
                    .path()
                    .strip_prefix(dir)
                    .map_err(|error| crate::ProjectionError::Io(error.to_string()))?
                    .components()
                    .map(|part| part.as_os_str().to_string_lossy())
                    .collect::<Vec<_>>()
                    .join("/"),
            ));
        }
    }
    Ok(None)
}

fn plain_dir(path: &Path) -> Result<bool, crate::ProjectionError> {
    match std::fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_dir() => Ok(true),
        Ok(_) => Err(crate::ProjectionError::Io(
            "invalid memory directory".into(),
        )),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(error) => Err(crate::ProjectionError::io(path, &error)),
    }
}

/// The memfs repository of `agent` under `root`, when it exists.
#[must_use]
pub fn memfs_repo_of(root: &Path, agent: &str) -> Option<String> {
    let nested = format!("{MEMFS_DIR}/{agent}/memory");
    let flat = format!("{MEMFS_DIR}/{agent}");
    [nested, flat]
        .into_iter()
        .find(|repo| to_native(root, repo).join(".git").is_dir())
}

/// The agent a memfs repository belongs to.
#[must_use]
pub fn repo_agent(repo: &str) -> Option<&str> {
    let mut segments = repo.split('/');
    (segments.next() == Some(MEMFS_DIR))
        .then(|| segments.next())
        .flatten()
}

/// The native path of a backend-relative path.
#[must_use]
pub fn to_native(root: &Path, relative: &str) -> PathBuf {
    relative
        .split('/')
        .fold(root.to_path_buf(), |path, segment| path.join(segment))
}

/// The backend-relative form of `path` under `root`, when it is under it and well formed.
#[must_use]
pub fn to_relative(root: &Path, path: &Path) -> Option<String> {
    let relative = path.strip_prefix(root).ok()?;
    let parts: Option<Vec<&str>> = relative
        .components()
        .map(|c| c.as_os_str().to_str())
        .collect();
    let joined = parts?.join("/");
    is_well_formed(&joined).then_some(joined)
}

/// The key of a conversation directory: `default:<agent>` or `conversation:<id>`.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub enum ConversationKey {
    /// The agent's default conversation.
    Default {
        /// The agent.
        agent: String,
    },
    /// A named conversation.
    Conversation {
        /// The conversation id.
        id: String,
    },
}

impl ConversationKey {
    /// The conversation id the feed and the divergence entry use: the id, or `default:<agent>`.
    #[must_use]
    pub fn conversation_id(&self) -> String {
        match self {
            Self::Default { agent } => format!("default:{agent}"),
            Self::Conversation { id } => id.clone(),
        }
    }

    /// The directory name: base64url (no padding) of the key text.
    #[must_use]
    pub fn dir_name(&self) -> String {
        let text = match self {
            Self::Default { agent } => format!("default:{agent}"),
            Self::Conversation { id } => format!("conversation:{id}"),
        };
        URL_SAFE_NO_PAD.encode(text)
    }
}

/// Decodes a conversation directory name. letta-code writes base64url; padded and standard
/// alphabets are accepted too.
#[must_use]
pub fn conversation_key(dir_name: &str) -> Option<ConversationKey> {
    let bytes = [&URL_SAFE_NO_PAD, &URL_SAFE, &STANDARD]
        .iter()
        .find_map(|engine| engine.decode(dir_name).ok())?;
    let text = String::from_utf8(bytes).ok()?;
    if let Some(agent) = text.strip_prefix("default:") {
        return Some(ConversationKey::Default {
            agent: agent.to_owned(),
        });
    }
    text.strip_prefix("conversation:")
        .map(|id| ConversationKey::Conversation { id: id.to_owned() })
}

/// The agent record path of `agent`: `agents/<base64url(agent)>.json`.
#[must_use]
pub fn agent_record_path(agent: &str) -> String {
    format!("{AGENTS_DIR}/{}.json", URL_SAFE_NO_PAD.encode(agent))
}

/// The agent a record path names, decoded from its file name.
#[must_use]
pub fn agent_of_record(path: &str) -> Option<String> {
    let name = path
        .strip_prefix("agents/")?
        .strip_suffix(".json")
        .filter(|n| !n.contains('/'))?;
    [&URL_SAFE_NO_PAD, &URL_SAFE, &STANDARD]
        .iter()
        .find_map(|engine| engine.decode(name).ok())
        .and_then(|bytes| String::from_utf8(bytes).ok())
}

/// The conversation directory of a replicated conversation path.
#[must_use]
pub fn conversation_dir(path: &str) -> Option<&str> {
    let mut segments = path.split('/');
    (segments.next() == Some(CONVERSATIONS_DIR))
        .then(|| segments.next())
        .flatten()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_h1_split() {
        assert_eq!(classify("agents/YQ.json"), PathClass::Replicated);
        assert_eq!(
            classify("conversations/abc/messages.jsonl"),
            PathClass::Replicated
        );
        assert_eq!(
            classify("conversations/abc/system-prompt.json"),
            PathClass::NodeLocal(NodeLocal::Cache)
        );
        assert_eq!(
            classify("conversations/abc/manifest.json"),
            PathClass::NodeLocal(NodeLocal::Cache)
        );
        assert_eq!(
            classify("settings.json"),
            PathClass::NodeLocal(NodeLocal::Settings)
        );
        assert_eq!(
            classify("providers/auth.json"),
            PathClass::NodeLocal(NodeLocal::Settings)
        );
        assert_eq!(
            classify("memfs/a/memory/.git/hooks/pre-commit"),
            PathClass::NodeLocal(NodeLocal::GitHooks)
        );
        assert_eq!(
            classify("memfs/a/memory/.git/config"),
            PathClass::NodeLocal(NodeLocal::GitLocalState)
        );
        assert_eq!(
            classify("memfs/a/memory/.git/index"),
            PathClass::NodeLocal(NodeLocal::GitLocalState)
        );
        assert_eq!(
            classify("memfs/a/memory/notes.md"),
            PathClass::NodeLocal(NodeLocal::WorkingTree)
        );
        assert_eq!(
            classify("memfs/a/memory/.git/refs/heads/main"),
            PathClass::MemfsGit {
                repo: "memfs/a/memory".into()
            }
        );
        assert_eq!(
            classify("memfs/a/.git/HEAD"),
            PathClass::MemfsGit {
                repo: "memfs/a".into()
            }
        );
    }

    #[test]
    fn the_a1_rows() {
        let node_local = |reason| PathClass::NodeLocal(reason);
        for (path, class) in [
            ("reflection-settings/YWdlbnQ.json", PathClass::Replicated),
            (
                "meridian/agent-metadata/YWdlbnQ.json",
                PathClass::Replicated,
            ),
            (
                "conversations/abc/_otid-map.json",
                node_local(NodeLocal::LegacySidecar),
            ),
            (
                "conversations/abc/messages.jsonl.1",
                node_local(NodeLocal::LegacySidecar),
            ),
            ("approvals.json", node_local(NodeLocal::Grants)),
            ("permissions.json", node_local(NodeLocal::Grants)),
            ("bindings.json", node_local(NodeLocal::Settings)),
            ("runs/run-1/run.json", node_local(NodeLocal::Runtime)),
            ("state.db-wal", node_local(NodeLocal::Runtime)),
            (".shim-server-id", node_local(NodeLocal::Housekeeping)),
            (
                ".trash-agent-x/agent.json",
                node_local(NodeLocal::Housekeeping),
            ),
            ("agents.bak-1/YQ.json", node_local(NodeLocal::Housekeeping)),
            (
                "meridian/agent-metadata/YQ.json.tmp",
                node_local(NodeLocal::Housekeeping),
            ),
            (
                "memfs/a/memory/notes.tmp",
                node_local(NodeLocal::WorkingTree),
            ),
            (".DS_Store", node_local(NodeLocal::Housekeeping)),
            ("thumbs.db", node_local(NodeLocal::Housekeeping)),
            ("meridian/desktop.ini", node_local(NodeLocal::Housekeeping)),
            (
                "conversations/abc/blobs/Thumbs.db",
                node_local(NodeLocal::Housekeeping),
            ),
            (
                "memfs/a/memory/.DS_Store",
                node_local(NodeLocal::WorkingTree),
            ),
            (
                "secrets/local-agent-secrets.json",
                node_local(NodeLocal::Credentials),
            ),
            (
                "secrets/mcp-oauth/0123abcd/key",
                node_local(NodeLocal::Credentials),
            ),
            (
                "secrets/mcp-oauth/0123abcd/key.backend",
                node_local(NodeLocal::Credentials),
            ),
            (
                "secrets/mcp-oauth/0123abcd/key.lock",
                node_local(NodeLocal::Credentials),
            ),
            (
                "secrets/mcp-oauth/0123abcd/key.7b0c1f2e-0000-4000-8000-000000000000",
                node_local(NodeLocal::Credentials),
            ),
            ("variables-x.json", node_local(NodeLocal::Settings)),
            ("variables-agent-1.json", node_local(NodeLocal::Settings)),
            ("variables-.json", PathClass::Unclassified),
            ("variables-x.txt", PathClass::Unclassified),
            ("variables-x/y.json", PathClass::Unclassified),
            ("secrets", PathClass::Unclassified),
            ("runs", PathClass::Unclassified),
            ("conversations/abc/messages.jsonl.", PathClass::Unclassified),
            ("meridian/other.json", PathClass::Unclassified),
            ("memfs/stray.txt", PathClass::Unclassified),
            (".tmp", PathClass::Unclassified),
        ] {
            assert_eq!(classify(path), class, "{path}");
        }
    }

    #[test]
    fn directories_and_settings_owners() {
        assert_eq!(classify_dir("conversations/abc/blobs"), DirClass::Descend);
        assert_eq!(classify_dir("meridian/agent-metadata"), DirClass::Descend);
        assert_eq!(classify_dir("memfs/a"), DirClass::Memfs);
        assert_eq!(
            classify_dir("runs/run-1"),
            DirClass::NodeLocal(NodeLocal::Runtime)
        );
        assert_eq!(
            classify_dir(".trash-agent-x"),
            DirClass::NodeLocal(NodeLocal::Housekeeping)
        );
        assert_eq!(
            classify_dir("conversations/abc/nested"),
            DirClass::Unclassified
        );
        assert_eq!(classify_dir("meridian/cache"), DirClass::Unclassified);
        for dir in ["secrets", "secrets/mcp-oauth", "secrets/mcp-oauth/0123abcd"] {
            assert_eq!(
                classify_dir(dir),
                DirClass::NodeLocal(NodeLocal::Credentials),
                "{dir}"
            );
        }
        let agent = "agent-local-212d08ba";
        for path in settings_paths(agent) {
            assert_eq!(settings_owner(&path).as_deref(), Some(agent), "{path}");
            assert_eq!(classify(&path), PathClass::Replicated, "{path}");
        }
        assert_eq!(settings_owner("reflection-settings/nested/x.json"), None);
    }

    #[test]
    fn conversation_keys_round_trip() {
        for key in [
            ConversationKey::Default {
                agent: "agent-local-1".into(),
            },
            ConversationKey::Conversation {
                id: "local-conv-7b0c".into(),
            },
        ] {
            assert_eq!(conversation_key(&key.dir_name()), Some(key));
        }
        assert_eq!(
            agent_of_record(&agent_record_path("agent-x")).as_deref(),
            Some("agent-x")
        );
    }
}
