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
use core_log::payload::{Checkpoint, GitObject, Payload};
use core_proto::ConversationId;
use core_proto::crypto::blake3_hash;

use crate::ProjectionError;
use crate::git::{GitBackend, Head};
use crate::layout::{self, AGENTS_DIR, CONVERSATIONS_DIR, TRANSCRIPT};
use crate::lint::{SecretScanner, h1_lint};

mod parts;
mod walk;

use parts::{Change, push_objects, push_parts};
use walk::Walker;
pub use walk::orphan_findings;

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
    walker: Walker,
}

impl<G: GitBackend> StoreExporter<G> {
    /// An exporter of `agent`'s files under the backend `root`, with nothing exported yet.
    pub fn new(root: impl Into<PathBuf>, git: G, agent: &str, scanner: SecretScanner) -> Self {
        let root = root.into();
        Self {
            walker: Walker::new(root.clone()),
            root,
            git,
            scope: BTreeSet::from([agent.to_owned()]),
            scanner,
            fold: StateFold::new(),
            transcripts: BTreeMap::new(),
            objects: BTreeSet::new(),
            heads: BTreeMap::new(),
            findings: BTreeMap::new(),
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
        let walk = self.walker.walk(&self.scope);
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
            let Some(content) = self.read(path)? else {
                continue;
            };
            seen.insert(path.clone());
            examined.insert(path.clone());
            self.export_file(path, &content, batch);
        }
        self.push_deletes(&seen, batch);
        Ok(())
    }

    /// The bytes of `path`, or `None` when it is gone.
    fn read(&self, path: &str) -> Result<Option<Vec<u8>>, ProjectionError> {
        let native = layout::to_native(&self.root, path);
        match std::fs::read(&native) {
            Ok(content) => Ok(Some(content)),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(error) => Err(ProjectionError::io(&native, &error)),
        }
    }

    /// A `file_delete` for each exported file that is no longer on disk.
    fn push_deletes(&self, seen: &BTreeSet<String>, batch: &mut ExportBatch) {
        let gone = self
            .fold
            .manifest()
            .into_iter()
            .filter(|entry| !seen.contains(&entry.path));
        batch
            .payloads
            .extend(gone.map(|entry| Payload::FileDelete { path: entry.path }));
    }

    /// Pushes what `content` adds to the log's copy of `path` and sets the file's findings. An
    /// unchanged file keeps the findings it has.
    fn export_file(&mut self, path: &str, content: &[u8], batch: &mut ExportBatch) {
        let Some(change) = self.change(path, content) else {
            return;
        };
        let findings = if let Some(rule) = self.scanner.check(change.bytes()) {
            batch.blocked.push(Blocked {
                path: path.to_owned(),
                rule,
            });
            vec![format!("E6:{path}:{rule}")]
        } else {
            push_change(batch, path, content, &change)
        };
        if findings.is_empty() {
            self.findings.remove(path);
        } else {
            self.findings.insert(path.to_owned(), findings);
        }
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

    fn scan_repos(
        &mut self,
        batch: &mut ExportBatch,
        examined: &mut BTreeSet<String>,
    ) -> Result<(), ProjectionError> {
        let exported: ExportedRefs = self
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
            self.scan_repo(&repo, &exported, batch)?;
        }
        Ok(())
    }

    /// Pushes the objects and refs that bring the log's copy of `repo` up to the disk (E3), or
    /// refuses the whole repository with a finding when an object may not be exported.
    fn scan_repo(
        &mut self,
        repo: &str,
        exported: &ExportedRefs,
        batch: &mut ExportBatch,
    ) -> Result<(), ProjectionError> {
        let dir = layout::to_native(&self.root, repo);
        let algo = self.git.algo(&dir)?;
        let disk = self.git.refs(&dir)?;
        let mut wanted: Vec<(String, Vec<u8>)> = disk.refs.clone();
        if let Some(Head::Detached(id)) = &disk.head {
            wanted.push(("HEAD".to_owned(), id.clone()));
        }
        let changed: Vec<&(String, Vec<u8>)> = wanted
            .iter()
            .filter(|(name, id)| exported.get(&(repo.to_owned(), name.clone())) != Some(id))
            .collect();
        let tips: Vec<Vec<u8>> = changed.iter().map(|(_, id)| id.clone()).collect();
        let objects = self.git.objects_since(&dir, &tips, &|oid: &[u8]| {
            self.objects.contains(&(repo.to_owned(), oid.to_vec()))
        })?;
        if let Some((code, rule)) = self.refusal(&objects) {
            batch.blocked.push(Blocked {
                path: repo.to_owned(),
                rule,
            });
            self.findings
                .insert(repo.to_owned(), vec![format!("{code}:{repo}:{rule}")]);
            return Ok(());
        }
        self.findings.remove(repo);
        push_objects(batch, repo, algo, objects);
        push_ref_changes(batch, repo, &wanted, exported);
        if let Some(Head::Symbolic(target)) = &disk.head
            && self.heads.get(repo) != disk.head.as_ref()
        {
            batch.payloads.push(Payload::GitRef {
                repo: repo.to_owned(),
                name: "HEAD".to_owned(),
                old_oid: None,
                new_oid: None,
                symref: Some(target.clone()),
            });
        }
        Ok(())
    }

    /// Why `objects` may not be exported, as (finding code, rule): one holds a secret or a
    /// binding value (E6), or one is over a part (E8).
    fn refusal(&self, objects: &[GitObject]) -> Option<(&'static str, &'static str)> {
        if let Some(rule) = objects
            .iter()
            .find_map(|object| self.scanner.check(&object.content))
        {
            return Some(("E6", rule));
        }
        objects
            .iter()
            .any(|object| object.content.len() > PART_BYTES)
            .then_some(("E8", TOO_LARGE))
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

/// The log's refs, by (repository, ref name).
type ExportedRefs = BTreeMap<(String, String), Vec<u8>>;

/// Pushes an allowed change and returns the file's findings: its lint when the whole file is
/// exported, and E8 when a transcript line is longer than a part.
fn push_change(
    batch: &mut ExportBatch,
    path: &str,
    content: &[u8],
    change: &Change,
) -> Vec<String> {
    let mut findings = match change {
        Change::Put(_) => h1_lint(path, content),
        Change::Append { .. } => Vec::new(),
    };
    if push_parts(batch, path, change, is_transcript(path)) {
        batch.blocked.push(Blocked {
            path: path.to_owned(),
            rule: TOO_LARGE,
        });
        findings.push(format!("E8:{path}:{TOO_LARGE}"));
    }
    findings
}

/// The ref payloads that bring the log's refs of `repo` to `wanted`: each changed ref is set,
/// and each exported ref no longer on disk is deleted.
fn push_ref_changes(
    batch: &mut ExportBatch,
    repo: &str,
    wanted: &[(String, Vec<u8>)],
    exported: &ExportedRefs,
) {
    for (name, id) in wanted {
        let old_oid = exported.get(&(repo.to_owned(), name.clone()));
        if old_oid != Some(id) {
            batch.payloads.push(Payload::GitRef {
                repo: repo.to_owned(),
                name: name.clone(),
                old_oid: old_oid.cloned(),
                new_oid: Some(id.clone()),
                symref: None,
            });
        }
    }
    for ((ref_repo, name), id) in exported {
        if ref_repo == repo && !wanted.iter().any(|(n, _)| n == name) {
            batch.payloads.push(Payload::GitRef {
                repo: repo.to_owned(),
                name: name.clone(),
                old_oid: Some(id.clone()),
                new_oid: None,
                symref: None,
            });
        }
    }
}

fn is_transcript(path: &str) -> bool {
    path.starts_with(&format!("{CONVERSATIONS_DIR}/")) && path.ends_with(&format!("/{TRANSCRIPT}"))
}

/// Whether a backend path is an agent record.
#[must_use]
pub fn is_agent_record(path: &str) -> bool {
    path.starts_with(&format!("{AGENTS_DIR}/"))
}
