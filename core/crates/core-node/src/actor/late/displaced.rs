//! A recovery directory is durable before a destination is vacated. Never arm a
//! TempDir destructor over user data: even interrupted installs leave it visible.
use super::{Snapshot, root, save, sealed, staging, sync_directory};
use crate::node::{Inner, NodeError};
use core_log::Payload;
use core_projection::layout;
use core_store::{LogId, Store};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs, io,
    path::{Path, PathBuf},
};

type Objects = BTreeMap<String, BTreeSet<Vec<u8>>>;

pub(in crate::actor) struct Displaced {
    snapshot: Option<Snapshot>,
    canonical: Snapshot,
    known: Objects,
    folder: PathBuf,
}

impl Displaced {
    pub(in crate::actor) fn new<S: Store + 'static>(
        inner: &Inner<S>,
        opening: (LogId, &str),
        materialized: &core_projection::Materialized,
        line: &[(core_log::Pos, Payload)],
    ) -> Result<Self, NodeError> {
        let (id, open) = opening;
        let snapshot = sealed(inner, id, true).map_err(|e| NodeError::Refused(e.to_string()))?;
        let mut canonical = Snapshot::empty();
        canonical.manifest.clone_from(&materialized.manifest);
        let mut known = Objects::new();
        for (_, payload) in line {
            match payload {
                Payload::GitRef { .. } => canonical.memory.record(payload.clone()),
                Payload::GitObjects { repo, objects, .. } => known
                    .entry(repo.clone())
                    .or_default()
                    .extend(objects.iter().map(|o| o.oid.clone())),
                _ => {}
            }
        }
        canonical.memory.set_refs(materialized.refs.clone());
        for repo in &materialized.repos {
            known.entry(repo.clone()).or_default();
        }
        Ok(Self::for_open(
            root(&inner.config.data_dir, id).join(format!("displaced-{open}")),
            snapshot,
            canonical,
            known,
        ))
    }

    fn for_open(
        folder: PathBuf,
        snapshot: Option<Snapshot>,
        canonical: Snapshot,
        known: Objects,
    ) -> Self {
        Self {
            snapshot,
            canonical,
            known,
            folder,
        }
    }

    fn prepare(&self) -> io::Result<()> {
        if self.folder.try_exists()? {
            if !self.folder.symlink_metadata()?.is_dir()
                || !self.folder.join("manifest.json").is_file()
            {
                return Err(io::Error::other("invalid displacement folder"));
            }
            return Ok(());
        }
        let root = self.folder.parent().ok_or(io::ErrorKind::InvalidInput)?;
        let tmp = staging(root)?;
        save(&tmp.path().join("manifest.json"), br#"{"displaced":true}"#)?;
        sync_directory(tmp.path())?;
        fs::rename(tmp.path(), &self.folder)?;
        sync_directory(root)
    }

    fn matches(&self, state: &Snapshot, relative: &str, path: &Path) -> bool {
        if let Some(objects) = self.known.get(relative) {
            return state
                .memory
                .matches_displaced(relative, path, objects)
                .unwrap_or(false);
        }
        state
            .manifest
            .iter()
            .find(|m| m.path == relative)
            .is_some_and(|m| {
                fs::read(path).is_ok_and(|bytes| core_log::hashes::sha256(&bytes) == m.sha256)
            })
    }

    pub(in crate::actor) fn retire(&self, relative: &str, live: &Path) -> io::Result<bool> {
        self.retire_with(relative, live, |from, to| fs::rename(from, to))
    }

    fn retire_with(
        &self,
        relative: &str,
        live: &Path,
        rename: impl FnOnce(&Path, &Path) -> io::Result<()>,
    ) -> io::Result<bool> {
        if !live.try_exists()? {
            return Ok(true);
        }
        if self.matches(&self.canonical, relative, live) {
            return Ok(false);
        }
        self.prepare()?;
        let result = self.move_version(relative, live, rename);
        if result.is_err() {
            let _ = self.prune_empty();
        }
        result.map(|()| true)
    }

    fn version(&self, n: usize) -> PathBuf {
        if n == 0 {
            self.folder.clone()
        } else {
            self.folder.join("versions").join(n.to_string())
        }
    }

    fn move_version(
        &self,
        relative: &str,
        live: &Path,
        rename: impl FnOnce(&Path, &Path) -> io::Result<()>,
    ) -> io::Result<()> {
        let mut n = 0;
        let dest = loop {
            let dest = layout::to_native(&self.version(n), relative);
            if !dest.try_exists()? {
                break dest;
            }
            n += 1;
        };
        let parent = dest.parent().ok_or(io::ErrorKind::InvalidInput)?;
        fs::create_dir_all(parent)?;
        rename(live, &dest)?;
        for ancestor in parent
            .ancestors()
            .take_while(|dir| dir.starts_with(&self.folder))
        {
            sync_directory(ancestor)?;
        }
        sync_directory(live.parent().ok_or(io::ErrorKind::InvalidInput)?)
    }

    fn prune_empty(&self) -> io::Result<bool> {
        if !self.folder.try_exists()? {
            return Ok(true);
        }
        if !empty_except_marker(&self.folder, &self.folder)? {
            return Ok(false);
        }
        fs::remove_dir_all(&self.folder)?;
        sync_directory(self.folder.parent().ok_or(io::ErrorKind::InvalidInput)?)?;
        Ok(true)
    }

    // Run after verification but before retiring the durable intent. A crash before
    // cleanup replays this comparison; after cleanup publication is already complete.
    pub(in crate::actor) fn finish(&self) -> io::Result<()> {
        if !self.folder.try_exists()? {
            return Ok(());
        }
        for version in self.versions()? {
            self.remove_matching_versions(&version)?;
        }
        if self.prune_empty()? {
            return Ok(());
        }
        self.merge_into_epoch_report()
    }

    fn versions(&self) -> io::Result<Vec<PathBuf>> {
        let mut versions = vec![self.folder.clone()];
        let more = self.folder.join("versions");
        if more.try_exists()? {
            for item in fs::read_dir(more)? {
                let item = item?;
                if item.file_type()?.is_dir() {
                    versions.push(item.path());
                }
            }
        }
        Ok(versions)
    }

    fn remove_matching_versions(&self, version: &Path) -> io::Result<()> {
        for relative in self
            .canonical
            .manifest
            .iter()
            .map(|m| &m.path)
            .chain(self.known.keys())
        {
            let path = layout::to_native(version, relative);
            self.remove_matching_version(relative, &path)?;
        }
        Ok(())
    }

    fn remove_matching_version(&self, relative: &str, path: &Path) -> io::Result<()> {
        if !path.try_exists()? {
            return Ok(());
        }
        if !self.matches_saved_state(relative, path) {
            return Ok(());
        }
        if path.is_dir() {
            fs::remove_dir_all(path)
        } else {
            fs::remove_file(path)
        }
    }

    fn matches_saved_state(&self, relative: &str, path: &Path) -> bool {
        self.matches(&self.canonical, relative, path)
            || self
                .snapshot
                .as_ref()
                .is_some_and(|old| self.matches(old, relative, path))
    }

    fn merge_into_epoch_report(&self) -> io::Result<()> {
        let Some(snapshot) = &self.snapshot else {
            return Ok(());
        };
        let root = self.folder.parent().ok_or(io::ErrorKind::InvalidInput)?;
        let prefix = format!("epoch-{}-", snapshot.epoch);
        let report = fs::read_dir(root)?.flatten().find(|e| {
            e.file_name().to_string_lossy().starts_with(&prefix)
                && e.path().join("manifest.json").is_file()
        });
        let Some(report) = report else { return Ok(()) };
        let Some(name) = self.folder.file_name() else {
            return Ok(());
        };
        if fs::rename(&self.folder, report.path().join(name)).is_err() {
            return Ok(());
        }
        sync_directory(&report.path())?;
        sync_directory(root)
    }
}

fn empty_except_marker(root: &Path, dir: &Path) -> io::Result<bool> {
    for item in fs::read_dir(dir)? {
        let item = item?;
        if root == dir && item.file_name() == "manifest.json" {
            continue;
        }
        if !item.file_type()?.is_dir() || item.file_name() == ".git" {
            return Ok(false);
        }
        if !empty_except_marker(root, &item.path())? {
            return Ok(false);
        }
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn attempt(root: &Path) -> Displaced {
        let mut canonical = Snapshot::empty();
        canonical.manifest.push(core_log::payload::ManifestEntry {
            path: "agents/a.json".to_owned(),
            sha256: core_log::hashes::sha256(b"new"),
            len: 3,
        });
        Displaced::for_open(
            root.join("displaced-open"),
            None,
            canonical,
            BTreeMap::new(),
        )
    }

    #[test]
    fn three_failed_renames_do_not_publish_empty_folders() {
        let temp = tempfile::tempdir().expect("temp");
        let live = temp.path().join("live");
        let root = temp.path().join("archive");
        fs::write(&live, b"late").expect("write");
        for _ in 0..3 {
            let state = attempt(&root);
            assert!(
                state
                    .retire_with("agents/a.json", &live, |_, _| Err(
                        io::ErrorKind::PermissionDenied.into()
                    ))
                    .is_err()
            );
            assert!(!state.folder.exists());
        }
        let state = attempt(&root);
        state.retire("agents/a.json", &live).expect("retire");
        state.finish().expect("finish");
        assert_eq!(
            fs::read(state.folder.join("agents/a.json")).expect("saved"),
            b"late"
        );
        assert_eq!(fs::read_dir(root).expect("archive").count(), 1);
    }

    #[test]
    fn interrupted_retirement_preserves_both_generations() {
        let temp = tempfile::tempdir().expect("temp");
        let root = temp.path().join("archive");
        let live = temp.path().join("live");
        for body in ["after scan", "after retry"] {
            fs::write(&live, body).expect("writer");
            attempt(&root)
                .retire("agents/a.json", &live)
                .expect("retire");
        }
        let state = attempt(&root);
        state.finish().expect("restart");
        assert_eq!(
            fs::read_to_string(state.folder.join("agents/a.json")).expect("first"),
            "after scan"
        );
        assert_eq!(
            fs::read_to_string(state.folder.join("versions/1/agents/a.json")).expect("second"),
            "after retry"
        );
    }

    #[test]
    fn restart_after_each_step_skips_published_files_and_prunes_clean_displacement() {
        let temp = tempfile::tempdir().expect("temp");
        let root = temp.path().join("archive");
        let live = temp.path().join("live");
        let path = "agents/a.json";
        let restart = || {
            let mut state = attempt(&root);
            let mut old = Snapshot::empty();
            old.manifest.push(core_log::payload::ManifestEntry {
                path: path.into(),
                sha256: core_log::hashes::sha256(b"old"),
                len: 3,
            });
            state.snapshot = Some(old);
            state
        };
        fs::write(&live, b"old").expect("old");
        restart().prepare().expect("folder");
        assert!(restart().retire(path, &live).expect("retire"));
        assert!(restart().retire(path, &live).expect("missing"));
        fs::write(&live, b"new").expect("publication");
        assert!(!restart().retire(path, &live).expect("skip"));
        restart().finish().expect("finish");
        assert!(!restart().folder.exists());
        assert!(!attempt(&root).retire(path, &live).expect("first arrival"));
        assert!(!attempt(&root).folder.exists());
    }
}
