//! Event streams: a listener the platform implements, and the [`TaskHandle`] that ends the stream.

use std::future::Future;
use std::sync::Arc;

use tokio::runtime::Handle;
use tokio::sync::{broadcast, watch};
use tokio::task::AbortHandle;

use crate::records::{CatalogHolding, MembershipView, NodeEvent, PeerPresence};

/// A running stream (or other long task). `cancel()` ends it; so does dropping the handle (Kotlin
/// `close()`). Cancelling twice, or after the stream ended, does nothing.
#[derive(uniffi::Object)]
pub struct TaskHandle {
    abort: AbortHandle,
}

impl TaskHandle {
    /// Runs `task` on `runtime` and hands back its handle.
    pub(crate) fn spawn(
        runtime: &Handle,
        task: impl Future<Output = ()> + Send + 'static,
    ) -> Arc<Self> {
        Arc::new(Self {
            abort: runtime.spawn(task).abort_handle(),
        })
    }
}

#[uniffi::export]
impl TaskHandle {
    /// Requests cancellation. A delivery already in progress may still reach the listener.
    pub fn cancel(&self) {
        self.abort.abort();
    }

    /// Whether the task ended (cancelled, or its source closed when the node stopped).
    #[must_use]
    pub fn is_finished(&self) -> bool {
        self.abort.is_finished()
    }
}

impl Drop for TaskHandle {
    fn drop(&mut self) {
        self.abort.abort();
    }
}

/// Receives membership views: the current one at once, then one per change.
#[uniffi::export(foreign)]
pub trait MembershipListener: Send + Sync {
    /// The view changed (or this is the first delivery).
    fn on_view(&self, view: MembershipView);
}

/// Receives presence views (presence-v1): the current one at once, then the latest after changes;
/// transitions between two deliveries are coalesced (PR-5).
#[uniffi::export(foreign)]
pub trait PresenceListener: Send + Sync {
    /// The view changed (or this is the first delivery).
    fn on_presence(&self, peers: Vec<PeerPresence>);
}

/// Receives held-agents views (held-agents-v1): the current one at once, then the latest after
/// changes; changes between two deliveries are coalesced (HA-7).
#[uniffi::export(foreign)]
pub trait HeldAgentsListener: Send + Sync {
    /// The view changed (or this is the first delivery).
    fn on_held_agents(&self, holdings: Vec<CatalogHolding>);
}

/// Receives complete local placement snapshots. Slow listeners can skip intermediate views.
#[uniffi::export(foreign)]
pub trait LocalPlacementsListener: Send + Sync {
    /// The initial or changed snapshot.
    fn on_local_placements(&self, placements: Vec<crate::records::LocalPlacement>);
    /// The snapshot is no longer trustworthy. This is the last callback after a read failure.
    fn on_error(&self, error: crate::CoreError);
    /// The node stopped. Cancellation alone does not emit this; concurrent closure can race it.
    fn on_closed(&self);
}

/// Receives one agent's replication status (replication-v1): the status now, then the latest after
/// each change of its log; none while this node has no log for the agent. [`Self::on_closed`] is
/// the last call: the node stopped, and no status follows.
#[uniffi::export(foreign)]
pub trait ReplicationListener: Send + Sync {
    /// The status changed (or this is the first delivery).
    fn on_status(&self, status: Option<crate::records::ReplicationStatus>);
    /// The stream ended because the node stopped (R-7). Cancellation alone does not emit this.
    fn on_closed(&self);
}

/// Something the catalog reports.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CatalogEvent {
    /// A peer sent changes it may not make, or malformed ones; they were quarantined.
    Violation {
        /// The peer, hex.
        principal: String,
        /// The document, as an `automerge:` URL.
        document: String,
        /// `unauthorized_change`, `malformed_change` or `oversized_change`.
        reason: String,
    },
    /// A catalog link ended.
    LinkClosed {
        /// The peer, hex.
        principal: String,
        /// The close code, or none when the transport was lost.
        code: Option<u64>,
        /// The close reason (empty when lost).
        reason: String,
    },
    /// The listener fell behind and missed this many events.
    Lagged {
        /// How many were missed.
        missed: u64,
    },
}

impl From<core_catalog::CatalogEvent> for CatalogEvent {
    fn from(event: core_catalog::CatalogEvent) -> Self {
        match event {
            core_catalog::CatalogEvent::Violation {
                principal,
                doc_id,
                reason,
            } => Self::Violation {
                principal: principal.to_hex(),
                document: core_catalog::DocUrl::new(doc_id).to_string(),
                reason: reason.as_str().to_owned(),
            },
            core_catalog::CatalogEvent::LinkClosed { principal, closure } => {
                let app = closure.app();
                Self::LinkClosed {
                    principal: principal.to_hex(),
                    code: app.map(|close| close.code),
                    reason: app.map(|close| close.reason.clone()).unwrap_or_default(),
                }
            }
        }
    }
}

/// Receives catalog events.
#[uniffi::export(foreign)]
pub trait CatalogEventListener: Send + Sync {
    /// One event.
    fn on_event(&self, event: CatalogEvent);
}

/// Receives the node's own events.
#[uniffi::export(foreign)]
pub trait NodeEventListener: Send + Sync {
    /// One event.
    fn on_event(&self, event: NodeEvent);
}

/// Forwards a broadcast channel to `deliver` until the channel closes. A lagging receiver reports
/// how much it missed through `lagged` and keeps going.
pub(crate) async fn forward<T: Clone + Send>(
    mut receiver: broadcast::Receiver<T>,
    deliver: impl Fn(T) + Send,
    lagged: impl Fn(u64) + Send,
) {
    loop {
        match receiver.recv().await {
            Ok(event) => deliver(event),
            Err(broadcast::error::RecvError::Lagged(missed)) => lagged(missed),
            Err(broadcast::error::RecvError::Closed) => break,
        }
    }
}

/// Delivers a watched value through `deliver`: the current one at once, then the latest one after
/// each wake-up, until the sender is dropped (the node stopped). Changes made while a delivery runs
/// are coalesced into the next snapshot, so a listener may skip intermediate values. The snapshot is
/// converted under the borrow, so the listener never runs while the watch is locked.
pub(crate) async fn forward_watch<T, V>(
    mut receiver: watch::Receiver<T>,
    convert: impl Fn(&T) -> V + Send,
    deliver: impl Fn(V) + Send,
) {
    loop {
        let value = convert(&receiver.borrow_and_update());
        deliver(value);
        if receiver.changed().await.is_err() {
            break;
        }
    }
}
