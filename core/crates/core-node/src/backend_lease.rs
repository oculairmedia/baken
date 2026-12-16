use std::fs::{self, File, OpenOptions};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Weak};

use tokio::sync::oneshot;
use tokio::task::JoinHandle;

use crate::node::NodeError;

const LEASE_FILE: &str = ".baken-node.lock";

/// Holds exclusive use of one backend across node instances and blocking runtime shutdown.
pub(crate) struct BackendLease(Arc<BackendOwner>);

struct BackendOwner {
    lock: Arc<File>,
}

impl BackendLease {
    pub(crate) async fn acquire(backend: PathBuf) -> Result<Self, NodeError> {
        // Node::start may be called from a foreign executor before there is a node runtime.
        let (send, receive) = oneshot::channel();
        std::thread::Builder::new()
            .name("baken-backend-lease".into())
            .spawn(move || {
                let _ = send.send(Self::open(&backend));
            })
            .map_err(refused)?;
        receive.await.map_err(|_| NodeError::Stopped)?
    }

    fn open(backend: &Path) -> Result<Self, NodeError> {
        fs::create_dir_all(backend).map_err(refused)?;
        // Projection replaces only replicated files and memfs subtrees. Leave this nonreplicated
        // marker in the backend root so a replacement node always locks the same inode.
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .truncate(false)
            .open(backend.join(LEASE_FILE))
            .map_err(refused)?;
        file.try_lock().map_err(refused)?;
        Ok(Self(Arc::new(BackendOwner {
            lock: Arc::new(file),
        })))
    }

    pub(crate) fn jobs(&self) -> BackendJobs {
        BackendJobs(Arc::downgrade(&self.0))
    }
}

/// A protocol or actor reference must not hold the backend after the node and jobs finish.
pub(crate) struct BackendJobs(Weak<BackendOwner>);

impl BackendJobs {
    /// Dropping the awaiting actor does not release this job's backend ownership.
    pub(crate) fn spawn<T: Send + 'static>(
        &self,
        task: impl FnOnce() -> T + Send + 'static,
    ) -> Result<JoinHandle<T>, NodeError> {
        let lease = Arc::clone(&self.0.upgrade().ok_or(NodeError::Stopped)?.lock);
        Ok(tokio::task::spawn_blocking(move || {
            let _lease = lease;
            task()
        }))
    }
}

fn refused(error: impl std::fmt::Display) -> NodeError {
    NodeError::Refused(format!("backend lease: {error}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_projection::Materialized;
    use core_projection::layout::{NodeLocal::Housekeeping, PathClass, classify};
    use core_projection::materialize::{disk_manifest, install};
    use std::sync::mpsc;

    #[tokio::test]
    async fn active_job_holds_backend_after_its_owner_drops() {
        let backend = tempfile::tempdir().expect("temporary backend");
        let dir = backend.path().join("backend");
        let owner = BackendLease::acquire(dir.clone())
            .await
            .expect("first lease");
        assert_eq!(classify(LEASE_FILE), PathClass::NodeLocal(Housekeeping));
        let staging = backend.path().join("staging");
        let repo = "memfs/agent/memory";
        let live_tree = dir.join(repo);
        let staged_tree = staging.join(repo);
        tokio::fs::create_dir_all(&live_tree)
            .await
            .expect("live memfs");
        tokio::fs::create_dir_all(&staged_tree)
            .await
            .expect("staged memfs");
        tokio::fs::write(live_tree.join("note"), b"old")
            .await
            .expect("old file");
        tokio::fs::write(staged_tree.join("note"), b"new")
            .await
            .expect("new file");
        let (started_send, started) = oneshot::channel();
        let (installed_send, installed) = oneshot::channel();
        let (begin, wait_to_install) = mpsc::channel();
        let (release, wait) = mpsc::channel();
        let jobs = owner.jobs();
        let install_root = dir.clone();
        let mut job = jobs
            .spawn(move || {
                started_send.send(()).expect("wait for start");
                wait_to_install.recv().expect("start install");
                let agent = staging.join(core_projection::layout::agent_record_path("agent"));
                std::fs::create_dir_all(agent.parent().expect("agents")).expect("agent directory");
                std::fs::write(agent, b"{}").expect("staged repo owner");
                let projection = Materialized {
                    manifest: disk_manifest(&staging, |_| true).expect("agent manifest"),
                    repos: vec![repo.to_owned()],
                    ..Materialized::default()
                };
                install(&staging, &install_root, &projection).expect("replace memfs subtree");
                installed_send.send(()).expect("observe installed subtree");
                wait.recv().expect("release blocking job");
            })
            .expect("start blocking job");
        // Stop awaiting the worker while it is still running, as runtime shutdown does.
        tokio::select! {
            result = &mut job => panic!("blocking job finished early: {result:?}"),
            result = started => result.expect("blocking job started"),
        }
        drop(owner);
        assert!(matches!(
            BackendLease::acquire(dir.clone()).await,
            Err(NodeError::Refused(_))
        ));

        assert!(matches!(jobs.spawn(|| ()), Err(NodeError::Stopped)));
        begin.send(()).expect("install after dropping owner");
        installed.await.expect("subtree replaced");
        assert_eq!(
            tokio::fs::read(live_tree.join("note"))
                .await
                .expect("installed file")
                .as_slice(),
            b"new"
        );
        assert!(matches!(
            BackendLease::acquire(dir.clone()).await,
            Err(NodeError::Refused(_))
        ));
        release.send(()).expect("running blocking job");
        job.await.expect("job finished");
        BackendLease::acquire(dir).await.expect("replacement lease");
    }
}
