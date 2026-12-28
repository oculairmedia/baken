//! A rename keeps the same inode. Sync its data before publication, and then
//! sync the destination directory entries, children before parents. A copy
//! publishes from an already synced sibling temporary instead.

use std::collections::BTreeSet;
use std::fs::{File, Metadata};
use std::io;
use std::path::{Path, PathBuf};

use walkdir::WalkDir;

use super::{Materialized, ProjectionError, repo_allowed};

#[cfg(windows)]
fn linked(metadata: &Metadata) -> bool {
    use std::os::windows::fs::MetadataExt as _;
    const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
    metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
}

#[cfg(not(windows))]
fn linked(metadata: &Metadata) -> bool {
    metadata.is_symlink()
}

pub(super) fn check_markers(live: &Path, projection: &Materialized) -> Result<(), ProjectionError> {
    for entry in &projection.manifest {
        if super::layout::is_transcript(&entry.path) {
            let marker = checked_path(live, &entry.path)?.with_file_name("manifest.json");
            marker_exists(&marker).map_err(|error| ProjectionError::io(&marker, &error))?;
        }
    }
    Ok(())
}

pub(super) fn marker_exists(marker: &Path) -> io::Result<bool> {
    match marker.symlink_metadata() {
        Ok(meta) if meta.is_file() && !linked(&meta) => Ok(true),
        Ok(_) => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "invalid transcript marker",
        )),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(error) => Err(error),
    }
}

/// Checkout materializes a mode 120000 entry as a link. The whole repository moves into
/// the live backend, so every staged leaf must be a regular file or a directory.
pub(super) fn staged_links(
    staging: &Path,
    repos: &[String],
) -> Result<Vec<String>, ProjectionError> {
    let mut found = Vec::new();
    for repo in repos {
        let root = super::layout::to_native(staging, repo);
        for entry in WalkDir::new(&root).follow_root_links(false) {
            let entry = match entry {
                Ok(entry) => entry,
                Err(error) if error.depth() == 0 && root.symlink_metadata().is_err() => break,
                Err(error) => return Err(ProjectionError::Io(error.to_string())),
            };
            let meta = entry
                .metadata()
                .map_err(|error| ProjectionError::Io(error.to_string()))?;
            if linked(&meta) || !(meta.is_dir() || meta.is_file()) {
                let relative = entry
                    .path()
                    .strip_prefix(&root)
                    .map_err(|error| ProjectionError::Io(error.to_string()))?;
                found.push(
                    std::iter::once(repo.clone())
                        .chain(
                            relative
                                .components()
                                .map(|part| part.as_os_str().to_string_lossy().into_owned()),
                        )
                        .collect::<Vec<_>>()
                        .join("/"),
                );
            }
        }
    }
    Ok(found)
}

fn reject_link(path: &Path) -> Result<(), ProjectionError> {
    match path.symlink_metadata() {
        Ok(meta) if linked(&meta) => Err(ProjectionError::Io("linked install path".into())),
        Ok(_) => Ok(()),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(ProjectionError::io(path, &error)),
    }
}

/// Check components before reading a live owner or descending into a repository.
pub(super) fn checked_path(root: &Path, relative: &str) -> Result<PathBuf, ProjectionError> {
    if !core_log::allowlist::is_well_formed(relative) || (cfg!(windows) && relative.contains(':')) {
        return Err(ProjectionError::Io("invalid install path".into()));
    }
    let mut path = root.to_owned();
    reject_link(&path)?;
    for component in relative.split('/') {
        path.push(component);
        reject_link(&path)?;
    }
    Ok(path)
}

#[cfg(not(windows))]
pub(super) fn sync(path: &Path) -> io::Result<()> {
    File::open(path)?.sync_all()
}

#[cfg(windows)]
pub(super) fn sync(path: &Path) -> io::Result<()> {
    use std::os::windows::fs::OpenOptionsExt as _;
    const FILE_FLAG_BACKUP_SEMANTICS: u32 = 0x0200_0000;
    const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;

    // FlushFileBuffers requires GENERIC_WRITE. BACKUP_SEMANTICS lets the
    // same non-truncating open handle directories as well as regular files.
    File::options()
        .write(true)
        .custom_flags(FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT)
        .open(path)?
        .sync_all()
}

/// A canonical match may be an earlier install interrupted before its sync.
/// Walk the actual live repository, whose packed layout may differ from staging.
pub(super) fn sync_kept(path: &Path) -> Result<(), ProjectionError> {
    // Finish enumeration before adjacent temporary copies can appear in it.
    #[cfg(windows)]
    let swap = readonly::Swap::new(path).map_err(|e| ProjectionError::io(path, &e))?;
    let entries = WalkDir::new(path)
        .follow_root_links(false)
        .contents_first(true)
        .into_iter()
        .collect::<Result<Vec<_>, _>>()
        .map_err(|error| ProjectionError::Io(error.to_string()))?;
    for entry in entries {
        let path = entry.path();
        let meta = path
            .symlink_metadata()
            .map_err(|e| ProjectionError::io(path, &e))?;
        if linked(&meta) || !(meta.is_file() || meta.is_dir()) {
            return Err(ProjectionError::Io("invalid kept destination".into()));
        }
        #[cfg(windows)]
        if meta.is_file() && meta.permissions().readonly() {
            swap.replace(path)
                .map_err(|e| ProjectionError::io(path, &e))?;
            continue;
        }
        sync(path).map_err(|e| ProjectionError::io(path, &e))?;
    }
    Ok(())
}

#[cfg(windows)]
pub(super) mod readonly;

#[derive(Default)]
pub(super) struct Barrier {
    directories: BTreeSet<(usize, PathBuf)>,
    copy: BTreeSet<PathBuf>,
}

impl Barrier {
    pub(super) fn prepare(
        staging: &Path,
        live: &Path,
        materialized: &Materialized,
        sync_file: &mut impl FnMut(&Path) -> io::Result<()>,
    ) -> Result<Self, ProjectionError> {
        let mut barrier = Self::default();
        for entry in &materialized.manifest {
            let from = checked_path(staging, &entry.path)?;
            let to = checked_path(live, &entry.path)?;
            barrier.parents(live, &to);
            barrier.file(&from, &from, sync_file)?;
        }
        for repo in &materialized.repos {
            if !repo_allowed(repo) {
                return Err(ProjectionError::PathConflict(vec![repo.clone()]));
            }
            let from = checked_path(staging, repo)?;
            let to = checked_path(live, repo)?;
            barrier.parents(live, &to);
            // Include all of .git, the worktree and even empty directories.
            for entry in WalkDir::new(&from).follow_root_links(false) {
                let entry = entry.map_err(|error| ProjectionError::Io(error.to_string()))?;
                let path = entry.path();
                if entry.file_type().is_dir() {
                    reject_link(path)?;
                    let relative = path
                        .strip_prefix(&from)
                        .map_err(|error| ProjectionError::Io(error.to_string()))?;
                    barrier.directory(if entry.depth() == 0 {
                        to.clone()
                    } else {
                        to.join(relative)
                    });
                } else if entry.depth() == 0 {
                    return Err(ProjectionError::Io("invalid staged repository".into()));
                } else {
                    barrier.file(&from, path, sync_file)?;
                }
            }
        }
        Ok(barrier)
    }

    fn file(
        &mut self,
        source: &Path,
        path: &Path,
        sync_file: &mut impl FnMut(&Path) -> io::Result<()>,
    ) -> Result<(), ProjectionError> {
        let meta = path
            .symlink_metadata()
            .map_err(|e| ProjectionError::io(path, &e))?;
        if linked(&meta) || !meta.is_file() {
            return Err(ProjectionError::Io("invalid staged file".into()));
        }
        if cfg!(windows) && meta.permissions().readonly() {
            // The exclusive temporary in publish_copy holds write access
            // through sync_all even after it restores the read-only attribute.
            self.copy.insert(source.to_owned());
            return Ok(());
        }
        sync_file(path).map_err(|e| ProjectionError::io(path, &e))
    }

    fn parents(&mut self, live: &Path, to: &Path) {
        for parent in to.ancestors().skip(1) {
            self.directory(parent.to_owned());
            if parent == live {
                break;
            }
        }
    }

    fn directory(&mut self, dir: PathBuf) {
        self.directories.insert((dir.components().count(), dir));
    }

    pub(super) fn requires_copy(&self, source: &Path) -> bool {
        self.copy.contains(source)
    }

    pub(super) fn finish(
        self,
        mut sync_dir: impl FnMut(&Path) -> io::Result<()>,
    ) -> Result<(), ProjectionError> {
        for (_, directory) in self.directories.into_iter().rev() {
            reject_link(&directory)?;
            sync_dir(&directory).map_err(|e| ProjectionError::io(&directory, &e))?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::io;
    use std::path::Path;

    use super::super::{Materialized, ProjectionError, disk_manifest, install_with_sync, layout};

    const REPO: &str = "memfs/agent-one/memory";
    const OBJECT: &str = ".git/objects/ef/object";

    fn fixture(stage: &Path) -> Materialized {
        let agent = stage.join(layout::agent_record_path("agent-one"));
        fs::create_dir_all(agent.parent().expect("agents")).expect("agents");
        fs::write(agent, b"{}").expect("agent");
        let repo = stage.join(REPO);
        fs::create_dir_all(repo.join(".git/objects/ef")).expect("objects");
        fs::create_dir_all(repo.join(".git/refs/heads")).expect("empty directory");
        fs::write(repo.join(OBJECT), b"object").expect("object");
        fs::write(repo.join(".git/HEAD"), b"ref: refs/heads/main\n").expect("HEAD");
        fs::write(repo.join("note"), b"memory").expect("worktree");
        Materialized {
            manifest: disk_manifest(stage, |_| true).expect("manifest"),
            repos: vec![REPO.to_owned()],
            ..Materialized::default()
        }
    }

    #[test]
    fn foreign_and_overlapping_repositories_are_rejected_before_replacing_files() {
        for repo in [
            "memfs/another/memory",
            "memfs/agent-one/unrelated",
            "memfs/agent-one",
        ] {
            let stage = tempfile::tempdir().expect("stage");
            let live = tempfile::tempdir().expect("live");
            let mut projection = fixture(stage.path());
            projection.repos.push(repo.to_owned());
            let original = live.path().join(repo).join("keep");
            fs::create_dir_all(original.parent().expect("repo")).expect("live repo");
            fs::write(&original, b"old").expect("live memory");
            let blocked = projection
                .install_conflicts(stage.path(), live.path())
                .expect("preflight");
            assert_eq!(blocked, [repo]);
            let result = install_with_sync(stage.path(), live.path(), &projection, |_| {
                panic!("preflight must precede every install operation")
            });
            assert!(matches!(result, Err(ProjectionError::PathConflict(_))));
            assert_eq!(fs::read(&original).expect("unchanged"), b"old");
            assert!(!live.path().join("agents").exists());
        }
    }

    #[test]
    fn a_flat_repository_is_valid_for_its_recorded_agent() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let mut projection = fixture(stage.path());
        projection.repos = vec!["memfs/agent-one".into()];
        assert!(
            projection
                .install_conflicts(stage.path(), live.path())
                .expect("flat layout")
                .is_empty()
        );
    }

    fn invalid_marker(create: impl FnOnce(&Path)) {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let mut projection = fixture(stage.path());
        let dir = layout::ConversationKey::Default {
            agent: "agent-one".into(),
        }
        .dir_name();
        let parent = Path::new("conversations").join(dir);
        let staged = stage.path().join(&parent);
        fs::create_dir_all(&staged).expect("stage transcript");
        fs::write(
            staged.join("messages.jsonl"),
            br#"{"type":"session","version":3,"id":"local"}"#,
        )
        .expect("session");
        projection.manifest = disk_manifest(stage.path(), |_| true).expect("manifest");
        assert!(
            projection
                .manifest
                .iter()
                .any(|entry| layout::is_transcript(&entry.path))
        );
        let current = live.path().join(&parent);
        fs::create_dir_all(&current).expect("live transcript");
        create(&current.join("manifest.json"));
        assert!(
            projection
                .install_conflicts(stage.path(), live.path())
                .is_err()
        );
        assert!(super::super::install(stage.path(), live.path(), &projection).is_err());
        assert!(!current.join("messages.jsonl").exists());
        assert!(!live.path().join("agents").exists());
    }

    #[test]
    fn a_directory_cannot_stand_in_for_a_transcript_marker() {
        invalid_marker(|marker| fs::create_dir(marker).expect("directory at marker"));
    }

    #[cfg(unix)]
    #[test]
    fn a_dangling_marker_link_is_never_accepted() {
        invalid_marker(|marker| std::os::unix::fs::symlink("absent", marker).expect("marker link"));
    }

    #[test]
    fn files_precede_directory_barriers_and_the_backend_root_is_last() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let projection = fixture(stage.path());
        let local = live.path().join("settings.json");
        fs::write(&local, b"mine").expect("local");
        let mut seen = Vec::new();
        install_with_sync(stage.path(), live.path(), &projection, |path| {
            seen.push(path.to_owned());
            super::sync(path)
        })
        .expect("durable install");
        let agent = layout::agent_record_path("agent-one");
        let staged_repo = stage.path().join(REPO);
        let mut files = [
            stage.path().join(&agent),
            staged_repo.join(OBJECT),
            staged_repo.join(".git/HEAD"),
            staged_repo.join("note"),
        ];
        files.sort();
        let mut called = seen[..files.len()].to_vec();
        called.sort();
        assert_eq!(called, files);
        let dirs = &seen[files.len()..];
        assert_eq!(
            dirs.last().map(std::path::PathBuf::as_path),
            Some(live.path())
        );
        assert!(
            dirs.windows(2)
                .all(|w| w[0].components().count() >= w[1].components().count())
        );
        let repo = live.path().join(REPO);
        for path in [
            live.path().join("agents"),
            live.path().join("memfs"),
            live.path().join("memfs/agent-one"),
            repo.clone(),
            repo.join(".git"),
            repo.join(".git/objects"),
            repo.join(".git/objects/ef"),
            repo.join(".git/refs"),
            repo.join(".git/refs/heads"),
        ] {
            assert!(dirs.contains(&path), "missing directory barrier: {path:?}");
        }
        assert_eq!(dirs.len(), 10);
        assert_eq!(fs::read(local).expect("local"), b"mine");
    }

    #[test]
    fn a_failed_file_or_directory_barrier_never_reports_install_success() {
        for fail_at in [OBJECT, ".git/objects", ""] {
            let stage = tempfile::tempdir().expect("stage");
            let live = tempfile::tempdir().expect("live");
            let projection = fixture(stage.path());
            let target = match fail_at {
                OBJECT => stage.path().join(REPO).join(OBJECT),
                "" => live.path().to_owned(),
                dir => live.path().join(REPO).join(dir),
            };
            let mut last = None;
            let result = install_with_sync(stage.path(), live.path(), &projection, |path| {
                last = Some(path.to_owned());
                if path == target {
                    Err(io::Error::other("sync failed"))
                } else {
                    Ok(())
                }
            });
            assert!(
                matches!(result, Err(ProjectionError::Io(ref reason)) if reason.contains("sync failed"))
            );
            assert_eq!(last.as_ref(), Some(&target));
            assert_eq!(live.path().join(REPO).exists(), fail_at != OBJECT);
        }
    }

    #[cfg(unix)]
    #[test]
    fn a_link_in_the_staged_repository_is_never_flushed_or_installed() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let projection = fixture(stage.path());
        let link = stage.path().join(REPO).join("link");
        std::os::unix::fs::symlink(live.path(), &link).expect("link");
        let result = install_with_sync(stage.path(), live.path(), &projection, |_| {
            panic!("a staged link must be refused before any install operation")
        });
        assert!(
            matches!(result, Err(ProjectionError::PathConflict(ref paths)) if paths == &[format!("{REPO}/link")])
        );
        assert_eq!(fs::read_dir(live.path()).expect("unchanged").count(), 0);
    }

    /// The verification preflight sees a committed link, so the move is refused before the seal.
    #[cfg(unix)]
    #[test]
    fn a_checked_out_link_is_a_conflict_before_verification() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let projection = fixture(stage.path());
        let nested = stage.path().join(REPO).join("notes");
        fs::create_dir_all(&nested).expect("notes");
        std::os::unix::fs::symlink("../note", nested.join("alias")).expect("file link");
        std::os::unix::fs::symlink("absent", stage.path().join(REPO).join("dangling"))
            .expect("dangling link");
        let mut blocked = projection
            .install_conflicts(stage.path(), live.path())
            .expect("preflight");
        blocked.sort();
        assert_eq!(
            blocked,
            [format!("{REPO}/dangling"), format!("{REPO}/notes/alias")]
        );
    }

    #[test]
    fn a_staged_repository_of_files_and_directories_has_no_link_conflict() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let projection = fixture(stage.path());
        assert!(
            projection
                .install_conflicts(stage.path(), live.path())
                .expect("preflight")
                .is_empty()
        );
    }

    #[cfg(unix)]
    #[test]
    fn a_colon_in_an_attachment_name_is_valid_on_unix() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let mut projection = fixture(stage.path());
        let dir = layout::ConversationKey::Default {
            agent: "agent-one".into(),
        }
        .dir_name();
        let attachment = format!("conversations/{dir}/blobs/notes:2026.txt");
        let source = stage.path().join(&attachment);
        fs::create_dir_all(source.parent().expect("blobs")).expect("blobs");
        fs::write(source, b"notes").expect("attachment");
        projection.manifest = disk_manifest(stage.path(), |_| true).expect("manifest");
        assert!(
            projection
                .manifest
                .iter()
                .any(|entry| entry.path == attachment)
        );
        super::super::install(stage.path(), live.path(), &projection).expect("install");
        assert_eq!(
            fs::read(live.path().join(attachment)).expect("attachment"),
            b"notes"
        );
    }

    #[cfg(windows)]
    #[test]
    fn windows_rejects_alternate_data_streams_before_opening_a_path() {
        let dir = tempfile::tempdir().expect("directory");
        assert!(super::checked_path(dir.path(), "conversations/key/blobs/notes:2026.txt").is_err());
    }

    #[cfg(unix)]
    #[test]
    fn linked_destination_ancestor_cannot_redirect_publication() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let other = tempfile::tempdir().expect("other");
        let projection = fixture(stage.path());
        std::os::unix::fs::symlink(other.path(), live.path().join("memfs")).expect("link");
        let result = super::super::install(stage.path(), live.path(), &projection);
        assert!(matches!(result, Err(ProjectionError::Io(_))));
        assert_eq!(fs::read_dir(other.path()).expect("unchanged").count(), 0);
        assert!(!live.path().join("agents").exists());
    }

    #[cfg(windows)]
    #[test]
    fn read_only_git_objects_use_synced_copies_and_keep_their_permissions() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let projection = fixture(stage.path());
        let object = stage.path().join(REPO).join(OBJECT);
        let original = fs::metadata(&object).expect("metadata").permissions();
        let mut readonly = original.clone();
        readonly.set_readonly(true);
        fs::set_permissions(&object, readonly).expect("read only");
        super::super::install(stage.path(), live.path(), &projection).expect("install");
        let target = live.path().join(REPO).join(OBJECT);
        assert_eq!(fs::read(&target).expect("object"), b"object");
        assert!(
            fs::metadata(&target)
                .expect("metadata")
                .permissions()
                .readonly()
        );
        fs::set_permissions(target, original).expect("allow cleanup");
    }

    #[test]
    fn kept_files_are_flushed_before_success() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let projection = fixture(stage.path());
        // If a matching live file disappears after comparison, its sync must fail.
        let result = super::super::install_preserving(
            stage.path(),
            live.path(),
            &projection,
            |relative, _| Ok(relative == REPO),
        );
        assert!(result.is_err());
    }

    #[cfg(windows)]
    #[test]
    fn preserving_install_copies_readonly_sources() {
        let stage = tempfile::tempdir().expect("stage");
        let live = tempfile::tempdir().expect("live");
        let projection = fixture(stage.path());
        let paths = [
            layout::agent_record_path("agent-one"),
            format!("{REPO}/{OBJECT}"),
        ];
        let writable = fs::metadata(stage.path().join(&paths[0]))
            .expect("record")
            .permissions();
        for path in &paths {
            let file = stage.path().join(path);
            let mut permissions = fs::metadata(&file).expect("metadata").permissions();
            permissions.set_readonly(true);
            fs::set_permissions(file, permissions).expect("readonly");
        }
        super::super::install_preserving(stage.path(), live.path(), &projection, |_, _| Ok(true))
            .expect("install");
        for path in paths {
            let source = stage.path().join(&path);
            let target = live.path().join(&path);
            fs::set_permissions(source, writable.clone()).expect("change source");
            assert!(
                fs::metadata(target)
                    .expect("independent copy")
                    .permissions()
                    .readonly()
            );
        }
    }

    #[cfg(windows)]
    #[test]
    fn readonly_retry_after_each_step_keeps_one_extra_copy() {
        let tmp = tempfile::tempdir().expect("root");
        let file = tmp.path().join("object");
        fs::write(&file, b"old").expect("object");
        let mut permissions = file.metadata().expect("metadata").permissions();
        permissions.set_readonly(true);
        fs::set_permissions(&file, permissions).expect("readonly");
        let journal = super::readonly::Swap::new(&file).expect("journal");
        for _ in 0..3 {
            journal.prepare(&file).expect("prepared");
            journal.recover().expect("before retirement");
            journal.prepare(&file).expect("prepared");
            fs::rename(&file, journal.original()).expect("retire");
            journal.recover().expect("after retirement");
            assert_eq!(fs::read(&file).expect("restored"), b"old");
            assert_eq!(fs::read_dir(tmp.path()).expect("list").count(), 1);
        }
        journal.prepare(&file).expect("prepared");
        fs::rename(&file, journal.original()).expect("retire");
        super::super::copy_exclusive(&journal.original(), &file).expect("new");
        journal.recover().expect("after publication");
        assert_eq!(fs::read(&file).expect("published"), b"old");
        assert_eq!(fs::read_dir(tmp.path()).expect("list").count(), 1);
    }

    #[cfg(windows)]
    #[test]
    fn kept_repository_syncs_readonly_siblings() {
        let tmp = tempfile::tempdir().expect("repository");
        let objects = tmp.path().join(".git/objects/ef");
        fs::create_dir_all(&objects).expect("objects");
        for n in 0_u8..16 {
            let path = objects.join(format!("{n:038x}"));
            fs::write(&path, [n]).expect("write");
            let mut permissions = fs::metadata(&path).expect("metadata").permissions();
            permissions.set_readonly(true);
            fs::set_permissions(path, permissions).expect("readonly");
        }
        super::sync_kept(tmp.path()).expect("sync repository");
        super::sync_kept(tmp.path()).expect("second install");
        assert_eq!(fs::read_dir(&objects).expect("objects").count(), 16);
        for n in 0_u8..16 {
            let path = objects.join(format!("{n:038x}"));
            assert_eq!(fs::read(&path).expect("contents"), [n]);
            assert!(
                fs::metadata(path)
                    .expect("metadata")
                    .permissions()
                    .readonly()
            );
        }
    }

    #[cfg(windows)]
    #[test]
    fn kept_readonly_object_is_synced_without_changing_the_original() {
        let tmp = tempfile::tempdir().expect("directory");
        let path = tmp.path().join("object");
        fs::write(&path, b"immutable").expect("object");
        let original = fs::File::open(&path).expect("original");
        let mut permissions = original.metadata().expect("metadata").permissions();
        permissions.set_readonly(true);
        fs::set_permissions(&path, permissions).expect("readonly");
        super::sync_kept(&path).expect("sync read-only object");
        assert!(
            original
                .metadata()
                .expect("original")
                .permissions()
                .readonly()
        );
        assert!(fs::metadata(&path).expect("copy").permissions().readonly());
        assert_eq!(fs::read(path).expect("bytes"), b"immutable");
    }
}
