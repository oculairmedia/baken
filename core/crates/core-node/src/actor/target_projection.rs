use std::path::{Path, PathBuf};

use core_log::Pos;
use core_log::payload::Payload;
use core_projection::materialize::install;
use core_projection::{
    Gitoxide, Materialized, Materializer, Mismatch, NodeGitConfig, ProjectionError,
};
use core_store::{LogId, Store};

use crate::backend_lease::BackendJobs;
use crate::node::{Inner, NodeError};

/// A checkpoint projection and the mismatch, if its on-disk contents differ.
pub(super) struct CheckedStage {
    pub(super) materialized: Materialized,
    pub(super) mismatch: Option<Mismatch>,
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
    let materialized = materialize_line(&line, staging, inner.config.hooks_dir())?;
    let mismatch = materialized.verify(expected).err();
    Ok(Some(CheckedStage {
        materialized,
        mismatch,
    }))
}

pub(super) fn install_canonical_stage<S: Store + 'static>(
    inner: &Inner<S>,
    log_id: LogId,
    staging: &Path,
) -> Result<(), NodeError> {
    clear_staging(staging)?;
    let line = inner.canonical(log_id, None)?;
    let materialized = materialize_line(&line, staging, inner.config.hooks_dir())?;
    install_stage(staging, &inner.config.backend_dir, &materialized)?;
    Ok(())
}

pub(super) fn install_stage(
    staging: &Path,
    backend: &Path,
    materialized: &Materialized,
) -> Result<(), ProjectionError> {
    install(staging, backend, materialized)?;
    let _ = std::fs::remove_dir_all(staging);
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
    Materializer::new(
        Gitoxide,
        NodeGitConfig {
            hooks_path: Some(hooks_dir),
        },
    )
    .materialize(line.iter().map(|(_, payload)| payload), staging)
}
