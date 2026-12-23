//! Metadata-only detection of changes missed by the watcher.
use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, Metadata};
use std::path::{Path, PathBuf};
use std::time::SystemTime;

use crate::ProjectionError;
use crate::layout::{self, ConversationKey, DirClass, PathClass};

#[derive(PartialEq, Eq)]
struct Stamp {
    len: u64,
    modified: SystemTime,
    #[cfg(unix)]
    inode: u64,
}

type Observation = BTreeMap<String, Stamp>;

/// Detects new, changed and vanished replicated files without opening their content.
/// A rewrite preserving length, mtime and inode is invisible here; full reconciliations
/// still catch it. Metadata merely schedules the normal content check.
///
/// One explicit stat per candidate file: 502 for 251 conversations or 5,000 for 2,500
/// with a record and transcript each, plus attachments and per-agent settings/refs.
/// Directory enumeration and filesystem-dependent file-type lookups are additional.
pub struct MetadataSweep {
    root: PathBuf,
    previous: Observation,
}

impl MetadataSweep {
    /// Starts with no known files.
    #[must_use]
    pub fn new(root: &Path) -> Self {
        Self {
            root: root.to_owned(),
            previous: Observation::new(),
        }
    }

    /// Time between background observations.
    #[must_use]
    pub fn interval_ms(root: &Path) -> u64 {
        #[cfg(feature = "testing")]
        if let Some(interval) = crate::testing::sweep_interval(root) {
            return interval;
        }
        #[cfg(not(feature = "testing"))]
        let _ = root;
        60_000
    }

    /// Returns backend-relative changes since the last successful observation.
    ///
    /// # Errors
    /// An I/O failure other than a missing path leaves the previous observation intact.
    pub fn observe(&mut self, scope: &BTreeSet<String>) -> Result<Vec<String>, ProjectionError> {
        #[cfg(feature = "testing")]
        crate::testing::sweep_hook(&self.root);
        let mut next = Observation::new();
        self.conversations(scope, &mut next)?;
        for agent in scope {
            self.agent(agent, &mut next)?;
        }
        let paths = next
            .iter()
            .filter(|(path, stamp)| self.previous.get(*path) != Some(*stamp))
            .map(|(path, _)| path.clone())
            .chain(
                self.previous
                    .keys()
                    .filter(|path| !next.contains_key(*path))
                    .cloned(),
            )
            .collect();
        self.previous = next;
        Ok(paths)
    }

    fn conversations(
        &self,
        scope: &BTreeSet<String>,
        next: &mut Observation,
    ) -> Result<(), ProjectionError> {
        self.visit(layout::CONVERSATIONS_DIR, |path, is_dir| {
            let Some(key) = path.rsplit('/').next().and_then(layout::conversation_key) else {
                return Ok(());
            };
            if matches!(key, ConversationKey::Default { agent } if !scope.contains(&agent)) {
                return Ok(());
            }
            // Non-default ownership requires reading conversation.json. Leave that to
            // scoped export, including when a changed record brings a conversation into scope.
            if is_dir {
                self.files(&path, next, false)?;
            }
            Ok(())
        })
    }

    fn agent(&self, agent: &str, next: &mut Observation) -> Result<(), ProjectionError> {
        let paths =
            std::iter::once(layout::agent_record_path(agent)).chain(layout::settings_paths(agent));
        for path in paths {
            if layout::classify(&path) == PathClass::Replicated {
                self.stat(path, next)?;
            }
        }
        if let Some(repo) = layout::memfs_repo_of(&self.root, agent) {
            let git = format!("{repo}/.git");
            self.stat(format!("{git}/HEAD"), next)?;
            self.stat(format!("{git}/packed-refs"), next)?;
            self.files(&format!("{git}/refs"), next, true)?;
        }
        Ok(())
    }

    fn files(&self, dir: &str, next: &mut Observation, refs: bool) -> Result<(), ProjectionError> {
        self.visit(dir, |path, is_dir| {
            if is_dir {
                if refs || layout::classify_dir(&path) == DirClass::Descend {
                    self.files(&path, next, refs)?;
                }
            } else if replicated_candidate(&path, refs) {
                self.stat(path, next)?;
            }
            Ok(())
        })
    }

    fn visit(
        &self,
        dir: &str,
        mut entry: impl FnMut(String, bool) -> Result<(), ProjectionError>,
    ) -> Result<(), ProjectionError> {
        let native = layout::to_native(&self.root, dir);
        let io = |error| ProjectionError::io(&native, &error);
        let Some(entries) = missing_ok(fs::read_dir(&native)).map_err(io)? else {
            return Ok(());
        };
        for item in entries {
            let item = item.map_err(io)?;
            let Some(kind) = missing_ok(item.file_type()).map_err(io)? else {
                continue;
            };
            if let Some(name) = item.file_name().to_str() {
                entry(format!("{dir}/{name}"), kind.is_dir())?;
            }
        }
        Ok(())
    }

    fn stat(&self, path: String, next: &mut Observation) -> Result<(), ProjectionError> {
        let native = layout::to_native(&self.root, &path);
        let io = |error| ProjectionError::io(&native, &error);
        let Some(meta) = missing_ok(native.symlink_metadata()).map_err(io)? else {
            return Ok(());
        };
        next.insert(path, stamp(&meta).map_err(io)?);
        Ok(())
    }
}

fn replicated_candidate(path: &str, refs: bool) -> bool {
    match layout::classify(path) {
        PathClass::Replicated => !refs,
        PathClass::MemfsGit { .. } => {
            refs && !Path::new(path)
                .extension()
                .is_some_and(|ext| ext.eq_ignore_ascii_case("lock"))
        }
        _ => false,
    }
}

fn stamp(meta: &Metadata) -> std::io::Result<Stamp> {
    #[cfg(unix)]
    use std::os::unix::fs::MetadataExt as _;
    Ok(Stamp {
        len: meta.len(),
        modified: meta.modified()?,
        #[cfg(unix)]
        inode: meta.ino(),
    })
}

fn missing_ok<T>(result: std::io::Result<T>) -> std::io::Result<Option<T>> {
    match result {
        Ok(value) => Ok(Some(value)),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

#[cfg(all(test, feature = "testing"))]
mod tests {
    use super::*;
    use crate::testing::{count_transcript_opens, write_file};
    use std::sync::atomic::Ordering;

    #[test]
    fn no_transcript_opens_at_either_scale() {
        for count in [100, 1_000] {
            let root = tempfile::tempdir().unwrap();
            let counter = count_transcript_opens(root.path().to_owned());
            for i in 0..count {
                let dir = ConversationKey::Conversation {
                    id: format!("fixture-{i}"),
                }
                .dir_name();
                write_file(
                    root.path(),
                    &format!("conversations/{dir}/messages.jsonl"),
                    b"{}\n",
                )
                .unwrap();
            }
            let mut sweep = MetadataSweep::new(root.path());
            assert_eq!(sweep.observe(&BTreeSet::new()).unwrap().len(), count);
            assert!(sweep.observe(&BTreeSet::new()).unwrap().is_empty());
            assert_eq!(counter.load(Ordering::Relaxed), 0);
        }
    }
}
