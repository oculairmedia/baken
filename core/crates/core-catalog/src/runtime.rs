//! The catalog owns the repository workers, independently of the node's Tokio runtime.

use std::sync::{Arc, Mutex, PoisonError, Weak};
use std::time::Duration;

use futures::future::BoxFuture;
use samod::runtime::RuntimeHandle;
use tokio::task::JoinSet;

/// samod flushes on stop, but its I/O and timer loops can outlive the repository and hold the store.
#[derive(Default)]
pub(crate) struct CatalogTasks(Arc<Mutex<JoinSet<()>>>);

impl CatalogTasks {
    pub(crate) fn runtime(&self) -> impl RuntimeHandle + Clone + Send {
        CatalogRuntime(Arc::downgrade(&self.0))
    }

    /// Only after the repository has confirmed its final flush.
    pub(crate) async fn shutdown(&self) {
        let mut tasks = std::mem::take(&mut *self.0.lock().unwrap_or_else(PoisonError::into_inner));
        tasks.shutdown().await;
    }
}

// The timer loop holds a runtime clone, so its handle must not own the task set.
#[derive(Clone)]
struct CatalogRuntime(Weak<Mutex<JoinSet<()>>>);

impl RuntimeHandle for CatalogRuntime {
    fn spawn(&self, future: BoxFuture<'static, ()>) {
        if let Some(tasks) = self.0.upgrade() {
            tasks
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .spawn(future);
        }
    }

    fn sleep(&self, duration: Duration) -> BoxFuture<'static, ()> {
        Box::pin(tokio::time::sleep(duration))
    }
}
