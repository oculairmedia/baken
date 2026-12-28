//! Source-only recovery. Never feed these bytes into the log or the installer.
//! Stopping the holder drops its watcher. Later edits are discovered on restart
//! or return, not continuously: a watcher per former agent would watch the same
//! shared backend repeatedly. Windows inherits the host private data-dir ACL;
//! Unix also restricts directories and files to the owner.
mod displaced;
mod memory;
pub(super) use displaced::Displaced;

use super::{
    Actor,
    fenced_projection::{Failure, payload},
    target_projection::checked_path,
};
use crate::node::{Inner, NodeError};
use core_log::{
    AgentLog, Payload,
    hashes::sha256,
    payload::{ManifestEntry, kind},
};
use core_projection::materialize::sync_directory;
use core_projection::{exporter::replicated_paths, layout};
use core_store::{LogId, Store};
use serde_json::json;
use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Instant;

fn root(data: &Path, id: LogId) -> PathBuf {
    data.join("late-writes").join(hex::encode(id.as_bytes()))
}

// A .baken- directory is node-local housekeeping under projection-v1.
const LOCAL_RECOVERY: &str = ".baken-late-writes";

fn local_root(backend: &Path, id: LogId) -> PathBuf {
    backend
        .join(LOCAL_RECOVERY)
        .join(hex::encode(id.as_bytes()))
}

pub(crate) fn folders(data: &Path, backend: &Path, id: LogId) -> Vec<String> {
    let mut dirs: Vec<_> = [root(data, id), local_root(backend, id)]
        .into_iter()
        .flat_map(fs::read_dir)
        .flatten()
        .flatten()
        .filter(|entry| {
            (entry.file_name().to_string_lossy().starts_with("epoch-")
                || entry
                    .file_name()
                    .to_string_lossy()
                    .starts_with("displaced-"))
                && entry.path().join("manifest.json").is_file()
        })
        .map(|entry| core_projection::native::display(&entry.path()))
        .collect();
    dirs.sort();
    dirs
}

// The placement may already point at a remote open. Only the last local
// segment describes this backend, never a later remote holder's checkpoint.
struct Snapshot {
    epoch: u64,
    manifest: Vec<ManifestEntry>,
    memory: memory::Repositories,
    batches: Vec<core_store::EntryHash>,
}

impl Snapshot {
    fn empty() -> Self {
        Self {
            epoch: 0,
            manifest: Vec::new(),
            memory: memory::Repositories::default(),
            batches: Vec::new(),
        }
    }
}

fn sealed<S: Store + 'static>(
    inner: &Inner<S>,
    id: LogId,
    pending: bool,
) -> Result<Option<Snapshot>, Failure> {
    let judge = inner.judge();
    let log = AgentLog::new(id, &judge);
    inner.store.read(|txn| {
        let line = log.canonical_line(txn)?;
        // The pending local open has not installed its projection yet.
        let Some(last) = line
            .iter()
            .rev()
            .filter(|e| e.epoch.claimant == inner.id)
            .nth(usize::from(pending))
        else {
            return Ok(None);
        };
        if last.kind != kind::EPOCH_SEAL {
            return Ok(None);
        }
        let Some(Payload::EpochSeal(seal)) = payload(txn, last)? else {
            return Err(Failure::Invalid);
        };
        if seal.next_epoch.is_none() {
            return Ok(None);
        }
        let entry = line
            .iter()
            .find(|e| e.entry_hash == seal.checkpoint.hash)
            .ok_or(Failure::Invalid)?;
        let Some(Payload::Checkpoint(checkpoint)) = payload(txn, entry)? else {
            return Err(Failure::Invalid);
        };
        let mut memory = memory::Repositories::default();
        let mut batches = Vec::new();
        for item in line.iter().take_while(|e| e.seq < entry.seq) {
            match item.kind {
                kind::GIT_OBJECTS => batches.push(item.entry_hash),
                kind::GIT_REF => memory.record(payload(txn, item)?.ok_or(Failure::Invalid)?),
                _ => {}
            }
        }
        memory.set_refs(checkpoint.refs);
        Ok(Some(Snapshot {
            epoch: last.epoch.n,
            manifest: checkpoint.manifest,
            memory,
            batches,
        }))
    })
}

impl<S: Store + 'static> Actor<S> {
    pub(super) async fn keep_late_writes(&mut self) -> Result<(), NodeError> {
        let started = Instant::now();
        let node = self.inner.id.to_hex();
        let agent = self.agent.as_ref().map(|id| id.as_str().to_owned());
        let objects = Arc::new(AtomicUsize::new(0));
        eprintln!(
            "{}",
            json!({"event":"late_write_scan_start", "node":node, "agent_id":agent})
        );
        let failed = self.scan_late(Arc::clone(&objects)).await.is_err();
        eprintln!(
            "{}",
            json!({
                "event":"late_write_scan_end", "node":node, "agent_id":agent,
                "elapsed_ms":started.elapsed().as_millis(), "failed":failed,
                "history_objects":objects.load(Ordering::Relaxed),
            })
        );
        self.inner.replication.set_late_failure(self.log_id, failed);
        self.late_retry_ms = failed.then(|| self.now().saturating_add(self.late_delay_ms));
        self.late_delay_ms = if failed {
            (self.late_delay_ms * 2).min(300_000)
        } else {
            5_000
        };
        if failed {
            eprintln!(
                "{}",
                json!({
                    "event": "late_write_scan_failed",
                    "agent_id": self.agent.as_ref().map(core_proto::AgentId::as_str),
                })
            );
            return Err(NodeError::Refused(
                "late-write recovery failed; check local storage and retry".into(),
            ));
        }
        Ok(())
    }

    async fn scan_late(&mut self, objects: Arc<AtomicUsize>) -> Result<(), NodeError> {
        let id = self.log_id;
        let Some(record) = self.inner.record(id)? else {
            return Ok(());
        };
        let mut scope: BTreeSet<_> = self
            .subagents
            .iter()
            .map(|a| a.as_str().to_owned())
            .collect();
        scope.insert(record.agent_id.as_str().to_owned());
        let inner = Arc::clone(&self.inner);
        self.inner
            .backend_jobs
            .spawn(move || {
                let pending = super::install_intent::pending(inner.store.as_ref(), id)?;
                // Once the open is pending, missing or canonical paths may be
                // our own partial publication. The installer compares each live
                // destination against both baselines and retains the original.
                if pending {
                    return Ok(());
                }
                let Some(snapshot) =
                    sealed(&inner, id, false).map_err(|e| NodeError::Refused(e.to_string()))?
                else {
                    return Ok(());
                };
                scope.extend(
                    snapshot
                        .manifest
                        .iter()
                        .filter_map(|m| layout::agent_of_record(&m.path)),
                );
                let dir = root(&inner.config.data_dir, id);
                let epoch = snapshot.epoch;
                let saved = capture(&inner, (id, &dir, &scope), snapshot, &objects)
                    .map_err(|e| NodeError::Refused(e.to_string()))?;
                #[cfg(feature = "testing")]
                inner.late_counts[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                if let Some((folder, count)) = saved {
                    let event = json!({
                        "event": "late_write_saved",
                        "agent_id": record.agent_id.as_str(),
                        "epoch": epoch,
                        "files": count,
                        "folder": core_projection::native::display(&folder),
                    });
                    eprintln!("{event}");
                }
                Ok(())
            })?
            .await
            .map_err(|_| NodeError::Stopped)?
    }
}

fn stable_read(bytes: Vec<u8>, again: impl FnOnce() -> io::Result<Vec<u8>>) -> io::Result<Vec<u8>> {
    if bytes != again()? {
        return Err(io::Error::other("unstable late write"));
    }
    Ok(bytes)
}

fn save(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut opts = fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut file = opts.open(path)?;
    file.write_all(bytes)?;
    file.sync_all()
}

fn staging(dir: &Path) -> io::Result<tempfile::TempDir> {
    let mut builder = fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.create(dir)?;
    tempfile::tempdir_in(core_projection::native::directory(dir)?)
}

fn capture<S: Store + 'static>(
    inner: &Inner<S>,
    destination: (LogId, &Path, &BTreeSet<String>),
    snapshot: Snapshot,
    history_objects: &AtomicUsize,
) -> io::Result<Option<(PathBuf, usize)>> {
    let (id, dir, scope) = destination;
    let backend = &inner.config.backend_dir;
    let epoch = snapshot.epoch;
    let mut expected: BTreeMap<_, _> = snapshot
        .manifest
        .into_iter()
        .map(|m| (m.path, m.sha256))
        .collect();
    let mut live: BTreeSet<_> = replicated_paths(backend, scope)?.into_iter().collect();
    let mut changes = BTreeMap::new();
    let mut objects = BTreeMap::new();
    snapshot.memory.compare(
        &memory::History {
            inner,
            batches: snapshot.batches,
            loaded: history_objects,
        },
        scope,
        memory::Comparison {
            expected: &mut expected,
            live: &mut live,
            changes: &mut changes,
            bodies: &mut objects,
        },
    )?;
    let mut paths = live.clone();
    paths.extend(expected.keys().cloned());
    let mut stage = stage_memory_changes(dir, &changes, objects)?;
    // Same-sized writes can preserve mtimes. Hash every live file, reread only changes.
    for path in paths {
        let old = expected.get(&path).map(hex::encode);
        let content = read_present(backend, &path)?;
        let hash = content.as_ref().map(|bytes| hex::encode(sha256(bytes)));
        if hash == old {
            continue;
        }
        if stage.is_none() {
            stage = Some(staging(dir)?);
        }
        if let (Some(tmp), Some(bytes), Some(name)) = (&stage, content, &hash) {
            stage_stable_file(backend, &path, (tmp.path(), name), bytes)?;
        }
        changes.insert(path, json!({"sealed_sha256":old,"sha256":hash}));
    }
    publish_capture((dir, epoch), stage, &changes, || {
        inner.replication.touch(id);
    })
}

fn stage_stable_file(
    backend: &Path,
    path: &str,
    destination: (&Path, &str),
    bytes: Vec<u8>,
) -> io::Result<()> {
    let (stage, name) = destination;
    let native = checked_path(backend, path).map_err(io::Error::other)?;
    let bytes = stable_read(bytes, || fs::read(native))?;
    let dest = stage.join(name);
    if !dest.try_exists()? {
        save(&dest, &bytes)?;
    }
    Ok(())
}

fn stage_memory_changes(
    dir: &Path,
    changes: &BTreeMap<String, serde_json::Value>,
    objects: BTreeMap<String, Vec<u8>>,
) -> io::Result<Option<tempfile::TempDir>> {
    if changes.is_empty() {
        return Ok(None);
    }
    let tmp = staging(dir)?;
    for (hash, body) in objects {
        save(&tmp.path().join(hash), &body)?;
    }
    Ok(Some(tmp))
}

// Walk membership can change independently of a sealed file's existence.
fn read_present(backend: &Path, path: &str) -> io::Result<Option<Vec<u8>>> {
    let native = checked_path(backend, path).map_err(io::Error::other)?;
    match fs::read(native) {
        Ok(bytes) => Ok(Some(bytes)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn publish_visible(
    from: &Path,
    to: &Path,
    notify: impl FnOnce(),
    sync: impl FnOnce(&Path) -> io::Result<()>,
) -> io::Result<()> {
    fs::rename(from, to)?;
    notify();
    sync(to.parent().ok_or(io::ErrorKind::InvalidInput)?)
}

fn publish_capture(
    destination: (&Path, u64),
    stage: Option<tempfile::TempDir>,
    changes: &BTreeMap<String, serde_json::Value>,
    notify: impl FnOnce(),
) -> io::Result<Option<(PathBuf, usize)>> {
    let (dir, epoch) = destination;
    let Some(tmp) = stage else { return Ok(None) };
    let bytes = serde_json::to_vec(changes)?;
    let folder = dir.join(format!("epoch-{epoch}-{}", hex::encode(sha256(&bytes))));
    if folder.join("manifest.json").try_exists()? {
        sync_directory(dir)?;
        return Ok(None);
    }
    save(&tmp.path().join("manifest.json"), &bytes)?;
    sync_directory(tmp.path())?;
    publish_visible(tmp.path(), &folder, notify, sync_directory)?;
    Ok(Some((folder, changes.len())))
}

#[cfg(test)]
mod tests {
    #[test]
    fn torn_read_requires_retry() {
        assert!(super::stable_read(b"partial".to_vec(), || Ok(b"complete".to_vec())).is_err());
    }

    #[test]
    fn sealed_path_omitted_by_owner_walk_still_has_bytes() {
        let temp = tempfile::tempdir().expect("backend");
        let path = "conversations/changed-owner/conversation.json";
        core_projection::testing::write_file(temp.path(), path, b"changed").expect("record");
        assert_eq!(
            super::read_present(temp.path(), path).expect("read"),
            Some(b"changed".to_vec())
        );
    }

    #[test]
    fn visible_capture_notifies_before_failed_parent_sync() {
        let tmp = tempfile::tempdir().expect("archive");
        let staged = super::staging(tmp.path()).expect("staging");
        let dest = tmp.path().join("snapshot");
        let mut notified = false;
        let result = super::publish_visible(
            staged.path(),
            &dest,
            || notified = dest.is_dir(),
            |_| Err(std::io::ErrorKind::PermissionDenied.into()),
        );
        assert!(result.is_err());
        assert!(notified);
    }
}
