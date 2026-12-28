use std::collections::BTreeSet;
use std::io::Read;
use std::path::{Path, PathBuf};

use core_log::payload::{ManifestEntry, Payload, Reason, RefEntry};
use core_log::{AgentLog, Pos};
use core_placement::pipeline::PrepareRefusal;
use core_projection::materialize::{conflicts, install_preserving};
use core_projection::{
    GitBackend, Gitoxide, Head, Materialized, Materializer, Mismatch, NodeGitConfig,
    ProjectionError, layout,
};
use core_proto::AgentId;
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
    pre_seal: Option<&[AgentId]>,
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
        let paths = materialized.install_conflicts(staging, &inner.config.backend_dir)?;
        (!paths.is_empty()).then_some(PrepareRefusal::PathConflicts(paths))
    } else {
        Some(PrepareRefusal::H1Violations(expected.h1_violations.clone()))
    };
    // A sealed move must reach the durable pending-open path. Reporting a new
    // mismatch during rematerialization would keep the target in a rebuild loop.
    let verified = refusal.is_none() && mismatch.is_none();
    if let Some(subagents) = pre_seal.filter(|_| verified) {
        check_deleted(&inner.config.backend_dir, &line, &materialized, subagents)?;
    }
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
    subagents: &[AgentId],
) -> Result<bool, NodeError> {
    let Some(intent) = PendingInstall::read(inner, log_id)? else {
        return Ok(false);
    };
    let materialized = prepare_install(&intent.line, staging, prepared, || inner.hooks_dir())?;
    verify_move(&intent.line, &materialized)?;
    let backend = &inner.config.backend_dir;
    let judge = inner.judge();
    let log = AgentLog::new(log_id, &judge);
    let displaced = super::late::Displaced::new(
        inner,
        log_id,
        &hex::encode(intent.open.as_bytes()),
        &materialized,
        &intent.line,
    )?;
    intent.finish(inner.store.as_ref(), &log, &inner.id, || {
        check_destinations(backend, &materialized)?;
        check_deleted(backend, &intent.line, &materialized, subagents)?;
        install_preserving(staging, backend, &materialized, |path, live| {
            displaced.retire(path, live)
        })?;
        verify_files(backend, &materialized)?;
        check_deleted(backend, &intent.line, &materialized, subagents)?;
        displaced
            .finish()
            .map_err(|e| NodeError::Refused(e.to_string()))?;
        Ok(())
    })?;
    inner.replication.touch(log_id);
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
    if let Some(checked) = prepared.filter(|stage| stage.repos.is_empty())
        && verify_files(staging, &checked).is_ok()
    {
        return Ok(checked);
    }
    clear_staging(staging)?;
    Ok(materialize_line(line, staging, hooks_dir()?)?)
}

fn verify_move(line: &[(Pos, Payload)], materialized: &Materialized) -> Result<(), NodeError> {
    if matches!(
        line.last(),
        Some((_, Payload::EpochOpen(open))) if matches!(open.reason, Reason::Failover | Reason::Takeover)
    ) {
        // A failover or a takeover can include new data after the last checkpoint.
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

pub(super) fn checked_path(root: &Path, relative: &str) -> Result<PathBuf, ProjectionError> {
    let has_drive = cfg!(windows) && relative.contains(':');
    if !core_log::allowlist::is_well_formed(relative) || has_drive {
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

// A manifest describes files that must exist. Only a signed delete proves that an
// earlier replicated path must be absent. Do not infer deletion from an omission.
fn check_deleted(
    root: &Path,
    line: &[(Pos, Payload)],
    expected: &Materialized,
    subagents: &[AgentId],
) -> Result<(), ProjectionError> {
    let (mut deleted, mut owners) = signed_deletes(line);
    if deleted.is_empty() {
        return Ok(());
    }
    // A registered subagent can outlive its record in the signed manifest. The next
    // exporter will still scan it, so use the same explicit scope as become_holder.
    owners.extend(subagents.iter().map(|agent| agent.as_str().to_owned()));
    for file in &expected.manifest {
        // A later signed put or append restores the path.
        deleted.remove(file.path.as_str());
        owners.extend(layout::agent_of_record(&file.path));
    }
    let present = surviving_paths(root, deleted, &owners)?;
    if present.is_empty() {
        return Ok(());
    }

    // A conversation can have a different owner now. Use the same tree check as installation.
    // Foreign files may stay in place, but an in-scope file would be exported as a fresh put.
    let records: Vec<_> = owners
        .iter()
        .map(|agent| layout::agent_record_path(agent))
        .collect();
    let foreign: BTreeSet<_> = conflicts(
        root,
        records
            .iter()
            .map(String::as_str)
            .chain(present.iter().copied()),
    )?
    .into_iter()
    .collect();
    if present.iter().any(|path| !foreign.contains(*path)) {
        return Err(ProjectionError::Io(
            "deleted replicated file still present".into(),
        ));
    }
    Ok(())
}

fn signed_deletes(line: &[(Pos, Payload)]) -> (BTreeSet<&str>, BTreeSet<String>) {
    let mut deleted = BTreeSet::new();
    let mut owners = BTreeSet::new();
    for (_, payload) in line {
        match payload {
            Payload::FileDelete { path } if core_log::allowlist::is_replicated(path) => {
                deleted.insert(path.as_str());
            }
            Payload::EpochOpen(open) if open.reason == Reason::Genesis => {
                owners.extend(open.agent_id.iter().map(|agent| agent.as_str().to_owned()));
            }
            _ => {}
        }
    }
    (deleted, owners)
}

fn surviving_paths<'a>(
    root: &Path,
    deleted: BTreeSet<&'a str>,
    owners: &BTreeSet<String>,
) -> Result<BTreeSet<&'a str>, ProjectionError> {
    let mut present = BTreeSet::new();
    for path in deleted {
        if layout::agent_of_record(path)
            .or_else(|| layout::settings_owner(path))
            .is_some_and(|owner| !owners.contains(&owner))
        {
            continue;
        }
        if !deleted_path_exists(root, path)? {
            continue;
        }
        present.insert(path);
    }
    Ok(present)
}

fn deleted_path_exists(root: &Path, path: &str) -> Result<bool, ProjectionError> {
    let file = checked_path(root, path)?;
    match file.symlink_metadata() {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(ProjectionError::Io(error.to_string())),
        Ok(_) => {}
    }
    if let Some(dir) = layout::conversation_dir(path) {
        checked_path(root, &format!("conversations/{dir}/conversation.json"))?;
    }
    Ok(true)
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
    use core_projection::testing::write_file;
    use core_proto::{AgentId, Epoch, NodeId};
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

    #[test]
    fn a_restored_manifest_path_is_no_longer_a_pending_delete() {
        let tmp = tempfile::tempdir().expect("backend");
        let path = layout::agent_record_path("agent-child");
        write_file(tmp.path(), &path, b"restored").expect("restored file");
        let line = [(pos(1, 1), Payload::FileDelete { path: path.clone() })];
        let expected = Materialized {
            manifest: vec![ManifestEntry {
                path,
                sha256: [0; 32],
                len: 8,
            }],
            ..Materialized::default()
        };
        check_deleted(tmp.path(), &line, &expected, &[AgentId::new("agent-child")])
            .expect("the later put supersedes the signed delete");
    }

    #[test]
    fn registered_subagent_without_a_surviving_record_is_still_in_export_scope() {
        let tmp = tempfile::tempdir().expect("backend");
        let child = AgentId::new("agent-child");
        let path = layout::agent_record_path(child.as_str());
        write_file(tmp.path(), &path, b"old record").expect("retired file");
        let position = Pos {
            seq: 1,
            hash: EntryHash::from_bytes([1; 32]),
        };
        let line = [(position, Payload::FileDelete { path })];
        let no_records = Materialized::default();
        check_deleted(tmp.path(), &line, &no_records, &[]).expect("unrelated agent");
        assert!(check_deleted(tmp.path(), &line, &no_records, &[child]).is_err());
    }

    #[test]
    fn explicit_deletes_respect_the_current_owner_and_never_touch_grants() {
        let tmp = tempfile::tempdir().expect("backend");
        let root = tmp.path();
        let record = layout::agent_record_path("agent-a");
        let expected = Materialized {
            manifest: vec![ManifestEntry {
                path: record,
                sha256: [0; 32],
                len: 0,
            }],
            ..Materialized::default()
        };
        let name = layout::ConversationKey::Conversation {
            id: "chat".to_owned(),
        }
        .dir_name();
        let conversation = format!("conversations/{name}/conversation.json");
        let transcript = format!("conversations/{name}/messages.jsonl");
        write_file(root, &conversation, br#"{"agent_id":"agent-b"}"#).expect("another owner");
        write_file(root, &transcript, b"history").expect("foreign transcript");
        write_file(root, "permissions.json", b"keep").expect("local setting");
        let removed = |path: &str, byte: u8| {
            (
                Pos {
                    seq: u64::from(byte),
                    hash: EntryHash::from_bytes([byte; 32]),
                },
                Payload::FileDelete {
                    path: path.to_owned(),
                },
            )
        };
        let line = [removed(&transcript, 1), removed("permissions.json", 2)];
        check_deleted(root, &line, &expected, &[]).expect("foreign and local paths do not block");
        write_file(root, &conversation, br#"{"agentId":"agent-a"}"#).expect("returned ownership");
        assert!(check_deleted(root, &line, &expected, &[]).is_err());
        assert_eq!(
            std::fs::read(root.join("permissions.json")).expect("grant"),
            b"keep"
        );
        assert_eq!(
            std::fs::read(layout::to_native(root, &transcript)).expect("history"),
            b"history"
        );
    }
}
