//! Compare logical refs and checkout contents, never Git's storage layout.
use super::{Failure, payload};
use crate::node::Inner;
use core_log::hashes::sha256;
use core_log::payload::{GitObject, Payload, RefEntry};
use core_projection::{GitBackend, Gitoxide, Head, NodeGitConfig, RepoRefs, layout};
use core_store::{EntryHash, Store};
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};
use std::io;
use std::path::Path;

pub(super) struct History<'a, S> {
    pub(super) inner: &'a Inner<S>,
    pub(super) batches: Vec<EntryHash>,
    pub(super) loaded: &'a std::sync::atomic::AtomicUsize,
}

impl<S: Store + 'static> History<'_, S> {
    // Release each store transaction and object batch before writing the next.
    fn visit(
        &self,
        mut visit: impl FnMut(&str, Vec<GitObject>) -> io::Result<()>,
    ) -> io::Result<()> {
        for hash in &self.batches {
            #[cfg(feature = "testing")]
            self.inner.late_counts[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let batch = self
                .inner
                .store
                .read(|txn| {
                    let item = txn.entry(hash)?.ok_or(Failure::Invalid)?;
                    payload(txn, &item)?.ok_or(Failure::Invalid)
                })
                .map_err(io::Error::other)?;
            if let Payload::GitObjects { repo, objects, .. } = batch {
                self.loaded
                    .fetch_add(objects.len(), std::sync::atomic::Ordering::Relaxed);
                visit(&repo, objects)?;
            }
        }
        Ok(())
    }
}

#[derive(Default)]
pub(super) struct Repositories(BTreeMap<String, Repository>);

#[derive(Default)]
struct Repository {
    refs: RepoRefs,
}

pub(super) struct Comparison<'a> {
    pub expected: &'a mut BTreeMap<String, [u8; 32]>,
    pub live: &'a mut BTreeSet<String>,
    pub changes: &'a mut BTreeMap<String, Value>,
    pub bodies: &'a mut BTreeMap<String, Vec<u8>>,
}

impl Repositories {
    pub(super) fn record(&mut self, payload: Payload) {
        if let Payload::GitRef {
            repo,
            name,
            symref,
            new_oid,
            ..
        } = payload
            && name == "HEAD"
        {
            self.0.entry(repo).or_default().refs.head = symref
                .map(Head::Symbolic)
                .or_else(|| new_oid.map(Head::Detached));
        }
    }

    pub(super) fn set_refs(&mut self, refs: Vec<RefEntry>) {
        for entry in refs {
            let refs = &mut self.0.entry(entry.repo).or_default().refs;
            if entry.name == "HEAD" {
                refs.head = Some(Head::Detached(entry.oid));
            } else {
                refs.refs.push((entry.name, entry.oid));
            }
        }
    }

    pub(super) fn matches_displaced(
        &self,
        name: &str,
        path: &Path,
        known: &BTreeSet<Vec<u8>>,
    ) -> io::Result<bool> {
        let Some(repo) = self.0.get(name) else {
            return Ok(false);
        };
        if Gitoxide.refs(path).map_err(io::Error::other)? != repo.refs
            || Gitoxide
                .has_private_memory(path, known)
                .map_err(io::Error::other)?
        {
            return Ok(false);
        }
        let Some(tip) = repo.tip() else {
            return Ok(false);
        };
        let Some(expected) = Gitoxide
            .memory_hashes(path, tip)
            .map_err(io::Error::other)?
        else {
            return Ok(false);
        };
        let mut files = BTreeMap::new();
        visit(path, "", &mut |file, native| {
            files.insert(file, sha256(&std::fs::read(native)?));
            Ok(())
        })?;
        Ok(expected == files)
    }

    pub(super) fn compare(
        self,
        history: &History<'_, impl Store + 'static>,
        scope: &BTreeSet<String>,
        output: Comparison<'_>,
    ) -> io::Result<()> {
        let Comparison {
            expected,
            live,
            changes,
            bodies,
        } = output;
        let backend = &history.inner.config.backend_dir;
        let (repos, present) = self.discover(backend, scope)?;
        let mut changed = BTreeMap::new();
        let mut missing = BTreeMap::new();
        for (name, repo) in &repos {
            if !present.contains(name) {
                changes.insert(
                    name.clone(),
                    json!({"sealed_refs":describe(&repo.refs), "refs":null}),
                );
                continue;
            }
            let path = layout::to_native(backend, name);
            let refs = Gitoxide.refs(&path).map_err(io::Error::other)?;
            if refs != repo.refs {
                changed.insert(name.clone(), (refs.clone(), BTreeSet::new()));
            }
            if let Some(tmp) = repo.checkout((name, &path), history, expected)? {
                missing.insert(name.clone(), tmp);
            }
            visit(&path, name, &mut |file, _| {
                live.insert(file);
                Ok(())
            })?;
            ensure_refs_unchanged(&path, &refs)?;
        }
        hydrate(history, &mut changed, &missing)?;
        for (name, tmp) in missing {
            repos[&name].finish_checkout(&name, tmp.path(), expected)?;
        }
        for (name, (refs, known)) in changed {
            let path = layout::to_native(backend, &name);
            let delta = repos[&name].delta(&path, (&refs, &known), bodies)?;
            ensure_refs_unchanged(&path, &refs)?;
            changes.insert(name, delta);
        }
        Ok(())
    }
    fn discover(
        self,
        backend: &Path,
        scope: &BTreeSet<String>,
    ) -> io::Result<(BTreeMap<String, Repository>, BTreeSet<String>)> {
        let mut repos = self.0;
        let mut present = BTreeSet::new();
        let mut owners = scope.clone();
        owners.extend(
            repos
                .keys()
                .filter_map(|r| layout::repo_agent(r).map(str::to_owned)),
        );
        for owner in owners {
            if let Some(path) =
                layout::checked_memory_repo(backend, &owner).map_err(io::Error::other)?
            {
                let name = layout::to_relative(backend, &path)
                    .ok_or_else(|| io::Error::other("invalid memory path"))?;
                present.insert(name.clone());
                repos.entry(name).or_default();
            }
        }
        Ok((repos, present))
    }
}

type ChangedRefs = BTreeMap<String, (RepoRefs, BTreeSet<Vec<u8>>)>;

fn hydrate(
    history: &History<'_, impl Store + 'static>,
    changed: &mut ChangedRefs,
    missing: &BTreeMap<String, tempfile::TempDir>,
) -> io::Result<()> {
    if !changed.is_empty() || !missing.is_empty() {
        history.visit(|name, objects| {
            if let Some(tmp) = missing.get(name) {
                Gitoxide
                    .write_objects(tmp.path(), &objects)
                    .map_err(io::Error::other)?;
            }
            if let Some((_, known)) = changed.get_mut(name) {
                known.extend(objects.into_iter().map(|o| o.oid));
            }
            Ok(())
        })?;
    }
    Ok(())
}

impl Repository {
    fn tip(&self) -> Option<&Vec<u8>> {
        match &self.refs.head {
            Some(Head::Detached(id)) => Some(id),
            Some(Head::Symbolic(branch)) => self
                .refs
                .refs
                .iter()
                .find(|(key, _)| key == branch)
                .map(|(_, id)| id),
            None => None,
        }
    }
    fn delta(
        &self,
        path: &Path,
        changed: (&RepoRefs, &BTreeSet<Vec<u8>>),
        bodies: &mut BTreeMap<String, Vec<u8>>,
    ) -> io::Result<Value> {
        let (refs, known) = changed;
        let mut tips: Vec<_> = refs.refs.iter().map(|(_, oid)| oid.clone()).collect();
        if let Some(Head::Detached(id)) = &refs.head {
            tips.push(id.clone());
        }
        let mut objects = BTreeMap::new();
        for object in Gitoxide
            .objects_since(path, &tips, &|oid| known.contains(oid))
            .map_err(io::Error::other)?
        {
            let hash = hex::encode(sha256(&object.content));
            objects.insert(
                hex::encode(object.oid),
                json!({"kind":object.kind,"sha256":hash}),
            );
            bodies.insert(hash, object.content);
        }
        Ok(json!({"sealed_refs":describe(&self.refs),"refs":describe(refs),"objects":objects}))
    }

    // Reconstruct from signed objects even if GC has discarded the old tip locally.
    fn checkout(
        &self,
        repo: (&str, &Path),
        history: &History<'_, impl Store + 'static>,
        expected: &mut BTreeMap<String, [u8; 32]>,
    ) -> io::Result<Option<tempfile::TempDir>> {
        let (name, path) = repo;
        let tip = self.tip();
        let Some(tip) = tip else { return Ok(None) };
        if let Some(files) = Gitoxide
            .memory_hashes(path, tip)
            .map_err(io::Error::other)?
        {
            expected.extend(
                files
                    .into_iter()
                    .map(|(file, hash)| (format!("{name}/{file}"), hash)),
            );
            return Ok(None);
        }
        #[cfg(feature = "testing")]
        history.inner.late_counts[2].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let tmp = super::staging(&history.inner.config.data_dir.join("late-checkouts"))?;
        let dir = tmp.path();
        Gitoxide
            .init(dir, &NodeGitConfig::default())
            .map_err(io::Error::other)?;
        Ok(Some(tmp))
    }
    fn finish_checkout(
        &self,
        name: &str,
        dir: &Path,
        expected: &mut BTreeMap<String, [u8; 32]>,
    ) -> io::Result<()> {
        // Hash the objects, as `checkout` does for a complete repository. A checkout would
        // apply .gitattributes and could report an unchanged file as a late write.
        let tip = self.tip().ok_or(io::ErrorKind::InvalidData)?;
        let files = Gitoxide
            .memory_hashes(dir, tip)
            .map_err(io::Error::other)?
            .ok_or_else(|| io::Error::other("sealed memory object missing"))?;
        expected.extend(
            files
                .into_iter()
                .map(|(file, hash)| (format!("{name}/{file}"), hash)),
        );
        Ok(())
    }
}

fn ensure_refs_unchanged(path: &Path, refs: &RepoRefs) -> io::Result<()> {
    if &Gitoxide.refs(path).map_err(io::Error::other)? != refs {
        return Err(io::Error::other("memory refs changed during recovery"));
    }
    Ok(())
}

fn describe(refs: &RepoRefs) -> BTreeMap<String, String> {
    let mut out: BTreeMap<_, _> = refs
        .refs
        .iter()
        .map(|(name, id)| (name.clone(), hex::encode(id)))
        .collect();
    if let Some(head) = &refs.head {
        out.insert(
            "HEAD".into(),
            match head {
                Head::Symbolic(name) => name.clone(),
                Head::Detached(id) => hex::encode(id),
            },
        );
    }
    out
}

fn visit(
    dir: &Path,
    prefix: &str,
    file: &mut impl FnMut(String, &Path) -> io::Result<()>,
) -> io::Result<()> {
    for entry in std::fs::read_dir(dir)? {
        let entry = entry?;
        if entry.file_name() == ".git" {
            continue;
        }
        let name = entry
            .file_name()
            .into_string()
            .map_err(|_| io::Error::other("invalid memory filename"))?;
        let relative = if prefix.is_empty() {
            name
        } else {
            format!("{prefix}/{name}")
        };
        let kind = entry.file_type()?;
        if kind.is_dir() {
            visit(&entry.path(), &relative, file)?;
        } else if kind.is_file() {
            file(relative, &entry.path())?;
        } else {
            return Err(io::Error::other("special file in memory"));
        }
    }
    Ok(())
}
