//! A recovery directory is durable before a destination is vacated. Never arm a
//! TempDir destructor over user data: even interrupted installs leave it visible.
use super::{Snapshot, root, save, sealed, staging, sync_directory};
use crate::node::{Inner, NodeError};
use core_log::Payload;
use core_projection::layout;
use core_store::{LogId, Store};
use std::{
    collections::BTreeSet,
    fs, io,
    path::{Path, PathBuf},
};

pub(in crate::actor) struct Displaced {
    root: PathBuf,
    snapshot: Option<Snapshot>,
    folder: Option<PathBuf>,
    paths: Vec<String>,
}

impl Displaced {
    pub(in crate::actor) fn new<S: Store + 'static>(
        inner: &Inner<S>,
        id: LogId,
    ) -> Result<Self, NodeError> {
        let snapshot = sealed(inner, id, true).map_err(|e| NodeError::Refused(e.to_string()))?;
        Ok(Self {
            root: root(&inner.config.data_dir, id),
            snapshot,
            folder: None,
            paths: Vec::new(),
        })
    }

    pub(in crate::actor) fn retire(&mut self, relative: &str, live: &Path) -> io::Result<()> {
        if !live.try_exists()? {
            return Ok(());
        }
        if self.folder.is_none() {
            let tmp = staging(&self.root)?;
            let name = tmp
                .path()
                .file_name()
                .ok_or(io::ErrorKind::InvalidInput)?
                .to_string_lossy();
            let folder = self.root.join(format!("displaced-{name}"));
            save(&tmp.path().join("manifest.json"), br#"{"displaced":true}"#)?;
            sync_directory(tmp.path())?;
            fs::rename(tmp.path(), &folder)?;
            sync_directory(&self.root)?;
            self.folder = Some(folder);
        }
        let folder = self.folder.as_ref().ok_or(io::ErrorKind::InvalidInput)?;
        let dest = layout::to_native(folder, relative);
        let parent = dest.parent().ok_or(io::ErrorKind::InvalidInput)?;
        fs::create_dir_all(parent)?;
        fs::rename(live, &dest)?;
        self.paths.push(relative.to_owned());
        for ancestor in parent.ancestors().take_while(|dir| dir.starts_with(folder)) {
            sync_directory(ancestor)?;
        }
        sync_directory(live.parent().ok_or(io::ErrorKind::InvalidInput)?)
    }

    // Never discard uncertain bytes. Clean up only after the store committed the open.
    pub(in crate::actor) fn finish(self, line: &[(core_log::Pos, Payload)]) {
        let Some(folder) = self.folder.as_ref() else {
            return;
        };
        let Some(snapshot) = self.snapshot.as_ref() else {
            return;
        };
        let mut changed = false;
        for relative in &self.paths {
            let path = layout::to_native(folder, relative);
            let clean = if path.is_dir() {
                let mut known = BTreeSet::new();
                for (_, payload) in line {
                    if let Payload::GitObjects { repo, objects, .. } = payload
                        && repo == relative
                    {
                        known.extend(objects.iter().map(|o| o.oid.clone()));
                    }
                }
                snapshot
                    .memory
                    .matches_displaced(relative, &path, &known)
                    .unwrap_or(false)
            } else {
                fs::read(&path).is_ok_and(|bytes| {
                    snapshot.manifest.iter().any(|m| {
                        m.path == *relative && m.sha256 == core_log::hashes::sha256(&bytes)
                    })
                })
            };
            changed |= !clean;
        }
        if !changed {
            let _ = fs::remove_dir_all(folder);
            return;
        }
        // Group full originals with their content-addressed recovery report, if any.
        let prefix = format!("epoch-{}-", snapshot.epoch);
        if let Some(report) = fs::read_dir(&self.root)
            .into_iter()
            .flatten()
            .flatten()
            .find(|e| {
                e.file_name().to_string_lossy().starts_with(&prefix)
                    && e.path().join("manifest.json").is_file()
            })
            && let Some(name) = folder.file_name()
            && fs::rename(folder, report.path().join(name)).is_ok()
        {
            let _ = sync_directory(&report.path());
            let _ = sync_directory(&self.root);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn interrupted_retirement_preserves_both_generations() {
        let tmp = tempfile::tempdir().expect("root");
        let root = tmp.path().join("late-writes");
        let live = tmp.path().join("record");
        let mut copies = Vec::new();
        for body in ["after scan", "after retry"] {
            fs::write(&live, body).expect("writer");
            let mut retired = Displaced {
                root: root.clone(),
                snapshot: None,
                folder: None,
                paths: Vec::new(),
            };
            retired.retire("agents/a.json", &live).expect("retire");
            copies.push(
                retired
                    .folder
                    .expect("durable folder")
                    .join("agents/a.json"),
            );
        }
        assert_eq!(fs::read_to_string(&copies[0]).expect("first"), "after scan");
        assert_eq!(
            fs::read_to_string(&copies[1]).expect("second"),
            "after retry"
        );
    }
}
