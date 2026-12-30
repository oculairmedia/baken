//! The materializer (C1 §6.2): rebuild an agent's letta-code files from the canonical line, on
//! becoming holder and in a move's verify step.
//!
//! 1. Fold the payloads in seq order (offset-checked appends, old-oid-checked refs; paths off the
//!    allowlist are skipped and alarmed).
//! 2. Write every file verbatim; for each memfs repository, initialise `.git` node-locally
//!    (`core.hooksPath`, `core.autocrlf=false`), write the objects, set refs and `HEAD`, and check
//!    the working tree out from `HEAD`.
//! 3. Read the result back from disk (SHA-256 per replicated file, refs from git) and compare it
//!    with the checkpoint: the manifest check is the backstop against any rewrite (L12).

use std::collections::{BTreeMap, BTreeSet};
use std::fs::File;
use std::io;
use std::path::{Path, PathBuf};

use core_log::fold::StateFold;
use core_log::payload::{Checkpoint, GitObject, ManifestEntry, Payload, RefEntry, kind};
use walkdir::WalkDir;

use crate::ProjectionError;
use crate::git::{GitBackend, Head, NodeGitConfig};
use crate::layout::{self, PathClass, classify};

mod durability;

/// Flush a recovery directory with the same platform barrier as installation.
///
/// # Errors
/// Returns the platform open or sync error.
pub fn sync_directory(path: &Path) -> std::io::Result<()> {
    durability::sync(path)
}

/// A materialized store, read back from disk.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Materialized {
    /// SHA-256 and length of every replicated file on disk, sorted by path.
    pub manifest: Vec<ManifestEntry>,
    /// Every ref of every memfs repository on disk (`HEAD` only when detached), sorted.
    pub refs: Vec<RefEntry>,
    /// Paths the line named off the allowlist: skipped, never written.
    pub alarms: Vec<String>,
    /// The memfs repositories written.
    pub repos: Vec<String>,
}

/// One `verify_failed` difference: path, expected SHA-256, actual SHA-256 (absent: `None`).
pub type Diff = (String, [u8; 32], Option<[u8; 32]>);

/// How a materialized store differs from a checkpoint.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Mismatch {
    /// File differences, sorted by path.
    pub diffs: Vec<Diff>,
    /// Whether the refs differ.
    pub refs_mismatch: bool,
}

impl Materialized {
    /// Check file ownership, repository roots and staged repository leaves before both
    /// verification and live installation. A deleted subagent can leave old Git entries behind.
    /// They confer no ownership. A link checked out into a staged repository is reported here,
    /// so the source receives the refusal before it seals.
    ///
    /// # Errors
    ///
    /// Returns an I/O error when the live owner, the staged repositories or transcript metadata
    /// cannot be checked.
    pub fn install_conflicts(
        &self,
        staging: &Path,
        live: &Path,
    ) -> Result<Vec<String>, ProjectionError> {
        let mut blocked = conflicts(live, self.manifest.iter().map(|entry| entry.path.as_str()))?;
        let agents: BTreeSet<_> = self
            .manifest
            .iter()
            .filter_map(|entry| layout::agent_of_record(&entry.path))
            .collect();
        let mut owners = BTreeSet::new();
        for repo in &self.repos {
            let allowed = repo_owner(repo)
                .is_some_and(|owner| agents.contains(owner) && owners.insert(owner));
            if !allowed {
                blocked.push(repo.clone());
            }
        }
        blocked.extend(durability::staged_links(staging, &self.repos)?);
        if blocked.is_empty() {
            durability::check_markers(live, self)?;
        }
        Ok(blocked)
    }

    /// Compares with `checkpoint` exactly: every manifest line and every ref.
    ///
    /// # Errors
    ///
    /// The [`Mismatch`].
    pub fn verify(&self, checkpoint: &Checkpoint) -> Result<(), Mismatch> {
        let mut diffs = Vec::new();
        let actual: BTreeMap<&str, &ManifestEntry> =
            self.manifest.iter().map(|e| (e.path.as_str(), e)).collect();
        let expected: BTreeMap<&str, &ManifestEntry> = checkpoint
            .manifest
            .iter()
            .map(|e| (e.path.as_str(), e))
            .collect();
        for (path, want) in &expected {
            match actual.get(path) {
                Some(got) if got.sha256 == want.sha256 && got.len == want.len => {}
                Some(got) => diffs.push(((*path).to_owned(), want.sha256, Some(got.sha256))),
                None => diffs.push(((*path).to_owned(), want.sha256, None)),
            }
        }
        for (path, got) in &actual {
            if !expected.contains_key(path) {
                diffs.push(((*path).to_owned(), [0; 32], Some(got.sha256)));
            }
        }
        diffs.sort();
        let refs_mismatch = self.refs != checkpoint.refs;
        if diffs.is_empty() && !refs_mismatch {
            Ok(())
        } else {
            Err(Mismatch {
                diffs,
                refs_mismatch,
            })
        }
    }
}

/// Builds stores from the log.
#[derive(Clone, Debug)]
pub struct Materializer<G> {
    git: G,
    config: NodeGitConfig,
}

#[derive(Default)]
struct Repo {
    objects: Vec<GitObject>,
    head: Option<Head>,
}

impl<G: GitBackend> Materializer<G> {
    /// A materializer that gives every repository `config` (this node's hooks dir).
    pub const fn new(git: G, config: NodeGitConfig) -> Self {
        Self { git, config }
    }

    /// Materializes `payloads` (the canonical line up to some seq, in order) into the empty
    /// directory `staging`, then reads it back.
    ///
    /// # Errors
    ///
    /// [`ProjectionError::Fold`] for a payload that does not apply (a wrong append offset, a ref
    /// whose old oid is not current); [`ProjectionError::StoreFormatUnsupported`] for an unknown
    /// kind below `0x8000`; I/O and git errors.
    pub fn materialize<'a>(
        &self,
        payloads: impl IntoIterator<Item = &'a Payload>,
        staging: &Path,
    ) -> Result<Materialized, ProjectionError> {
        let mut fold = StateFold::new();
        let mut repos: BTreeMap<String, Repo> = BTreeMap::new();
        for payload in payloads {
            if let Payload::Unknown { kind: code, .. } = payload
                && *code < kind::IGNORABLE_FROM
            {
                return Err(ProjectionError::StoreFormatUnsupported(*code));
            }
            fold.apply(payload)?;
            match payload {
                Payload::GitObjects { repo, objects, .. } if repo_allowed(repo) => {
                    repos
                        .entry(repo.clone())
                        .or_default()
                        .objects
                        .extend(objects.iter().cloned());
                }
                Payload::GitRef {
                    repo,
                    name,
                    new_oid,
                    symref,
                    ..
                } if name == "HEAD" && repo_allowed(repo) => {
                    let entry = repos.entry(repo.clone()).or_default();
                    entry.head = match (symref, new_oid) {
                        (Some(target), _) => Some(Head::Symbolic(target.clone())),
                        (None, Some(id)) => Some(Head::Detached(id.clone())),
                        (None, None) => None,
                    };
                }
                _ => {}
            }
        }
        std::fs::create_dir_all(staging).map_err(|e| ProjectionError::io(staging, &e))?;
        for entry in fold.manifest() {
            let content = fold.file(&entry.path).unwrap_or_default();
            let native = layout::to_native(staging, &entry.path);
            if let Some(parent) = native.parent() {
                std::fs::create_dir_all(parent).map_err(|e| ProjectionError::io(parent, &e))?;
            }
            std::fs::write(&native, content).map_err(|e| ProjectionError::io(&native, &e))?;
        }
        let refs = fold.refs();
        for (name, repo) in &repos {
            let dir = layout::to_native(staging, name);
            self.git.init(&dir, &self.config)?;
            self.git.write_objects(&dir, &repo.objects)?;
            let direct: Vec<(String, Vec<u8>)> = refs
                .iter()
                .filter(|r| r.repo == *name && r.name != "HEAD")
                .map(|r| (r.name.clone(), r.oid.clone()))
                .collect();
            self.git.set_refs(&dir, &direct, repo.head.as_ref())?;
            self.git.checkout_head(&dir)?;
        }
        let mut materialized = read_back(&self.git, staging, repos.keys().cloned().collect())?;
        materialized.alarms = fold.alarms().to_vec();
        Ok(materialized)
    }
}

// Only the two layouts emitted by memfs_repo_of are replaceable. A flat and a
// nested tree for the same agent would overlap during publication.
fn repo_owner(repo: &str) -> Option<&str> {
    let owner = layout::repo_agent(repo)?;
    let mut parts = repo.split('/').skip(2);
    (repo_allowed(repo) && matches!((parts.next(), parts.next()), (None | Some("memory"), None)))
        .then_some(owner)
}

fn repo_allowed(repo: &str) -> bool {
    layout::repo_agent(repo).is_some() && core_log::allowlist::is_well_formed(repo)
}

/// Reads a backend tree back: the manifest of its replicated files and the refs of `repos`.
///
/// # Errors
///
/// I/O and git errors.
pub fn read_back<G: GitBackend>(
    git: &G,
    root: &Path,
    repos: Vec<String>,
) -> Result<Materialized, ProjectionError> {
    let manifest = disk_manifest(root, |_| true)?;
    let mut refs = Vec::new();
    for repo in &repos {
        let disk = git.refs(&layout::to_native(root, repo))?;
        for (name, oid) in disk.refs {
            refs.push(RefEntry {
                repo: repo.clone(),
                name,
                oid,
            });
        }
        if let Some(Head::Detached(oid)) = disk.head {
            refs.push(RefEntry {
                repo: repo.clone(),
                name: "HEAD".to_owned(),
                oid,
            });
        }
    }
    refs.sort();
    Ok(Materialized {
        manifest,
        refs,
        alarms: Vec::new(),
        repos,
    })
}

/// SHA-256 and length of every replicated file under `root` that `keep` accepts, sorted by path.
///
/// # Errors
///
/// I/O errors.
pub fn disk_manifest(
    root: &Path,
    keep: impl Fn(&str) -> bool,
) -> Result<Vec<ManifestEntry>, ProjectionError> {
    let mut out = Vec::new();
    for entry in WalkDir::new(root).sort_by_file_name() {
        let entry = entry.map_err(|e| ProjectionError::Io(e.to_string()))?;
        if !entry.file_type().is_file() {
            continue;
        }
        let Some(path) = layout::to_relative(root, entry.path()) else {
            continue;
        };
        if classify(&path) != PathClass::Replicated || !keep(&path) {
            continue;
        }
        let content =
            std::fs::read(entry.path()).map_err(|e| ProjectionError::io(entry.path(), &e))?;
        out.push(ManifestEntry {
            sha256: core_log::hashes::sha256(&content),
            len: content.len() as u64,
            path,
        });
    }
    out.sort();
    Ok(out)
}

/// Preflight a complete replicated manifest against the live backend (A1-9, A1-11).
/// Agent records identify the tree, including its subagents. A named conversation's owner
/// comes from the live record, never from the staged file about to replace it.
///
/// # Errors
///
/// A live record could not be read. An unreadable record must never authorize replacement.
pub fn conflicts<'a>(
    live: &Path,
    paths: impl IntoIterator<Item = &'a str>,
) -> Result<Vec<String>, ProjectionError> {
    let paths: BTreeSet<_> = paths.into_iter().collect();
    let tree: BTreeSet<_> = paths
        .iter()
        .filter_map(|p| layout::agent_of_record(p))
        .collect();
    let mut directories = BTreeMap::new();
    let mut blocked = Vec::new();
    for path in paths {
        if conflicts_with_tree(live, path, &tree, &mut directories)? {
            blocked.push(path.to_owned());
        }
    }
    Ok(blocked)
}

fn conflicts_with_tree<'a>(
    live: &Path,
    path: &'a str,
    tree: &BTreeSet<String>,
    directories: &mut BTreeMap<&'a str, bool>,
) -> Result<bool, ProjectionError> {
    if classify(path) != PathClass::Replicated {
        return Ok(true);
    }
    if let Some(owner) = layout::settings_owner(path) {
        return Ok(!tree.contains(&owner));
    }
    let Some(dir) = layout::conversation_dir(path) else {
        return Ok(false);
    };
    Ok(match directories.entry(dir) {
        std::collections::btree_map::Entry::Occupied(e) => *e.get(),
        std::collections::btree_map::Entry::Vacant(e) => {
            *e.insert(foreign_conversation(live, dir, tree)?)
        }
    })
}

fn foreign_conversation(
    live: &Path,
    dir: &str,
    tree: &BTreeSet<String>,
) -> Result<bool, ProjectionError> {
    if let Some(layout::ConversationKey::Default { agent }) = layout::conversation_key(dir) {
        return Ok(!tree.contains(&agent));
    }
    let record = durability::checked_path(
        live,
        &format!("{}/{dir}/conversation.json", layout::CONVERSATIONS_DIR),
    )?;
    let bytes = match std::fs::read(&record) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(e) => return Err(ProjectionError::io(&record, &e)),
    };
    let Ok(value) = serde_json::from_slice::<serde_json::Value>(&bytes) else {
        return Ok(true);
    };
    let owner = ["agent_id", "agentId"]
        .iter()
        .find_map(|key| value.get(key).and_then(serde_json::Value::as_str));
    Ok(owner.is_none_or(|id| !tree.contains(id)))
}

/// Moves a materialized agent from `staging` into the live backend `live`: each replicated file
/// replaces its live copy and each memfs repository replaces the live one. Node-local files in
/// `live` (caches, settings, other agents) are left alone. Successful return means the file
/// and destination directory barriers have completed, so the caller can retire its intent.
///
/// # Errors
///
/// [ProjectionError::PathConflict] before any mutation if a path is outside the agent tree,
/// or an I/O error while checking, moving or synchronizing files and directories.
pub fn install(
    staging: &Path,
    live: &Path,
    materialized: &Materialized,
) -> Result<(), ProjectionError> {
    install_with_sync(staging, live, materialized, durability::sync)
}

fn install_with_sync(
    staging: &Path,
    live: &Path,
    materialized: &Materialized,
    mut sync: impl FnMut(&Path) -> io::Result<()>,
) -> Result<(), ProjectionError> {
    install_using(
        (staging, live),
        materialized,
        &mut sync,
        |_, from, to, barrier| {
            if from.is_dir() && to.exists() {
                std::fs::remove_dir_all(to).map_err(|e| ProjectionError::io(to, &e))?;
            }
            move_path(from, to, barrier)
        },
    )
}

/// Windows cannot flush a read-only file through a newly opened handle.
/// Retire the complete destination instead of refreshing individual objects.
///
/// # Errors
/// Returns an error if the destination cannot be enumerated.
pub fn needs_republication(path: &Path) -> io::Result<bool> {
    if cfg!(windows) {
        for entry in WalkDir::new(path).follow_root_links(false) {
            let entry = entry.map_err(io::Error::other)?;
            if entry.file_type().is_file()
                && entry
                    .metadata()
                    .map_err(io::Error::other)?
                    .permissions()
                    .readonly()
            {
                return Ok(true);
            }
        }
    }
    Ok(false)
}

/// Retire each live destination immediately before exclusive publication.
/// Return false from `retire` to keep an already canonical destination.
///
/// # Errors
/// Any failure leaves recovery to the caller's durable install intent.
pub fn install_preserving(
    staging: &Path,
    live: &Path,
    materialized: &Materialized,
    mut retire: impl FnMut(&str, &Path) -> io::Result<bool>,
) -> Result<(), ProjectionError> {
    install_using(
        (staging, live),
        materialized,
        durability::sync,
        |relative, from, to, barrier| {
            let publish = retire(relative, to).map_err(|e| ProjectionError::io(to, &e))?;
            if !publish {
                return durability::sync_kept(to);
            }
            publish_destination(from, to, barrier.requires_copy(from))
                .map_err(|e| ProjectionError::io(to, &e))
        },
    )
}

fn publish_destination(from: &Path, to: &Path, copy: bool) -> io::Result<()> {
    if from.is_dir() {
        return publish_repository_exclusive(from, to, copy);
    }
    if copy {
        copy_exclusive(from, to)
    } else {
        publish_exclusive(from, to)
    }
}

fn publish_exclusive(from: &Path, to: &Path) -> io::Result<()> {
    if std::fs::hard_link(from, to).is_ok() {
        return Ok(());
    }
    copy_exclusive(from, to)
}

fn copy_exclusive(from: &Path, to: &Path) -> io::Result<()> {
    let parent = to.parent().ok_or(io::ErrorKind::InvalidInput)?;
    let dir = crate::native::directory(parent)?;
    let dest = dir.join(to.file_name().ok_or(io::ErrorKind::InvalidInput)?);
    let mut tmp = tempfile::NamedTempFile::new_in(dir)?;
    let mut file = File::open(from)?;
    let meta = file.metadata()?;
    if io::copy(&mut file, tmp.as_file_mut())? != meta.len() {
        return Err(io::ErrorKind::UnexpectedEof.into());
    }
    tmp.as_file().sync_all()?;
    // Windows persist resets attributes. Retain the writable handle through
    // permission restoration and the final data/metadata barrier.
    let published = tmp.persist_noclobber(dest).map_err(|e| e.error)?;
    published.set_permissions(meta.permissions())?;
    published.sync_all()
}

fn publish_repository_exclusive(from: &Path, to: &Path, copy: bool) -> io::Result<()> {
    if to.try_exists()? {
        return Err(io::ErrorKind::AlreadyExists.into());
    }
    if !copy {
        match std::fs::rename(from, to) {
            Ok(()) => return Ok(()),
            Err(error) if error.kind() != io::ErrorKind::CrossesDevices => return Err(error),
            Err(_) => {}
        }
    }
    let parent = to.parent().ok_or(io::ErrorKind::InvalidInput)?;
    let private = tempfile::tempdir_in(crate::native::directory(parent)?)?;
    let staged = private.path().join("repository");
    copy_repository(from, &staged)?;
    std::fs::rename(staged, to)
}

fn copy_repository(from: &Path, to: &Path) -> io::Result<()> {
    std::fs::create_dir(to)?;
    for child in std::fs::read_dir(from)? {
        let child = child?;
        let dest = to.join(child.file_name());
        if child.file_type()?.is_dir() {
            copy_repository(&child.path(), &dest)?;
        } else {
            copy_exclusive(&child.path(), &dest)?;
        }
    }
    sync_directory(to)
}

fn install_using(
    roots: (&Path, &Path),
    materialized: &Materialized,
    mut sync: impl FnMut(&Path) -> io::Result<()>,
    mut publish: impl FnMut(&str, &Path, &Path, &durability::Barrier) -> Result<(), ProjectionError>,
) -> Result<(), ProjectionError> {
    let (staging, live) = roots;
    let blocked = materialized.install_conflicts(staging, live)?;
    if !blocked.is_empty() {
        return Err(ProjectionError::PathConflict(blocked));
    }
    let barrier = durability::Barrier::prepare(staging, live, materialized, &mut sync)?;
    for entry in &materialized.manifest {
        let from = layout::to_native(staging, &entry.path);
        let to = layout::to_native(live, &entry.path);
        prepare_install_parent(&to)?;
        publish(&entry.path, &from, &to, &barrier)?;
        if layout::is_transcript(&entry.path) {
            restore_transcript_manifest(&to).map_err(|error| ProjectionError::io(&to, &error))?;
        }
    }
    for repo in &materialized.repos {
        let from = layout::to_native(staging, repo);
        let to = layout::to_native(live, repo);
        prepare_install_parent(&to)?;
        publish(repo, &from, &to, &barrier)?;
    }
    barrier.finish(sync)
}

fn prepare_install_parent(to: &Path) -> Result<(), ProjectionError> {
    if let Some(parent) = to.parent() {
        std::fs::create_dir_all(parent).map_err(|e| ProjectionError::io(parent, &e))?;
    }
    Ok(())
}

/// The pinned runtime treats a nonempty transcript without its format marker as legacy.
/// Recreate only the known session format, without copying migration history or host paths.
fn restore_transcript_manifest(transcript: &Path) -> std::io::Result<()> {
    use std::io::Write as _;

    const MANIFEST: &[u8] = br#"{"schema_version":2,"message_format":"pi-session-entry-jsonl","provider_stack":"pi-ai"}"#;
    let cache = transcript.with_file_name("manifest.json");
    if durability::marker_exists(&cache)? {
        return Ok(());
    }
    if !has_session_header(transcript)? {
        return Ok(());
    }
    publish_marker(&cache, |file| file.write_all(MANIFEST))
}

fn has_session_header(transcript: &Path) -> std::io::Result<bool> {
    use std::io::{BufRead, BufReader, Read};

    const HEADER_LIMIT: u64 = 64 * 1024;
    let mut header = Vec::new();
    let file = std::fs::File::open(transcript)?;
    let size = BufReader::new(file)
        .take(HEADER_LIMIT)
        .read_until(b'\n', &mut header)?;
    if size as u64 >= HEADER_LIMIT {
        return Ok(false);
    }
    Ok(
        serde_json::from_slice::<serde_json::Value>(&header).is_ok_and(|row| {
            row["type"].as_str() == Some("session")
                && row["version"].as_u64() == Some(3)
                && row["id"].is_string()
        }),
    )
}

/// A failed write leaves the repair retryable. A regular marker created concurrently wins.
fn publish_marker(
    path: &Path,
    write: impl FnOnce(&mut std::fs::File) -> std::io::Result<()>,
) -> std::io::Result<()> {
    let dir = path.parent().ok_or(std::io::ErrorKind::InvalidInput)?;
    let dir = crate::native::directory(dir)?;
    let destination = dir.join(path.file_name().ok_or(io::ErrorKind::InvalidInput)?);
    let mut temporary = tempfile::NamedTempFile::new_in(dir)?;
    write(temporary.as_file_mut())?;
    temporary.as_file().sync_all()?;
    match temporary.persist_noclobber(destination) {
        Ok(_) => Ok(()),
        Err(error) if error.error.kind() == io::ErrorKind::AlreadyExists => {
            if durability::marker_exists(path)? {
                Ok(())
            } else {
                Err(error.error)
            }
        }
        Err(error) => Err(error.error),
    }
}

fn move_path(from: &Path, to: &Path, barrier: &durability::Barrier) -> Result<(), ProjectionError> {
    if !barrier.requires_copy(from) && std::fs::rename(from, to).is_ok() {
        return Ok(());
    }
    // Cross-volume moves and Windows read-only sources use synced adjacent copies.
    copy_path(from, to, std::io::copy)
}

fn copy_path(
    from: &Path,
    to: &Path,
    mut copy: impl FnMut(&mut File, &mut File) -> io::Result<u64>,
) -> Result<(), ProjectionError> {
    if from
        .symlink_metadata()
        .map_err(|e| ProjectionError::io(from, &e))?
        .is_dir()
    {
        for entry in WalkDir::new(from).follow_root_links(false) {
            let entry = entry.map_err(|e| ProjectionError::Io(e.to_string()))?;
            let relative = entry
                .path()
                .strip_prefix(from)
                .map_err(|e| ProjectionError::Io(e.to_string()))?;
            let target: PathBuf = to.join(relative);
            if entry.file_type().is_dir() {
                std::fs::create_dir_all(&target).map_err(|e| ProjectionError::io(&target, &e))?;
            } else {
                publish_copy(entry.path(), &target, &mut copy)
                    .map_err(|e| ProjectionError::io(&target, &e))?;
            }
        }
        std::fs::remove_dir_all(from).map_err(|e| ProjectionError::io(from, &e))?;
    } else {
        publish_copy(from, to, copy).map_err(|e| ProjectionError::io(to, &e))?;
        std::fs::remove_file(from).map_err(|e| ProjectionError::io(from, &e))?;
    }
    Ok(())
}

/// Never expose a partial record: on restart, an unreadable owner must block installation.
fn publish_copy(
    from: &Path,
    to: &Path,
    copy: impl FnOnce(&mut File, &mut File) -> io::Result<u64>,
) -> io::Result<()> {
    if !from.symlink_metadata()?.is_file() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let mut source = File::open(from)?;
    let expected = source.metadata()?;
    let parent = to.parent().ok_or(io::ErrorKind::InvalidInput)?;
    let parent = crate::native::directory(parent)?;
    // On Windows, tempfile marks a new file temporary and persist resets its read-only bit.
    // Use an ordinary exclusive handle there so rename preserves the staged permissions.
    #[cfg(windows)]
    let mut temporary = tempfile::Builder::new().make_in(parent, |path| File::create_new(path))?;
    #[cfg(not(windows))]
    let mut temporary = tempfile::NamedTempFile::new_in(parent)?;

    let copied = copy(&mut source, temporary.as_file_mut())?;
    let written = temporary.as_file().metadata()?;
    if copied != expected.len() || written.len() != expected.len() {
        return Err(io::ErrorKind::UnexpectedEof.into());
    }
    temporary
        .as_file()
        .set_permissions(expected.permissions())?;
    let result = temporary
        .as_file()
        .sync_all()
        .and_then(|()| std::fs::rename(temporary.path(), to));
    if result.is_ok() {
        temporary.disable_cleanup(true);
    } else {
        // A read-only file on Windows would otherwise survive the temporary file's cleanup.
        let _ = temporary.as_file().set_permissions(written.permissions());
    }
    result
}

#[cfg(test)]
mod marker_tests {
    use std::io::Write as _;

    use super::{publish_marker, restore_transcript_manifest};

    #[test]
    fn a_short_marker_write_does_not_prevent_a_later_repair() {
        let dir = tempfile::tempdir().expect("directory");
        let transcript = dir.path().join("messages.jsonl");
        let marker = dir.path().join("manifest.json");
        std::fs::write(&transcript, r#"{"type":"session","version":3,"id":"one"}"#)
            .expect("session");
        let failed = publish_marker(&marker, |file| {
            file.write_all(b"{")?;
            Err(std::io::ErrorKind::Interrupted.into())
        });
        assert!(failed.is_err());
        assert!(!marker.exists());
        restore_transcript_manifest(&transcript).expect("retry");
        let bytes = std::fs::read(marker).expect("repaired marker");
        let value: serde_json::Value = serde_json::from_slice(&bytes).expect("complete marker");
        assert_eq!(value["message_format"], "pi-session-entry-jsonl");
    }

    #[test]
    fn a_concurrent_directory_cannot_win_the_marker_race() {
        let live = tempfile::tempdir().expect("live");
        let marker = live.path().join("manifest.json");
        let result = publish_marker(&marker, |file| {
            file.write_all(b"repair")?;
            std::fs::create_dir(&marker)
        });
        assert!(result.is_err());
        assert!(marker.is_dir());
    }

    #[test]
    fn concurrent_local_metadata_wins_even_after_the_repair_is_written() {
        let dir = tempfile::tempdir().expect("directory");
        let marker = dir.path().join("manifest.json");
        publish_marker(&marker, |file| {
            file.write_all(b"repair")?;
            std::fs::write(&marker, b"local")
        })
        .expect("local marker wins");
        assert_eq!(std::fs::read(marker).expect("local metadata"), b"local");
    }
}

#[cfg(test)]
mod copy_tests {
    use std::fs;
    use std::io::{self, Write as _};

    use super::{conflicts, copy_path, layout};
    use crate::ProjectionError;

    #[test]
    fn short_copy_keeps_the_live_owner_readable_for_retry() {
        let stage = tempfile::tempdir().expect("staging");
        let live = tempfile::tempdir().expect("live");
        let dir = layout::ConversationKey::Conversation {
            id: "shared".into(),
        }
        .dir_name();
        let relative = format!("conversations/{dir}/conversation.json");
        let from = stage.path().join("conversation.json");
        let to = layout::to_native(live.path(), &relative);
        let parent = to.parent().expect("conversation directory");
        fs::create_dir_all(parent).expect("mkdir");
        let old = br#"{"agentId":"agent-one","name":"old"}"#;
        let new = br#"{"agent_id":"agent-one","name":"new"}"#;
        fs::write(&to, old).expect("original");
        fs::write(&from, new).expect("staged");

        let failed = copy_path(&from, &to, |_, file| {
            file.write_all(b"{")?;
            assert_eq!(fs::read(&to)?, old);
            Ok(1)
        });
        assert!(matches!(failed, Err(ProjectionError::Io(_))));
        assert_eq!(fs::read(&from).expect("retained source"), new);
        assert_eq!(fs::read(&to).expect("original intact"), old);
        assert_eq!(fs::read_dir(parent).expect("no debris").count(), 1);

        let agent = layout::agent_record_path("agent-one");
        assert!(
            conflicts(live.path(), [agent.as_str(), &relative])
                .expect("retry preflight")
                .is_empty()
        );
        copy_path(&from, &to, io::copy).expect("retry");
        assert_eq!(fs::read(to).expect("installed"), new);
        assert!(!from.exists());
    }

    #[test]
    fn interrupted_tree_copy_leaves_no_partial_file_and_retries_with_source_permissions() {
        let stage = tempfile::tempdir().expect("staging");
        let live = tempfile::tempdir().expect("live");
        let from = stage.path().join("repo");
        let to = live.path().join("repo");
        let entry = "nested/data.bin";
        fs::create_dir_all(from.join("nested")).expect("mkdir");
        let bytes = b"\0\xff\r\npayload";
        fs::write(from.join(entry), bytes).expect("staged");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt as _;
            fs::set_permissions(from.join(entry), fs::Permissions::from_mode(0o751)).expect("mode");
        }
        let permissions = fs::metadata(from.join(entry))
            .expect("source")
            .permissions();
        let failed = copy_path(&from, &to, |_, file| {
            file.write_all(&bytes[..1])?;
            assert!(!to.join(entry).exists());
            Err(io::ErrorKind::Interrupted.into())
        });
        assert!(matches!(failed, Err(ProjectionError::Io(_))));
        assert_eq!(fs::read(from.join(entry)).expect("retained source"), bytes);
        assert_eq!(
            fs::read_dir(to.join("nested")).expect("no debris").count(),
            0
        );

        copy_path(&from, &to, io::copy).expect("retry tree");
        assert!(!from.exists());
        assert_eq!(fs::read(to.join(entry)).expect("installed"), bytes);
        assert_eq!(
            fs::metadata(to.join(entry)).expect("file").permissions(),
            permissions
        );
    }

    #[cfg(windows)]
    #[test]
    fn replacement_keeps_a_read_only_source_read_only_on_windows() {
        let dir = tempfile::tempdir().expect("directory");
        let from = dir.path().join("source");
        let to = dir.path().join("destination");
        fs::write(&from, b"object").expect("source");
        let writable = fs::metadata(&from).expect("source").permissions();
        let mut readonly = writable.clone();
        readonly.set_readonly(true);
        fs::set_permissions(&from, readonly).expect("read-only");
        super::publish_copy(&from, &to, io::copy).expect("install read-only object");
        assert!(
            fs::metadata(&to)
                .expect("installed")
                .permissions()
                .readonly()
        );
        fs::set_permissions(from, writable.clone()).expect("allow source cleanup");
        fs::set_permissions(to, writable).expect("allow target cleanup");
    }
}

#[cfg(test)]
mod displacement_tests {
    use super::*;
    #[test]
    fn publication_never_replaces_a_recreated_path() {
        let temp = tempfile::tempdir().expect("temp");
        let source = temp.path().join("stage");
        let destination = temp.path().join("live");
        std::fs::write(&source, b"canonical").expect("stage");
        std::fs::write(&destination, b"late").expect("late");
        assert!(publish_exclusive(&source, &destination).is_err());
        assert_eq!(std::fs::read(destination).expect("read"), b"late");
    }
}
