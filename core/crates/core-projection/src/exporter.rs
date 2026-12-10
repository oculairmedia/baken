//! The exporter (C1 §6.1, rules E1-E9): the holder turns letta-code's file changes into log
//! payloads.
//!
//! It reads files, never letta-code internals. It keeps the log's view of the agent (a
//! [`StateFold`] of everything exported, plus the transcript prefixes and the exported git
//! objects), so each scan emits exactly the difference between the disk and the log:
//!
//! - E1: a transcript that grew with its exported prefix unchanged becomes a `file_append` of the
//!   new bytes up to the last `\n` (a torn line is never exported); any other change is a
//!   `file_put`.
//! - E2: one scan is one batch; git objects come before the ref that needs them.
//! - E3: on a ref change, the objects reachable from the new oid that are not yet in the log.
//! - E5: agent and conversation records are linted.
//! - E6: a payload holding a secret or a binding value is blocked, never appended.
//! - E8: no payload carries more than [`PART_BYTES`] of content; a longer change goes in parts.
//! - E9 and A1-2: one findings list (lint, blocked, oversize and unclassified paths), copied into
//!   each checkpoint's `h1_violations`.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};

use core_log::allowlist::STORE_FORMAT;
use core_log::fold::StateFold;
use core_log::hashes::GitAlgo;
use core_log::payload::{Checkpoint, GitObject, Payload};
use core_proto::ConversationId;
use core_proto::crypto::blake3_hash;
use serde_json::Value;

use crate::ProjectionError;
use crate::git::{GitBackend, Head};
use crate::layout::{
    self, AGENTS_DIR, CONVERSATIONS_DIR, ConversationKey, DirClass, PathClass, TRANSCRIPT,
    classify, classify_dir, conversation_key,
};
use crate::lint::{SecretScanner, h1_lint};

/// Content bytes per `file_put`, `file_append` or `git_objects` payload (E3, E8).
pub const PART_BYTES: usize = 4 * 1024 * 1024;

/// The deny-scanner's rule for an export over the part size (E8).
const TOO_LARGE: &str = "too_large";

/// A payload the exporter refused this scan.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Blocked {
    /// The file, or the memfs repository.
    pub path: String,
    /// The rule: `secret_pattern` or `binding_value` (E6), or `too_large` (E8).
    pub rule: &'static str,
}

/// One scan's output: the payloads to append in one transaction, in order.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ExportBatch {
    /// The payloads.
    pub payloads: Vec<Payload>,
    /// Exports refused this scan (each one alarms and is a finding; it is retried on the next
    /// scan).
    pub blocked: Vec<Blocked>,
}

impl ExportBatch {
    /// Whether there is nothing to append.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.payloads.is_empty()
    }
}

/// What a file's bytes on disk add to the log's copy.
enum Change {
    /// The whole file, from offset 0.
    Put(Vec<u8>),
    /// New bytes at the exported length.
    Append { offset: u64, bytes: Vec<u8> },
}

impl Change {
    fn bytes(&self) -> &[u8] {
        match self {
            Self::Put(bytes) | Self::Append { bytes, .. } => bytes,
        }
    }

    const fn offset(&self) -> u64 {
        match self {
            Self::Put(_) => 0,
            Self::Append { offset, .. } => *offset,
        }
    }
}

/// The paths one scan reads: the replicated files of the agents in scope, and the unclassified
/// paths it came across (A1-2).
#[derive(Default)]
struct Walk {
    files: Vec<String>,
    unclassified: Vec<String>,
}

/// The holder's exporter for one agent tree (the agent and its subagents, which ride in its log).
pub struct StoreExporter<G> {
    root: PathBuf,
    git: G,
    scope: BTreeSet<String>,
    scanner: SecretScanner,
    fold: StateFold,
    transcripts: BTreeMap<String, (u64, [u8; 32])>,
    objects: BTreeSet<(String, Vec<u8>)>,
    heads: BTreeMap<String, Head>,
    findings: BTreeMap<String, Vec<String>>,
    owners: BTreeMap<String, String>,
}

impl<G: GitBackend> StoreExporter<G> {
    /// An exporter of `agent`'s files under the backend `root`, with nothing exported yet.
    pub fn new(root: impl Into<PathBuf>, git: G, agent: &str, scanner: SecretScanner) -> Self {
        Self {
            root: root.into(),
            git,
            scope: BTreeSet::from([agent.to_owned()]),
            scanner,
            fold: StateFold::new(),
            transcripts: BTreeMap::new(),
            objects: BTreeSet::new(),
            heads: BTreeMap::new(),
            findings: BTreeMap::new(),
            owners: BTreeMap::new(),
        }
    }

    /// Adds a subagent whose files ride in this agent's log.
    pub fn add_subagent(&mut self, agent: &str) {
        self.scope.insert(agent.to_owned());
    }

    /// The agents whose files this exporter exports.
    #[must_use]
    pub const fn scope(&self) -> &BTreeSet<String> {
        &self.scope
    }

    /// The backend root.
    #[must_use]
    pub fn root(&self) -> &Path {
        &self.root
    }

    /// Takes the log's canonical payloads as already exported (a new holder after materializing,
    /// or a restart), so only later changes are exported.
    ///
    /// # Errors
    ///
    /// [`ProjectionError::Fold`] when the payloads do not fold.
    pub fn seed<'a>(
        &mut self,
        payloads: impl IntoIterator<Item = &'a Payload>,
    ) -> Result<(), ProjectionError> {
        self.record_all(payloads)?;
        // The lint findings of records already in the log: a record that does not change is not
        // exported again, so it would otherwise never be linted on this holder.
        for entry in self.fold.manifest() {
            let findings = self
                .fold
                .file(&entry.path)
                .map(|content| h1_lint(&entry.path, content))
                .unwrap_or_default();
            if !findings.is_empty() {
                self.findings.insert(entry.path, findings);
            }
        }
        Ok(())
    }

    /// The log's view of the agent's files and refs.
    #[must_use]
    pub const fn fold(&self) -> &StateFold {
        &self.fold
    }

    /// The findings of the latest scan (E9), sorted and de-duplicated: what the next checkpoint's
    /// `h1_violations` lists.
    #[must_use]
    pub fn findings(&self) -> Vec<String> {
        let mut findings: Vec<String> = self.findings.values().flatten().cloned().collect();
        findings.sort();
        findings.dedup();
        findings
    }

    /// Applies payloads to the log's view; transcript prefixes are hashed once per path.
    fn record_all<'a>(
        &mut self,
        payloads: impl IntoIterator<Item = &'a Payload>,
    ) -> Result<(), ProjectionError> {
        let mut touched = BTreeSet::new();
        for payload in payloads {
            self.record(payload, &mut touched)?;
        }
        for path in touched {
            if let Some(content) = self.fold.file(&path) {
                let prefix = (content.len() as u64, blake3_hash(content));
                self.transcripts.insert(path, prefix);
            }
        }
        Ok(())
    }

    fn record(
        &mut self,
        payload: &Payload,
        touched: &mut BTreeSet<String>,
    ) -> Result<(), ProjectionError> {
        self.fold.apply(payload)?;
        match payload {
            Payload::FilePut { path, .. } | Payload::FileAppend { path, .. } => {
                if is_transcript(path) {
                    touched.insert(path.clone());
                }
            }
            Payload::FileDelete { path } => {
                touched.remove(path);
                self.transcripts.remove(path);
                self.findings.remove(path);
            }
            Payload::GitObjects { repo, objects, .. } => {
                for object in objects {
                    self.objects.insert((repo.clone(), object.oid.clone()));
                }
            }
            Payload::GitRef {
                repo,
                name,
                symref: Some(target),
                ..
            } if name == "HEAD" => {
                self.heads
                    .insert(repo.clone(), Head::Symbolic(target.clone()));
            }
            Payload::GitRef {
                repo,
                name,
                new_oid: Some(id),
                symref: None,
                ..
            } if name == "HEAD" => {
                self.heads.insert(repo.clone(), Head::Detached(id.clone()));
            }
            _ => {}
        }
        Ok(())
    }

    /// Scans the backend and returns the batch that brings the log up to the disk, and refreshes
    /// the findings. The exporter counts the batch as exported; if appending it fails, rebuild
    /// the exporter from the log.
    ///
    /// # Errors
    ///
    /// [`ProjectionError`] when a file or repository cannot be read.
    pub fn scan(&mut self) -> Result<ExportBatch, ProjectionError> {
        let mut batch = ExportBatch::default();
        let walk = self.walk();
        let mut examined = BTreeSet::new();
        self.scan_files(&walk.files, &mut batch, &mut examined)?;
        self.scan_repos(&mut batch, &mut examined)?;
        for path in walk.unclassified {
            self.findings
                .insert(path.clone(), vec![format!("U:{path}")]);
            examined.insert(path);
        }
        self.findings.retain(|path, _| examined.contains(path));
        self.record_all(&batch.payloads)?;
        Ok(batch)
    }

    fn scan_files(
        &mut self,
        files: &[String],
        batch: &mut ExportBatch,
        examined: &mut BTreeSet<String>,
    ) -> Result<(), ProjectionError> {
        let mut seen = BTreeSet::new();
        for path in files {
            let native = layout::to_native(&self.root, path);
            let content = match std::fs::read(&native) {
                Ok(content) => content,
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
                Err(error) => return Err(ProjectionError::io(&native, &error)),
            };
            seen.insert(path.clone());
            examined.insert(path.clone());
            let Some(change) = self.change(path, &content) else {
                continue;
            };
            if let Some(rule) = self.scanner.check(change.bytes()) {
                batch.blocked.push(Blocked {
                    path: path.clone(),
                    rule,
                });
                self.findings
                    .insert(path.clone(), vec![format!("E6:{path}:{rule}")]);
                continue;
            }
            let mut findings = match &change {
                Change::Put(_) => h1_lint(path, &content),
                Change::Append { .. } => Vec::new(),
            };
            let too_large = push_parts(batch, path, &change);
            if too_large {
                batch.blocked.push(Blocked {
                    path: path.clone(),
                    rule: TOO_LARGE,
                });
                findings.push(format!("E8:{path}:{TOO_LARGE}"));
            }
            if findings.is_empty() {
                self.findings.remove(path);
            } else {
                self.findings.insert(path.clone(), findings);
            }
        }
        let gone: Vec<String> = self
            .fold
            .manifest()
            .into_iter()
            .map(|entry| entry.path)
            .filter(|path| !seen.contains(path))
            .collect();
        for path in gone {
            batch.payloads.push(Payload::FileDelete { path });
        }
        Ok(())
    }

    /// What `content` adds to the log's copy of `path`, if anything.
    fn change(&self, path: &str, content: &[u8]) -> Option<Change> {
        if !is_transcript(path) {
            return (self.fold.file(path) != Some(content)).then(|| Change::Put(content.to_vec()));
        }
        // E1: never export a torn line.
        let complete = content
            .iter()
            .rposition(|b| *b == b'\n')
            .map_or(0, |i| i + 1);
        let content = &content[..complete];
        match self.transcripts.get(path) {
            Some(&(len, prefix)) => {
                let exported = usize::try_from(len).unwrap_or(usize::MAX);
                if content.len() >= exported && blake3_hash(&content[..exported]) == prefix {
                    (content.len() > exported).then(|| Change::Append {
                        offset: len,
                        bytes: content[exported..].to_vec(),
                    })
                } else {
                    Some(Change::Put(content.to_vec()))
                }
            }
            None if content.is_empty() => None,
            None => Some(Change::Put(content.to_vec())),
        }
    }

    /// The replicated files of the agents in scope, as backend-relative paths, and the
    /// unclassified paths of the backend's shared directories and the scope's conversations.
    fn walk(&mut self) -> Walk {
        let mut walk = Walk::default();
        let scope: Vec<String> = self.scope.iter().cloned().collect();
        for agent in &scope {
            let record = layout::agent_record_path(agent);
            if layout::to_native(&self.root, &record).is_file() {
                walk.files.push(record);
            }
        }
        for agent in &scope {
            for path in layout::settings_paths(agent) {
                if layout::to_native(&self.root, &path).is_file() && !walk.files.contains(&path) {
                    walk.files.push(path);
                }
            }
        }
        self.walk_dir("", &mut walk);
        walk
    }

    /// Visits the entries of `dir` (backend-relative, `""` for the root) in name order.
    fn walk_dir(&mut self, dir: &str, walk: &mut Walk) {
        let native = if dir.is_empty() {
            self.root.clone()
        } else {
            layout::to_native(&self.root, dir)
        };
        let Ok(entries) = std::fs::read_dir(&native) else {
            return;
        };
        let mut children: Vec<(String, bool)> = entries
            .flatten()
            .map(|entry| {
                let name = entry.file_name().to_string_lossy().into_owned();
                let is_dir = entry.file_type().is_ok_and(|kind| kind.is_dir());
                (name, is_dir)
            })
            .collect();
        children.sort();
        for (name, is_dir) in children {
            let path = if dir.is_empty() {
                name
            } else {
                format!("{dir}/{name}")
            };
            if !is_dir {
                match classify(&path) {
                    PathClass::Unclassified => walk.unclassified.push(path),
                    PathClass::Replicated if conversation_dir_of(&path).is_some() => {
                        walk.files.push(path);
                    }
                    _ => {}
                }
                continue;
            }
            match classify_dir(&path) {
                DirClass::Descend => {
                    let inside = format!("{path}/");
                    if let Some(conversation) = conversation_dir_of(&inside)
                        && !self.owns_conversation(conversation)
                    {
                        continue;
                    }
                    self.walk_dir(&path, walk);
                }
                DirClass::Memfs | DirClass::NodeLocal(_) => {}
                DirClass::Unclassified => walk.unclassified.push(format!("{path}/")),
            }
        }
    }

    /// Whether a conversation directory belongs to an agent in scope: the default conversation
    /// names its agent; another names it in `conversation.json` (`agent_id` or `agentId`).
    fn owns_conversation(&mut self, dir: &str) -> bool {
        let owner = match conversation_key(dir) {
            Some(ConversationKey::Default { agent }) => Some(agent),
            Some(ConversationKey::Conversation { .. }) => {
                if let Some(owner) = self.owners.get(dir) {
                    Some(owner.clone())
                } else {
                    let path = self
                        .root
                        .join(CONVERSATIONS_DIR)
                        .join(dir)
                        .join("conversation.json");
                    let owner = std::fs::read(path)
                        .ok()
                        .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
                        .and_then(|record| {
                            ["agent_id", "agentId"].iter().find_map(|key| {
                                record.get(key).and_then(Value::as_str).map(str::to_owned)
                            })
                        });
                    if let Some(owner) = &owner {
                        self.owners.insert(dir.to_owned(), owner.clone());
                    }
                    owner
                }
            }
            None => None,
        };
        owner.is_some_and(|owner| self.scope.contains(&owner))
    }

    fn scan_repos(
        &mut self,
        batch: &mut ExportBatch,
        examined: &mut BTreeSet<String>,
    ) -> Result<(), ProjectionError> {
        let exported: BTreeMap<(String, String), Vec<u8>> = self
            .fold
            .refs()
            .into_iter()
            .map(|r| ((r.repo, r.name), r.oid))
            .collect();
        let scope: Vec<String> = self.scope.iter().cloned().collect();
        for agent in &scope {
            let Some(repo) = layout::memfs_repo_of(&self.root, agent) else {
                continue;
            };
            examined.insert(repo.clone());
            let dir = layout::to_native(&self.root, &repo);
            let algo = self.git.algo(&dir)?;
            let disk = self.git.refs(&dir)?;
            let mut wanted: Vec<(String, Vec<u8>)> = disk.refs.clone();
            if let Some(Head::Detached(id)) = &disk.head {
                wanted.push(("HEAD".to_owned(), id.clone()));
            }
            let changed: Vec<&(String, Vec<u8>)> = wanted
                .iter()
                .filter(|(name, id)| exported.get(&(repo.clone(), name.clone())) != Some(id))
                .collect();
            let tips: Vec<Vec<u8>> = changed.iter().map(|(_, id)| id.clone()).collect();
            let objects = self.git.objects_since(&dir, &tips, &|oid: &[u8]| {
                self.objects.contains(&(repo.clone(), oid.to_vec()))
            })?;
            let refused = objects
                .iter()
                .find_map(|object| self.scanner.check(&object.content))
                .map(|rule| ("E6", rule))
                .or_else(|| {
                    objects
                        .iter()
                        .any(|object| object.content.len() > PART_BYTES)
                        .then_some(("E8", TOO_LARGE))
                });
            if let Some((code, rule)) = refused {
                batch.blocked.push(Blocked {
                    path: repo.clone(),
                    rule,
                });
                self.findings
                    .insert(repo.clone(), vec![format!("{code}:{repo}:{rule}")]);
                continue;
            }
            self.findings.remove(&repo);
            push_objects(batch, &repo, algo, objects);
            for (name, id) in changed {
                batch.payloads.push(Payload::GitRef {
                    repo: repo.clone(),
                    name: name.clone(),
                    old_oid: exported.get(&(repo.clone(), name.clone())).cloned(),
                    new_oid: Some(id.clone()),
                    symref: None,
                });
            }
            for ((ref_repo, name), id) in &exported {
                if *ref_repo == repo && !wanted.iter().any(|(n, _)| n == name) {
                    batch.payloads.push(Payload::GitRef {
                        repo: repo.clone(),
                        name: name.clone(),
                        old_oid: Some(id.clone()),
                        new_oid: None,
                        symref: None,
                    });
                }
            }
            if let Some(Head::Symbolic(target)) = &disk.head
                && self.heads.get(&repo) != disk.head.as_ref()
            {
                batch.payloads.push(Payload::GitRef {
                    repo: repo.clone(),
                    name: "HEAD".to_owned(),
                    old_oid: None,
                    new_oid: None,
                    symref: Some(target.clone()),
                });
            }
        }
        Ok(())
    }

    /// A checkpoint of what the log holds now (E4), with the findings (E9) and I6 parity (E7).
    #[must_use]
    pub fn checkpoint(
        &self,
        feed_heads: Vec<(ConversationId, u64)>,
        runtime_parity: &str,
    ) -> Checkpoint {
        Checkpoint {
            manifest: self.fold.manifest(),
            refs: self.fold.refs(),
            feed_heads,
            store_format: STORE_FORMAT,
            runtime_parity: runtime_parity.to_owned(),
            h1_violations: self.findings(),
        }
    }
}

/// Pushes `change` for `path` as payloads of at most [`PART_BYTES`] of content (E8). A
/// transcript is cut after a `\n`; when one line is longer than a part, the parts before it are
/// pushed and `true` is returned.
fn push_parts(batch: &mut ExportBatch, path: &str, change: &Change) -> bool {
    let bytes = change.bytes();
    let (cuts, too_large) = if is_transcript(path) {
        line_cuts(bytes)
    } else {
        (byte_cuts(bytes.len()), false)
    };
    let mut start = 0;
    for (index, end) in cuts.into_iter().enumerate() {
        let part = bytes[start..end].to_vec();
        batch.payloads.push(match change {
            Change::Put(_) if index == 0 => Payload::file_put(path, part, false),
            _ => Payload::FileAppend {
                path: path.to_owned(),
                offset: change.offset() + start as u64,
                bytes: part,
            },
        });
        start = end;
    }
    too_large
}

/// Part ends for a file cut at [`PART_BYTES`]; an empty file is one empty part.
fn byte_cuts(len: usize) -> Vec<usize> {
    if len == 0 {
        return vec![0];
    }
    (1..=len.div_ceil(PART_BYTES))
        .map(|n| (n * PART_BYTES).min(len))
        .collect()
}

/// Part ends for complete transcript lines, each part at most [`PART_BYTES`], and whether a line
/// longer than a part stopped the cut there. Empty bytes are one empty part.
fn line_cuts(bytes: &[u8]) -> (Vec<usize>, bool) {
    if bytes.is_empty() {
        return (vec![0], false);
    }
    let mut cuts = Vec::new();
    let mut start = 0;
    while start < bytes.len() {
        let window = &bytes[start..bytes.len().min(start + PART_BYTES)];
        let end = if start + window.len() == bytes.len() {
            bytes.len()
        } else if let Some(newline) = window.iter().rposition(|b| *b == b'\n') {
            start + newline + 1
        } else {
            return (cuts, true);
        };
        cuts.push(end);
        start = end;
    }
    (cuts, false)
}

fn push_objects(batch: &mut ExportBatch, repo: &str, algo: GitAlgo, objects: Vec<GitObject>) {
    let mut chunk: Vec<GitObject> = Vec::new();
    let mut bytes = 0;
    for object in objects {
        if bytes + object.content.len() > PART_BYTES && !chunk.is_empty() {
            batch.payloads.push(Payload::GitObjects {
                repo: repo.to_owned(),
                algo,
                objects: std::mem::take(&mut chunk),
            });
            bytes = 0;
        }
        bytes += object.content.len();
        chunk.push(object);
    }
    if !chunk.is_empty() {
        batch.payloads.push(Payload::GitObjects {
            repo: repo.to_owned(),
            algo,
            objects: chunk,
        });
    }
}

/// The conversation directory a path inside `conversations/<dir>/` names.
fn conversation_dir_of(path: &str) -> Option<&str> {
    let rest = path.strip_prefix(&format!("{CONVERSATIONS_DIR}/"))?;
    rest.split_once('/').map(|(dir, _)| dir)
}

fn is_transcript(path: &str) -> bool {
    path.starts_with(&format!("{CONVERSATIONS_DIR}/")) && path.ends_with(&format!("/{TRANSCRIPT}"))
}

/// Whether a backend path is an agent record.
#[must_use]
pub fn is_agent_record(path: &str) -> bool {
    path.starts_with(&format!("{AGENTS_DIR}/"))
}
