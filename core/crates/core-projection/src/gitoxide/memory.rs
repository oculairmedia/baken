use super::{GitError, Gitoxide, Kind, oid, op, open};
use std::{collections::BTreeSet, path::Path};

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
