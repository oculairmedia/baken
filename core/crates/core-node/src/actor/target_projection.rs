use std::io::Read;
use std::path::{Path, PathBuf};

use core_log::payload::{ManifestEntry, Payload, Reason, RefEntry};
use core_log::{AgentLog, Pos};
use core_placement::pipeline::PrepareRefusal;
use core_projection::materialize::{conflicts, install};
use core_projection::{
    GitBackend, Gitoxide, Head, Materialized, Materializer, Mismatch, NodeGitConfig,
    ProjectionError, layout,
};
use core_store::{LogId, Store};
use sha2::{Digest, Sha256};

use super::install_intent::PendingInstall;
use crate::backend_lease::BackendJobs;
use crate::node::{Inner, NodeError};

/// A checkpoint projection and the mismatch, if its on-disk contents differ.
pub(super) struct CheckedStage {
    pub(super) materialized: Materialized,
    pub(super) mismatch: Option<Mismatch>,
    pub(super) refusal: Option<PrepareRefusal>,
}

pub(super) fn stage_checkpoint<S: Store + 'static>(
    inner: &Inner<S>,
    log_id: LogId,
    staging: &Path,
    checkpoint: Pos,
) -> Result<Option<CheckedStage>, NodeError> {
    let line = inner.canonical(log_id, Some(checkpoint.seq))?;
    let Some((pos, Payload::Checkpoint(expected))) = line.last() else {
        return Ok(None);
    };
    if *pos != checkpoint {
        return Ok(None);
    }
    clear_staging(staging)?;
    let materialized = materialize_line(&line, staging, inner.hooks_dir()?)?;
    let mismatch = materialized.verify(expected).err();
    // A blocked file cannot appear in the folded manifest. Recheck the separate findings
    // carried by the quiesce checkpoint and the target's current ownership before verification.
    let refusal = if expected.h1_violations.is_empty() {
        check_destinations(&inner.config.backend_dir, &materialized)?;
        let paths = conflicts(
            &inner.config.backend_dir,
            materialized
                .manifest
                .iter()
                .map(|entry| entry.path.as_str()),
        )?;
        (!paths.is_empty()).then_some(PrepareRefusal::PathConflicts(paths))
    } else {
        Some(PrepareRefusal::H1Violations(expected.h1_violations.clone()))
    };
    Ok(Some(CheckedStage {
        materialized,
        mismatch,
        refusal,
    }))
}

/// Reuse a verified move stage while the target is live. A restart or failover always
/// rebuilds from the complete canonical payloads for the still-pending open.
pub(super) fn install_pending<S: Store + 'static>(
    inner: &Inner<S>,
    log_id: LogId,
    staging: &Path,
    prepared: Option<Materialized>,
) -> Result<bool, NodeError> {
    let Some(intent) = PendingInstall::read(inner, log_id)? else {
        return Ok(false);
    };
    let materialized = prepare_install(&intent.line, staging, prepared, || inner.hooks_dir())?;
    verify_move(&intent.line, &materialized)?;
    let backend = &inner.config.backend_dir;
    let judge = inner.judge();
    let log = AgentLog::new(log_id, &judge);
    intent.finish(inner.store.as_ref(), &log, &inner.id, || {
        check_destinations(backend, &materialized)?;
        install(staging, backend, &materialized)?;
        verify_files(backend, &materialized)?;
        Ok(())
    })?;
    // A busy staging directory must not replay a completed installation.
    // The next materialization clears any leftover stage before use.
    let _ = clear_staging(staging);
    Ok(true)
}

fn prepare_install(
    line: &[(Pos, Payload)],
    staging: &Path,
    prepared: Option<Materialized>,
    hooks_dir: impl FnOnce() -> Result<PathBuf, NodeError>,
) -> Result<Materialized, NodeError> {
    // Rebuild changed files and all Git worktrees from signed data. Local
    // edits in a worktree can leave HEAD and every ref unchanged.
    if let Some(checked) = prepared
        && checked.repos.is_empty()
        && verify_files(staging, &checked).is_ok()
    {
        return Ok(checked);
    }
    clear_staging(staging)?;
    Ok(materialize_line(line, staging, hooks_dir()?)?)
}

fn verify_move(line: &[(Pos, Payload)], materialized: &Materialized) -> Result<(), NodeError> {
    if matches!(line.last(), Some((_, Payload::EpochOpen(open))) if open.reason == Reason::Failover)
    {
        // A failover can include new data after the last checkpoint.
        return Ok(());
    }
    // The checked stage represents exactly the verified prefix. Even a pruned
    // entry between that checkpoint and the seal would make reuse unsound.
    let [
        ..,
        (verified, Payload::Checkpoint(checkpoint)),
        (sealed, Payload::EpochSeal(seal)),
        (opened, Payload::EpochOpen(_)),
    ] = line
    else {
        return Err(NodeError::Refused("sealed checkpoint missing".into()));
    };
    let contiguous = verified.seq.checked_add(1) == Some(sealed.seq)
        && sealed.seq.checked_add(1) == Some(opened.seq);
    if *verified != seal.checkpoint || !contiguous {
        return Err(NodeError::Refused("stale sealed checkpoint".into()));
    }
    materialized
        .verify(checkpoint)
        .map_err(|_| NodeError::Refused("sealed checkpoint mismatch".into()))
}

fn reject_link(path: &Path) -> Result<(), ProjectionError> {
    match path.symlink_metadata() {
        Ok(metadata) if metadata.is_symlink() => {
            Err(ProjectionError::Io("linked install path".into()))
        }
        Ok(_) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(ProjectionError::Io(error.to_string())),
    }
}

fn checked_path(root: &Path, relative: &str) -> Result<PathBuf, ProjectionError> {
    if !core_log::allowlist::is_well_formed(relative) || (cfg!(windows) && relative.contains(':')) {
        return Err(ProjectionError::Io("invalid install path".into()));
    }
    let mut path = root.to_owned();
    reject_link(root)?;
    for component in relative.split('/') {
        path.push(component);
        reject_link(&path)?;
    }
    Ok(path)
}

fn check_destinations(root: &Path, expected: &Materialized) -> Result<(), ProjectionError> {
    for entry in &expected.manifest {
        checked_path(root, &entry.path)?;
        if let Some(dir) = layout::conversation_dir(&entry.path) {
            checked_path(root, &format!("conversations/{dir}/conversation.json"))?;
        }
    }
    for repo in &expected.repos {
        checked_path(root, &format!("{repo}/.git"))?;
    }
    Ok(())
}

fn matches_file(path: &Path, entry: &ManifestEntry) -> std::io::Result<bool> {
    let metadata = path.symlink_metadata()?;
    if !metadata.is_file() || metadata.len() != entry.len {
        return Ok(false);
    }
    let mut file = std::fs::File::open(path)?.take(entry.len.saturating_add(1));
    let mut digest = Sha256::new();
    let mut buffer = [0; 8 * 1024];
    loop {
        let count = file.read(&mut buffer)?;
        if count == 0 {
            let actual: [u8; 32] = digest.finalize().into();
            return Ok(actual == entry.sha256);
        }
        digest.update(&buffer[..count]);
    }
}

/// Read back only this installation's paths and repositories. The backend may also
/// contain unrelated agents and private node-local files.
fn verify_files(root: &Path, expected: &Materialized) -> Result<(), ProjectionError> {
    for entry in &expected.manifest {
        let path = checked_path(root, &entry.path)?;
        if !matches_file(&path, entry).map_err(|error| ProjectionError::Io(error.to_string()))? {
            return Err(ProjectionError::Io("installed file mismatch".into()));
        }
    }
    verify_repositories(root, expected)
}

fn verify_repositories(root: &Path, expected: &Materialized) -> Result<(), ProjectionError> {
    let mut refs = Vec::new();
    for repo in &expected.repos {
        let dir = checked_path(root, repo)?;
        reject_link(&dir.join(".git"))?;
        let mut disk = Gitoxide.refs(&dir)?;
        if let Some(Head::Detached(oid)) = disk.head {
            disk.refs.push(("HEAD".into(), oid));
        }
        refs.extend(disk.refs.into_iter().map(|(name, oid)| RefEntry {
            repo: repo.clone(),
            name,
            oid,
        }));
    }
    refs.sort();
    if refs != expected.refs {
        return Err(ProjectionError::Io("installed refs mismatch".into()));
    }
    Ok(())
}

pub(super) async fn discard_stage(jobs: &BackendJobs, staging: PathBuf) {
    if let Ok(job) = jobs.spawn(move || remove_staging_dir(&staging)) {
        let _ = job.await;
    }
}

fn remove_staging_dir(staging: &Path) -> std::io::Result<()> {
    std::fs::remove_dir_all(staging)
}

/// Creates `dir` and its parents; blocking, so call it from a backend job.
pub(super) fn ensure_dir(dir: &Path) -> std::io::Result<()> {
    std::fs::create_dir_all(dir)
}

fn clear_staging(staging: &Path) -> Result<(), NodeError> {
    if let Some(parent) = staging.parent() {
        reject_link(parent)?;
    }
    reject_link(staging)?;
    if staging.exists() {
        std::fs::remove_dir_all(staging).map_err(|error| NodeError::Refused(error.to_string()))?;
    }
    Ok(())
}

fn materialize_line(
    line: &[(Pos, Payload)],
    staging: &Path,
    hooks_dir: PathBuf,
) -> Result<Materialized, ProjectionError> {
    // Windows drive prefixes and alternate streams must be rejected before
    // even the staging write. A colon is an ordinary filename byte on Unix.
    #[cfg(windows)]
    for (_, payload) in line {
        let relative = match payload {
            Payload::FilePut { path, .. }
            | Payload::FileAppend { path, .. }
            | Payload::FileDelete { path } => path,
            Payload::GitObjects { repo, .. } | Payload::GitRef { repo, .. } => repo,
            _ => continue,
        };
        if relative.contains(':') {
            return Err(ProjectionError::Io("invalid install path".into()));
        }
    }
    Materializer::new(
        Gitoxide,
        NodeGitConfig {
            hooks_path: Some(hooks_dir),
        },
    )
    .materialize(line.iter().map(|(_, payload)| payload), staging)
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_log::payload::Checkpoint;
    use core_log::{EpochOpen, EpochSeal};
    use core_proto::{Epoch, NodeId};
    use core_store::EntryHash;

    fn pos(seq: u64, tag: u8) -> Pos {
        Pos {
            seq,
            hash: EntryHash::from_bytes([tag; 32]),
        }
    }

    #[test]
    fn an_intact_stage_is_reused_but_changed_bytes_are_rebuilt_before_install()
    -> Result<(), NodeError> {
        let temp = tempfile::tempdir().expect("tempdir");
        let staging = temp.path().join("stage");
        let path = layout::agent_record_path("agent-a");
        let line = [(pos(1, 1), Payload::file_put(&path, b"true".to_vec(), false))];
        let expected = materialize_line(&line, &staging, temp.path().join("hooks"))?;
        let stage = prepare_install(&line, &staging, Some(expected.clone()), || {
            panic!("unnecessary rebuild")
        })?;
        assert_eq!(stage, expected);
        let file = layout::to_native(&staging, &path);
        std::fs::write(&file, b"null").expect("same length edit");
        let rebuilt = prepare_install(&line, &staging, Some(stage), || {
            Ok(temp.path().join("hooks"))
        })?;
        assert_eq!(rebuilt, expected);
        assert_eq!(std::fs::read(file).expect("rebuilt bytes"), b"true");
        verify_files(&staging, &rebuilt)?;
        Ok(())
    }

    #[test]
    fn attachment_colons_follow_platform_rules_and_traversal_is_always_blocked() {
        let temp = tempfile::tempdir().expect("tempdir");
        let staging = temp.path().join("stage");
        let path = "conversations/chat/blobs/notes:2026.txt";
        assert!(core_log::allowlist::is_replicated(path));
        assert_eq!(checked_path(&staging, path).is_ok(), !cfg!(windows));
        let line = [(pos(1, 1), Payload::file_put(path, b"note".to_vec(), false))];
        let built = materialize_line(&line, &staging, temp.path().join("hooks"));
        if cfg!(windows) {
            assert!(built.is_err());
            assert!(!staging.exists());
        } else {
            let files = built.expect("legal attachment name");
            verify_files(&staging, &files).expect("verified attachment");
            assert_eq!(
                std::fs::read(staging.join(path)).expect("attachment"),
                b"note"
            );
        }
        for invalid in [
            "../outside",
            "/absolute",
            "agents/../file",
            r"agents\outside",
        ] {
            assert!(checked_path(&staging, invalid).is_err());
        }
    }

    #[test]
    fn a_matching_manifest_cannot_hide_a_stale_or_nonconsecutive_checkpoint() {
        let verified = pos(4, 1);
        let checkpoint = Payload::Checkpoint(Checkpoint {
            manifest: vec![],
            refs: vec![],
            feed_heads: vec![],
            store_format: 1,
            runtime_parity: "test".into(),
            h1_violations: vec![],
        });
        let seal = Payload::EpochSeal(EpochSeal {
            next_epoch: Some(Epoch {
                n: 2,
                claimant: NodeId::from_bytes([2; 32]),
            }),
            checkpoint: verified,
        });
        let open = Payload::EpochOpen(EpochOpen {
            agent_id: None,
            reason: Reason::Move,
            prior_epoch: Some(Epoch::genesis(NodeId::from_bytes([1; 32]))),
            votes: vec![],
            store_format: 1,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: vec![],
        });
        let mut line = [(verified, checkpoint), (pos(5, 2), seal), (pos(6, 3), open)];
        let stage = Materialized::default();
        assert!(verify_move(&line, &stage).is_ok());
        line[0].0 = pos(4, 9);
        assert!(verify_move(&line, &stage).is_err());
        line[0].0 = verified;
        // A pruned entry between the checkpoint and seal is omitted from the decoded line.
        line[1].0 = pos(6, 2);
        line[2].0 = pos(7, 3);
        assert!(verify_move(&line, &stage).is_err());
    }
}
