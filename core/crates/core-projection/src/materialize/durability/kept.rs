use super::{Path, ProjectionError, WalkDir, linked, sync};

/// A canonical match may be an earlier install interrupted before its sync.
/// Walk the actual live repository, whose packed layout may differ from staging.
pub(in crate::materialize) fn sync_kept(path: &Path) -> Result<(), ProjectionError> {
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
        sync(path).map_err(|e| ProjectionError::io(path, &e))?;
    }
    Ok(())
}
