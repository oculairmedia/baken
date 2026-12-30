//! The exporter (C1 §6.1, rules E1-E9): the holder turns letta-code's file changes into log
//! payloads.
//!
//! The holder retains incremental file hashes and git identities. Each scan stages its parts
//! outside the store transaction. The collecting adapter also exposes a complete state fold.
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

use core_log::allowlist::{STORE_FORMAT, is_replicated};
use core_log::fold::StateFold;
use core_log::payload::{Checkpoint, Payload};
use core_proto::ConversationId;

use crate::ProjectionError;
use crate::git::{GitBackend, Head, ObjectWalk};
use crate::layout::{self, AGENTS_DIR, CONVERSATIONS_DIR, is_transcript};
use crate::lint::{SecretScanner, h1_lint};

mod batch;
mod collecting;
mod objects;
mod parts;
mod walk;

pub use batch::StagedBatch;
pub use collecting::StoreExporter;
use objects::ObjectBatch;
use parts::{Change, FileStamp};
use walk::Walker;
pub use walk::orphan_findings;

/// Full exporter walk without staging log entries.
///
/// # Errors
/// Recovery must distinguish an unreadable directory from a deletion.
pub fn replicated_paths(root: &Path, scope: &BTreeSet<String>) -> std::io::Result<Vec<String>> {
    let mut walker = Walker::new(root.to_owned());
    let walk = walker.walk(scope);
    if walker.incomplete {
        return Err(std::io::Error::other("incomplete recovery walk"));
    }
    Ok(walk.files)
}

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
pub struct StreamingExporter<G> {
    root: PathBuf,
    git: G,
    scope: BTreeSet<String>,
    scanner: SecretScanner,
    fold: StateFold,
    files: BTreeMap<String, FileStamp>,
    objects: BTreeSet<(String, Vec<u8>)>,
    heads: BTreeMap<String, Head>,
    findings: BTreeMap<String, Vec<String>>,
    walker: Walker,
    /// Watcher paths are not enough: something in scope was never reconciled.
    needs_full_scan: bool,
}

impl<G: GitBackend> StreamingExporter<G> {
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
            files: BTreeMap::new(),
            objects: BTreeSet::new(),
            heads: BTreeMap::new(),
            findings: BTreeMap::new(),
            needs_full_scan: true,
        }
    }

    /// Adds a subagent whose files ride in this agent's log. Files it already wrote have no later
    /// watcher event, so the next scan reconciles everything.
    pub fn add_subagent(&mut self, agent: &str) {
        if self.scope.insert(agent.to_owned()) {
            self.needs_full_scan = true;
        }
    }

    /// Makes the next [`Self::scan_paths`] a full scan, after watcher paths were lost.
    pub const fn require_full_scan(&mut self) {
        self.needs_full_scan = true;
    }

    /// Whether a full reconciliation is pending.
    #[must_use]
    pub const fn needs_full_scan(&self) -> bool {
        self.needs_full_scan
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
        // A restarted holder still needs lint for records it will not emit again.
        let mut records = StateFold::new();
        for payload in payloads {
            self.record(payload)?;
            if let Payload::FilePut { path, .. }
            | Payload::FileAppend { path, .. }
            | Payload::FileDelete { path } = payload
                && is_record(path)
            {
                records.apply(payload)?;
            }
        }
        self.seed_findings(&records);
        Ok(())
    }

    fn seed_findings(&mut self, records: &StateFold) {
        for entry in records.manifest() {
            if let Some(content) = records.file(&entry.path) {
                self.set_findings(&entry.path, h1_lint(&entry.path, content));
            }
        }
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

    fn record(&mut self, payload: &Payload) -> Result<(), ProjectionError> {
        match payload {
            Payload::FilePut { path, content, .. } if is_replicated(path) => {
                let mut stamp = FileStamp::default();
                stamp.append(path, 0, content)?;
                self.files.insert(path.clone(), stamp);
            }
            Payload::FileAppend {
                path,
                offset,
                bytes,
            } if is_replicated(path) => {
                self.files
                    .entry(path.clone())
                    .or_default()
                    .append(path, *offset, bytes)?;
            }
            Payload::FileDelete { path } => {
                self.files.remove(path);
                self.findings.remove(path);
            }
            Payload::GitObjects { .. } | Payload::GitRef { .. } => self.fold.apply(payload)?,
            _ => {}
        }
        match payload {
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
    pub fn scan(&mut self) -> Result<StagedBatch, ProjectionError> {
        let mut batch = StagedBatch::default();
        let walk = self.walker.walk(&self.scope);
        let mut examined = self.scan_files(&walk.files, &mut batch, |_| true)?;
        self.scan_repos(&mut batch, &mut examined)?;
        for path in walk.unclassified {
            self.findings
                .insert(path.clone(), vec![format!("U:{path}")]);
            examined.insert(path);
        }
        self.findings.retain(|path, _| examined.contains(path));
        for payload in batch.payloads()? {
            self.record(&payload?)?;
        }
        self.needs_full_scan = false;
        Ok(batch)
    }

    /// Reconcile conversations, agent files and repositories named by reliable paths.
    /// Unknown path shapes or a newly expanded scope still require a full reconciliation.
    ///
    /// # Errors
    /// Returns a projection error if changed files cannot be exported.
    pub fn scan_paths(&mut self, paths: &BTreeSet<String>) -> Result<StagedBatch, ProjectionError> {
        if self.needs_full_scan {
            return self.scan();
        }
        let agent_files: BTreeSet<_> = self
            .scope
            .iter()
            .flat_map(|agent| {
                std::iter::once(layout::agent_record_path(agent))
                    .chain(layout::settings_paths(agent))
            })
            .collect();
        let mut directories = BTreeSet::new();
        let mut files = BTreeSet::new();
        let mut repos = BTreeSet::new();
        for path in paths {
            if let Some(dir) = walk::dirty_conversation(path) {
                directories.insert(dir);
            } else if agent_files.contains(path) {
                files.insert(path.as_str());
            } else if let layout::PathClass::MemfsGit { repo } = layout::classify(path) {
                repos.insert(repo);
            } else {
                return self.scan();
            }
        }
        self.scan_selected(&directories, &files, &repos)
    }

    fn scan_selected(
        &mut self,
        directories: &BTreeSet<&str>,
        files: &BTreeSet<&str>,
        repos: &BTreeSet<String>,
    ) -> Result<StagedBatch, ProjectionError> {
        let mut walk = self.walker.walk_conversations(&self.scope, directories)?;
        walk.files
            .extend(files.iter().map(|path| (*path).to_owned()));
        let affected = |path: &str| {
            files.contains(path)
                || walk::dirty_conversation(path.trim_end_matches('/'))
                    .is_some_and(|dir| directories.contains(dir))
        };
        let mut batch = StagedBatch::default();
        let mut examined = self.scan_files(&walk.files, &mut batch, affected)?;
        self.scan_selected_repos(repos, &mut batch)?;
        for path in walk.unclassified {
            self.findings
                .insert(path.clone(), vec![format!("U:{path}")]);
            examined.insert(path);
        }
        self.findings
            .retain(|path, _| !affected(path) || examined.contains(path));
        for payload in batch.payloads()? {
            self.record(&payload?)?;
        }
        Ok(batch)
    }

    fn scan_files(
        &mut self,
        files: &[String],
        batch: &mut StagedBatch,
        affected: impl Fn(&str) -> bool,
    ) -> Result<BTreeSet<String>, ProjectionError> {
        let mut seen = BTreeSet::new();
        for path in files {
            let native = layout::to_native(&self.root, path);
            #[cfg(feature = "testing")]
            crate::testing::before_file_open(&native);
            let mut file = match std::fs::File::open(&native) {
                Ok(file) => {
                    #[cfg(feature = "testing")]
                    if crate::layout::is_transcript(path) {
                        crate::testing::transcript_opened(&native);
                    }
                    file
                }
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
                Err(error) => return Err(ProjectionError::io(&native, &error)),
            };
            seen.insert(path.clone());
            if let Some(change) = Change::detect(&mut file, path, self.files.get(path))
                .map_err(|error| ProjectionError::io(&native, &error))?
            {
                self.stage_change(change, &mut file, batch)?;
            }
        }
        for path in self
            .files
            .keys()
            .filter(|path| affected(path) && !seen.contains(*path))
        {
            batch.push(&Payload::FileDelete { path: path.clone() })?;
        }
        Ok(seen)
    }

    fn stage_change(
        &mut self,
        change: Change<'_>,
        file: &mut std::fs::File,
        batch: &mut StagedBatch,
    ) -> Result<(), ProjectionError> {
        let path = change.path;
        let mark = batch.mark();
        let (blocked, too_large) = change.stage(file, batch, &self.scanner)?;
        let findings = if let Some(rule) = blocked {
            batch.discard_since(mark)?;
            batch.blocked.push(Blocked {
                path: path.to_owned(),
                rule,
            });
            vec![format!("E6:{path}:{rule}")]
        } else if too_large {
            batch.blocked.push(Blocked {
                path: path.to_owned(),
                rule: TOO_LARGE,
            });
            vec![format!("E8:{path}:{TOO_LARGE}")]
        } else if is_record(path) {
            batch.lint_record(path, mark)?
        } else {
            Vec::new()
        };
        self.set_findings(path, findings);
        Ok(())
    }

    fn set_findings(&mut self, path: &str, findings: Vec<String>) {
        if findings.is_empty() {
            self.findings.remove(path);
        } else {
            self.findings.insert(path.to_owned(), findings);
        }
    }

    fn scan_repos(
        &mut self,
        batch: &mut StagedBatch,
        examined: &mut BTreeSet<String>,
    ) -> Result<(), ProjectionError> {
        let exported = self.exported_refs();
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

    fn scan_selected_repos(
        &mut self,
        repos: &BTreeSet<String>,
        batch: &mut StagedBatch,
    ) -> Result<(), ProjectionError> {
        if repos.is_empty() {
            return Ok(());
        }
        let exported = self.exported_refs();
        for repo in repos {
            if self.repo_in_scope(repo) {
                self.scan_repo(repo, &exported, batch)?;
            }
        }
        Ok(())
    }

    fn repo_in_scope(&self, repo: &str) -> bool {
        let Some(agent) = layout::repo_agent(repo) else {
            return false;
        };
        self.scope.contains(agent)
            && layout::memfs_repo_of(&self.root, agent).as_deref() == Some(repo)
    }

    fn exported_refs(&self) -> ExportedRefs {
        self.fold
            .refs()
            .into_iter()
            .map(|r| ((r.repo, r.name), r.oid))
            .collect()
    }

    /// Pushes the objects and refs that bring the log's copy of `repo` up to the disk (E3), or
    /// refuses the whole repository with a finding when an object may not be exported.
    fn scan_repo(
        &mut self,
        repo: &str,
        exported: &ExportedRefs,
        batch: &mut StagedBatch,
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
        let mark = batch.mark();
        let mut objects = ObjectBatch::new(batch, repo, algo, &self.scanner);
        let oversized = self.git.visit_objects_since(
            ObjectWalk {
                dir: &dir,
                tips: &tips,
                known: &|oid: &[u8]| self.objects.contains(&(repo.to_owned(), oid.to_vec())),
            },
            PART_BYTES as u64,
            &mut |object| objects.add(object),
        )?;
        if let Some((code, rule)) = objects.finish(oversized)? {
            batch.discard_since(mark)?;
            batch.blocked.push(Blocked {
                path: repo.to_owned(),
                rule,
            });
            self.findings
                .insert(repo.to_owned(), vec![format!("{code}:{repo}:{rule}")]);
            return Ok(());
        }
        self.findings.remove(repo);
        push_ref_changes(batch, repo, &wanted, exported)?;
        if let Some(Head::Symbolic(target)) = &disk.head
            && self.heads.get(repo) != disk.head.as_ref()
        {
            batch.push(&Payload::GitRef {
                repo: repo.to_owned(),
                name: "HEAD".to_owned(),
                old_oid: None,
                new_oid: None,
                symref: Some(target.clone()),
            })?;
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
            manifest: self
                .files
                .iter()
                .map(|(path, stamp)| stamp.manifest(path))
                .collect(),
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

fn is_record(path: &str) -> bool {
    is_agent_record(path)
        || (path.starts_with(&format!("{CONVERSATIONS_DIR}/"))
            && path.ends_with("/conversation.json"))
}

/// The ref payloads that bring the log's refs of `repo` to `wanted`: each changed ref is set,
/// and each exported ref no longer on disk is deleted.
fn push_ref_changes(
    batch: &mut StagedBatch,
    repo: &str,
    wanted: &[(String, Vec<u8>)],
    exported: &ExportedRefs,
) -> Result<(), ProjectionError> {
    for (name, id) in wanted {
        let old_oid = exported.get(&(repo.to_owned(), name.clone()));
        if old_oid != Some(id) {
            batch.push(&Payload::GitRef {
                repo: repo.to_owned(),
                name: name.clone(),
                old_oid: old_oid.cloned(),
                new_oid: Some(id.clone()),
                symref: None,
            })?;
        }
    }
    for ((ref_repo, name), id) in exported {
        if ref_repo == repo && !wanted.iter().any(|(n, _)| n == name) {
            batch.push(&Payload::GitRef {
                repo: repo.to_owned(),
                name: name.clone(),
                old_oid: Some(id.clone()),
                new_oid: None,
                symref: None,
            })?;
        }
    }
    Ok(())
}

/// Whether a backend path is an agent record.
#[must_use]
pub fn is_agent_record(path: &str) -> bool {
    path.starts_with(&format!("{AGENTS_DIR}/"))
}
