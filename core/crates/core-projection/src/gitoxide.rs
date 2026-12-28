//! [`GitBackend`] on gix (gitoxide), the only module that names a git library.
//!
//! gix reads refs (loose and packed) and objects (loose and packed), writes loose objects and refs
//! through its own transactions, and checks a tree out through `gix-worktree-state`, the code path
//! of its own clone. Nothing shells out to `git`.

use std::collections::{BTreeSet, VecDeque};
use std::path::Path;
use std::sync::atomic::AtomicBool;

use core_log::hashes::{GitAlgo, git_oid};
use core_log::payload::GitObject;
use gix::ObjectId;
use gix::objs::Kind;
use gix::prelude::Write as _;
use gix::refs::Target;
use gix::refs::transaction::{Change, LogChange, PreviousValue, RefEdit, RefLog};

use crate::git::{GitBackend, GitError, Head, NodeGitConfig, ObjectWalk, RepoRefs};

/// The gix implementation of [`GitBackend`].
#[derive(Clone, Copy, Debug, Default)]
pub struct Gitoxide;

fn op(error: impl std::fmt::Display) -> GitError {
    GitError::Operation(crate::native::diagnostic(error))
}

fn open(dir: &Path) -> Result<gix::Repository, GitError> {
    gix::open(crate::native::directory(dir).map_err(op)?).map_err(|error| GitError::Repo {
        path: crate::native::display(dir),
        message: crate::native::diagnostic(error),
    })
}

fn oid(bytes: &[u8]) -> Result<ObjectId, GitError> {
    ObjectId::try_from(bytes).map_err(op)
}

const fn kind_code(kind: Kind) -> u8 {
    match kind {
        Kind::Commit => 1,
        Kind::Tree => 2,
        Kind::Blob => 3,
        Kind::Tag => 4,
    }
}

fn kind_of(code: u8) -> Result<Kind, GitError> {
    Ok(match code {
        1 => Kind::Commit,
        2 => Kind::Tree,
        3 => Kind::Blob,
        4 => Kind::Tag,
        other => return Err(GitError::Operation(format!("object type {other}"))),
    })
}

fn algo_of(repo: &gix::Repository) -> Result<GitAlgo, GitError> {
    match repo.object_hash() {
        gix::hash::Kind::Sha1 => Ok(GitAlgo::Sha1),
        #[allow(unreachable_patterns)]
        other => Err(GitError::UnsupportedHash(format!("{other:?}"))),
    }
}

/// Snapshot regular files from the worktree. Building from an empty tree includes deletions.
/// Git's excludes apply to new files only. Neither hooks nor executable filters are invoked.
fn memory_tree(repo: &gix::Repository, dir: &Path) -> Result<ObjectId, GitError> {
    let mut tree = repo.empty_tree().edit().map_err(op)?;
    scan_memory(repo, dir, false, |path, item, kind| {
        let id = repo
            .write_blob_stream(std::fs::File::open(item.path()).map_err(op)?)
            .map_err(op)?;
        tree.upsert(path, kind, id.detach()).map_err(op)?;
        Ok(())
    })?;
    tree.write().map(gix::Id::detach).map_err(op)
}

fn scan_memory(
    repo: &gix::Repository,
    dir: &Path,
    preflight: bool,
    mut visit: impl FnMut(&str, &walkdir::DirEntry, gix::objs::tree::EntryKind) -> Result<(), GitError>,
) -> Result<Option<String>, GitError> {
    let index = repo.index_or_load_from_head_or_empty().map_err(op)?;
    validate_memory_index(&index)?;
    let mut ignores = repo
        .excludes(
            &index,
            None,
            gix::worktree::stack::state::ignore::Source::WorktreeThenIdMappingIfNotSkipped,
        )
        .map_err(op)?;
    let scan = MemoryScan { dir, preflight };
    for item in walkdir::WalkDir::new(dir)
        .sort_by_file_name()
        .into_iter()
        .filter_entry(|item| item.file_name() != ".git")
    {
        let item = item.map_err(op)?;
        match scan.entry(&item, &index, &mut ignores)? {
            MemoryEntry::Skip => (),
            MemoryEntry::Refuse(message) => return Ok(Some(message)),
            MemoryEntry::Keep(path, kind) => visit(&path, &item, kind)?,
        }
    }
    Ok(None)
}

fn validate_memory_index(index: &gix::index::State) -> Result<(), GitError> {
    if index
        .entries()
        .iter()
        .any(|entry| entry.stage_raw() != 0 || entry.mode.is_submodule())
    {
        return Err(op("unmerged index or submodule in memory repository"));
    }
    Ok(())
}

enum MemoryEntry {
    Skip,
    Refuse(String),
    Keep(String, gix::objs::tree::EntryKind),
}

struct MemoryScan<'a> {
    dir: &'a Path,
    preflight: bool,
}

impl MemoryScan<'_> {
    fn entry(
        &self,
        item: &walkdir::DirEntry,
        index: &gix::index::State,
        ignores: &mut gix::AttributeStack<'_>,
    ) -> Result<MemoryEntry, GitError> {
        if item.file_type().is_dir() {
            return Ok(MemoryEntry::Skip);
        }
        let path = crate::layout::to_relative(self.dir, item.path())
            .ok_or_else(|| op("unsupported memory path"))?;
        let tracked = index.entry_by_path(path.as_str().into());
        if tracked.is_none() && ignores.at_path(&path, None).map_err(op)?.is_excluded() {
            return Ok(ignored_memory_entry(&path, self.preflight));
        }
        if !item.file_type().is_file() {
            return Err(op("unsupported special file in memory repository"));
        }
        Ok(MemoryEntry::Keep(path, memory_file_kind(item, tracked)?))
    }
}

fn ignored_memory_entry(path: &str, preflight: bool) -> MemoryEntry {
    if preflight && path.as_bytes().ends_with(b".md") {
        return MemoryEntry::Refuse(format!(
            "ignored Markdown {path}; unignore it or force-add it before retrying"
        ));
    }
    MemoryEntry::Skip
}

impl Gitoxide {
    /// Check for staged-only changes and objects absent from signed memory history.
    ///
    /// # Errors
    /// The repository, index or object database cannot be read.
    pub fn has_private_memory(
        &self,
        dir: &Path,
        known: &BTreeSet<Vec<u8>>,
    ) -> Result<bool, GitError> {
        let repo = open(dir)?;
        let Some(index) = repo.try_index().map_err(op)? else {
            return Ok(true);
        };
        let tree = repo.head_tree_id_or_empty().map_err(op)?.detach();
        let baseline = repo.index_from_tree(&tree).map_err(op)?;
        if index.entries().len() != baseline.entries().len() {
            return Ok(true);
        }
        if index
            .entries()
            .iter()
            .zip(baseline.entries())
            .any(|(a, b)| {
                if a.stage_raw() != 0 || a.id != b.id || a.mode != b.mode {
                    return true;
                }
                a.path(&index) != b.path(&baseline)
            })
        {
            return Ok(true);
        }
        has_unknown_memory_objects(&repo, known)
    }

    /// Hash the committed files of one local memory tip, without reading its ancestry
    /// or checking anything out. A missing object allows recovery from the signed log.
    ///
    /// # Errors
    /// Invalid memory paths, unsupported tree entries or an unreadable repository.
    pub fn memory_hashes(
        &self,
        dir: &Path,
        tip: &[u8],
    ) -> Result<Option<std::collections::BTreeMap<String, [u8; 32]>>, GitError> {
        let repo = open(dir)?;
        let Some(commit) = repo.try_find_object(oid(tip)?).map_err(op)? else {
            return Ok(None);
        };
        if commit.kind != Kind::Commit {
            return Err(op("invalid memory tip"));
        }
        let root = commit.into_commit().tree_id().map_err(op)?.detach();
        let mut pending = vec![(String::new(), root)];
        let mut hashes = std::collections::BTreeMap::new();
        while let Some((path, id)) = pending.pop() {
            let Some(object) = repo.try_find_object(id).map_err(op)? else {
                return Ok(None);
            };
            match object.kind {
                Kind::Tree => {
                    for entry in object.into_tree().iter() {
                        let entry = entry.map_err(op)?;
                        let name = std::str::from_utf8(entry.filename()).map_err(op)?;
                        let file = memory_entry_path(&path, name)?;
                        pending.push((file, entry.oid().to_owned()));
                    }
                }
                Kind::Blob => {
                    hashes.insert(path, core_log::hashes::sha256(&object.data));
                }
                _ => return Err(op("unsupported memory tree entry")),
            }
        }
        Ok(Some(hashes))
    }

    /// Check the prospective move tree without opening any working-tree memory blobs.
    ///
    /// # Errors
    /// Returns an error for an unreadable or incomplete memory snapshot.
    pub fn check_move_memory(&self, dir: &Path) -> Result<Option<String>, GitError> {
        let repo = open(dir)?;
        let mut root = false;
        let mut system = false;
        let refusal = scan_memory(&repo, dir, true, |path, _, _| {
            root |= path == "MEMORY.md";
            system |= path.starts_with("system/") && path.as_bytes().ends_with(b".md");
            Ok(())
        })?;
        Ok(refusal.or_else(|| {
            (root && system).then(||
                "MEMORY.md hides system/ Markdown; remove MEMORY.md or move system/ memory to the root before retrying".into())
        }))
    }
}

fn memory_file_kind(
    item: &walkdir::DirEntry,
    tracked: Option<&gix::index::Entry>,
) -> Result<gix::objs::tree::EntryKind, GitError> {
    use gix::objs::tree::EntryKind;
    if let Some(entry) = tracked {
        let mode = entry
            .mode
            .to_tree_entry_mode()
            .ok_or_else(|| op("invalid memory index mode"))?;
        if !matches!(mode.kind(), EntryKind::Blob | EntryKind::BlobExecutable) {
            return Err(op("unsupported tracked memory file"));
        }
        if cfg!(windows) {
            return Ok(mode.kind());
        }
    }
    let metadata = item.metadata().map_err(op)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        if metadata.permissions().mode() & 0o100 != 0 {
            return Ok(EntryKind::BlobExecutable);
        }
    }
    #[cfg(not(unix))]
    let _ = metadata;
    Ok(EntryKind::Blob)
}

fn enqueue_children(
    object: gix::Object<'_>,
    queue: &mut VecDeque<ObjectId>,
) -> Result<(), GitError> {
    match object.kind {
        Kind::Commit => {
            let commit = object.into_commit();
            queue.push_back(commit.tree_id().map_err(op)?.detach());
            queue.extend(commit.parent_ids().map(gix::Id::detach));
        }
        Kind::Tree => {
            let tree = object.into_tree();
            for entry in tree.iter() {
                let entry = entry.map_err(op)?;
                // Gitlinks (submodules) name commits of other repositories.
                if !entry.mode().is_commit() {
                    queue.push_back(entry.oid().to_owned());
                }
            }
        }
        Kind::Tag => {
            let tag = object.into_tag();
            queue.push_back(tag.target_id().map_err(op)?.detach());
        }
        Kind::Blob => {}
    }

    Ok(())
}

impl GitBackend for Gitoxide {
    fn commit_memory(
        &self,
        dir: &Path,
        node: &[u8; 32],
        seconds: u64,
    ) -> Result<Option<Vec<u8>>, GitError> {
        if dir.is_symlink() || dir.join(".git").is_symlink() {
            return Err(op("linked memory repository"));
        }
        let repo = open(dir)?;
        let parent = repo.head().map_err(op)?.id().map(gix::Id::detach);
        let original = repo.head_tree_id_or_empty().map_err(op)?.detach();
        let tree = memory_tree(&repo, dir)?;
        if original == tree {
            return Ok(None);
        }
        let timestamp = format!("{seconds} +0000");
        let identity = gix::actor::SignatureRef {
            name: "Baken node".into(),
            email: "node@baken.invalid".into(),
            time: &timestamp,
        };
        let message = format!(
            "checkpoint: uncommitted memory (node {})",
            hex::encode(&node[..4])
        );
        let id = repo
            .commit_as(identity, identity, "HEAD", message, tree, parent)
            .map_err(op)?;
        let mut index = repo.index_from_tree(&tree).map_err(op)?;
        index
            .write(
                gix::index::write::Options::default(),
                #[allow(clippy::default_trait_access)]
                Default::default(),
            )
            .map_err(op)?;
        Ok(Some(id.as_bytes().to_vec()))
    }

    fn algo(&self, dir: &Path) -> Result<GitAlgo, GitError> {
        algo_of(&open(dir)?)
    }

    fn refs(&self, dir: &Path) -> Result<RepoRefs, GitError> {
        let repo = open(dir)?;
        let head =
            repo.refs
                .try_find("HEAD")
                .map_err(op)?
                .map(|reference| match reference.target {
                    Target::Symbolic(name) => Head::Symbolic(name.as_bstr().to_string()),
                    Target::Object(id) => Head::Detached(id.as_bytes().to_vec()),
                });
        let mut refs = Vec::new();
        let platform = repo.refs.iter().map_err(op)?;
        for reference in platform.all().map_err(op)? {
            let reference = reference.map_err(op)?;
            let name = reference.name.as_bstr().to_string();
            if !name.starts_with("refs/") {
                continue;
            }
            if let Target::Object(id) = reference.target {
                refs.push((name, id.as_bytes().to_vec()));
            }
        }
        refs.sort();
        Ok(RepoRefs { head, refs })
    }

    fn objects_since(
        &self,
        dir: &Path,
        tips: &[Vec<u8>],
        known: &dyn Fn(&[u8]) -> bool,
    ) -> Result<Vec<GitObject>, GitError> {
        let mut out = Vec::new();
        self.visit_objects_since(ObjectWalk { dir, tips, known }, u64::MAX, &mut |object| {
            out.push(object);
            Ok(())
        })?;
        Ok(out)
    }

    fn visit_objects_since(
        &self,
        walk: ObjectWalk<'_>,
        limit: u64,
        visit: &mut dyn FnMut(GitObject) -> Result<(), GitError>,
    ) -> Result<bool, GitError> {
        let ObjectWalk { dir, tips, known } = walk;
        let repo = open(dir)?;
        let mut seen: BTreeSet<ObjectId> = BTreeSet::new();
        let mut queue: VecDeque<ObjectId> = VecDeque::new();
        for tip in tips {
            queue.push_back(oid(tip)?);
        }
        while let Some(id) = queue.pop_front() {
            if !seen.insert(id) || known(id.as_bytes()) {
                continue;
            }
            // Refuse a giant blob from its header before allocating the uncompressed body.
            if limit != u64::MAX && repo.find_header(id).map_err(op)?.size() > limit {
                return Ok(true);
            }
            let object = repo.find_object(id).map_err(op)?;
            let kind = object.kind;
            let data = object.data.clone();
            enqueue_children(object, &mut queue)?;
            visit(GitObject {
                oid: id.as_bytes().to_vec(),
                kind: kind_code(kind),
                content: data,
            })?;
        }
        Ok(false)
    }

    fn init(&self, dir: &Path, config: &NodeGitConfig) -> Result<(), GitError> {
        std::fs::create_dir_all(dir).map_err(op)?;
        let repo = gix::init(crate::native::directory(dir).map_err(op)?).map_err(|error| {
            GitError::Repo {
                path: crate::native::display(dir),
                message: crate::native::diagnostic(error),
            }
        })?;
        let config_path = repo.git_dir().join("config");
        let mut file = gix::config::File::from_path_no_includes(
            config_path.clone(),
            gix::config::Source::Local,
        )
        .map_err(op)?;
        file.set_raw_value_by("core", None, "autocrlf", "false")
            .map_err(op)?;
        file.set_raw_value_by("core", None, "logAllRefUpdates", "false")
            .map_err(op)?;
        #[cfg(windows)]
        file.set_raw_value_by("core", None, "longpaths", "true")
            .map_err(op)?;
        if let Some(hooks) = &config.hooks_path {
            let hooks = crate::native::display(hooks).replace('\\', "/");
            file.set_raw_value_by("core", None, "hooksPath", hooks.as_str())
                .map_err(op)?;
        }
        let mut bytes = Vec::new();
        file.write_to(&mut bytes).map_err(op)?;
        std::fs::write(&config_path, bytes).map_err(op)?;
        Ok(())
    }

    fn write_objects(&self, dir: &Path, objects: &[GitObject]) -> Result<(), GitError> {
        let repo = open(dir)?;
        let algo = algo_of(&repo)?;
        for object in objects {
            let kind = kind_of(object.kind)?;
            let expected = git_oid(algo, &kind.to_string(), &object.content).map_err(op)?;
            if expected != object.oid {
                return Err(GitError::Operation(format!(
                    "object id {} does not match its content",
                    hex::encode(&object.oid)
                )));
            }
            let written = repo.objects.write_buf(kind, &object.content).map_err(op)?;
            if written.as_bytes() != object.oid.as_slice() {
                return Err(GitError::Operation("written object id differs".into()));
            }
        }
        Ok(())
    }

    fn set_refs(
        &self,
        dir: &Path,
        refs: &[(String, Vec<u8>)],
        head: Option<&Head>,
    ) -> Result<(), GitError> {
        let repo = open(dir)?;
        let log = LogChange {
            mode: RefLog::AndReference,
            force_create_reflog: false,
            message: "baken materialize".into(),
        };
        let mut edits = Vec::new();
        for (name, id) in refs {
            edits.push(RefEdit {
                change: Change::Update {
                    log: log.clone(),
                    expected: PreviousValue::Any,
                    new: Target::Object(oid(id)?),
                },
                name: name.as_str().try_into().map_err(op)?,
                deref: false,
            });
        }
        if let Some(head) = head {
            let new = match head {
                Head::Symbolic(target) => Target::Symbolic(target.as_str().try_into().map_err(op)?),
                Head::Detached(id) => Target::Object(oid(id)?),
            };
            edits.push(RefEdit {
                change: Change::Update {
                    log,
                    expected: PreviousValue::Any,
                    new,
                },
                name: "HEAD".try_into().map_err(op)?,
                deref: false,
            });
        }
        repo.edit_references(edits).map_err(op)?;
        Ok(())
    }

    fn checkout_head(&self, dir: &Path) -> Result<(), GitError> {
        let repo = open(dir)?;
        let mut head = repo.head().map_err(op)?;
        if head.is_unborn() {
            return Ok(());
        }
        let tree = head
            .peel_to_commit()
            .map_err(op)?
            .tree_id()
            .map_err(op)?
            .detach();
        let workdir = repo
            .workdir()
            .ok_or_else(|| GitError::Operation("bare repository".into()))?
            .to_path_buf();
        let mut index = repo.index_from_tree(&tree).map_err(op)?;
        let mut options = repo
            .checkout_options(gix::worktree::stack::state::attributes::Source::IdMapping)
            .map_err(op)?;
        options.destination_is_initially_empty = false;
        options.overwrite_existing = true;
        let objects = repo.objects.clone().into_arc().map_err(op)?;
        let interrupt = AtomicBool::new(false);
        gix::worktree::state::checkout(
            &mut index,
            workdir,
            objects,
            &gix::progress::Discard,
            &gix::progress::Discard,
            &interrupt,
            options,
        )
        .map_err(op)?;
        index
            .write(
                gix::index::write::Options::default(),
                #[allow(clippy::default_trait_access)]
                Default::default(),
            )
            .map_err(op)?;
        Ok(())
    }
}

fn memory_entry_path(path: &str, name: &str) -> Result<String, GitError> {
    let file = if path.is_empty() {
        name.to_owned()
    } else {
        format!("{path}/{name}")
    };
    if !core_log::allowlist::is_well_formed(&file) {
        return Err(op("invalid memory path"));
    }
    Ok(file)
}

fn has_unknown_memory_objects(
    repo: &gix::Repository,
    known: &BTreeSet<Vec<u8>>,
) -> Result<bool, GitError> {
    for id in repo.objects.iter().map_err(op)? {
        if !known.contains(id.map_err(op)?.as_bytes()) {
            return Ok(true);
        }
    }
    Ok(false)
}
