//! Held agents (held-agents-v1): which agent each member holds, read from this node's replica of
//! the catalog. The constellation directory names the agents; each agent document's placement copy,
//! maxed with this node's own copy of the agent's log, names the holder (catalog-v1 §5). Nothing
//! asks another node anything; the view is recomputed when a listed document changes here.

use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;

use core_catalog::DocUrl;
use core_catalog::view::{AgentDirView, ConstellationView, PlacementView};
use core_proto::{AgentId, Epoch, NodeId};
use core_store::Store;
use tokio::sync::{Notify, watch};
use tokio::task::AbortHandle;

use crate::node::{Inner, Node, NodeError};

/// One agent the directory lists, and who holds it (HA-1, HA-2).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Holding {
    /// The agent.
    pub agent_id: AgentId,
    /// The directory's name for it, or its id when blank (HA-4).
    pub name: String,
    /// The claimant of its effective epoch; none while nothing verified names one (HA-3).
    pub holder: Option<NodeId>,
    /// That epoch's number.
    pub epoch_n: Option<u64>,
}

/// Every agent the directory lists, ordered by agent id.
pub type HeldView = Vec<Holding>;

/// The first wait while a listed document has not arrived (HA-8).
const FIRST_RETRY: Duration = Duration::from_secs(1);
/// The longest wait between two reads while a listed document has not arrived (HA-8).
const MAX_RETRY: Duration = Duration::from_secs(30);
/// How long a burst of changes settles before the view is read again.
const SETTLE: Duration = Duration::from_millis(150);

/// One read of the view, and the documents it read.
#[derive(Default)]
struct Snapshot {
    view: HeldView,
    /// The constellation document and every agent document it lists.
    listed: Vec<DocUrl>,
    /// The root, or a listed document, is not here yet.
    pending: bool,
}

impl<S: Store + 'static> Inner<S> {
    /// The view now, read from this node's replica (HA-1..HA-5).
    async fn held_snapshot(&self) -> Snapshot {
        let mut snapshot = Snapshot::default();
        let Some(root) = self.root_url() else {
            snapshot.pending = true;
            return snapshot;
        };
        snapshot.listed.push(root);
        let Ok(directory) = self.constellation(&root).await else {
            snapshot.pending = true;
            return snapshot;
        };
        if self.register_listed(&directory).is_err() {
            snapshot.pending = true;
        }
        self.read_holdings(&directory, &mut snapshot).await;
        snapshot
    }

    async fn read_holdings(&self, directory: &ConstellationView, snapshot: &mut Snapshot) {
        for (agent, entry) in &directory.agents {
            snapshot.listed.extend(listed_urls(entry));
            let agent = AgentId::new(agent.clone());
            let copy = self.agent_placement(&agent, entry).await;
            let local = self
                .record(core_log::hashes::log_id(&agent))
                .ok()
                .flatten()
                .map(|record| record.epoch);
            let effective = effective_of(copy.as_ref(), local);
            snapshot.view.push(holding(agent, entry, effective));
        }
    }
}

/// `agent`'s row: its directory name, and the claimant of its effective epoch (HA-2, HA-4).
fn holding(agent: AgentId, entry: &AgentDirView, effective: Option<Epoch>) -> Holding {
    let name = entry.entry.name.trim();
    Holding {
        name: if name.is_empty() {
            agent.as_str().to_owned()
        } else {
            name.to_owned()
        },
        agent_id: agent,
        holder: effective.map(|epoch| epoch.claimant),
        epoch_n: effective.map(|epoch| epoch.n),
    }
}

/// Every document URL the directory lists for one agent: the winner and the superseded ones.
fn listed_urls(entry: &AgentDirView) -> Vec<DocUrl> {
    entry
        .entry
        .doc_url
        .iter()
        .chain(&entry.superseded_doc_urls)
        .filter_map(|url| url.parse::<DocUrl>().ok())
        .collect()
}

/// The epoch that names an agent's holder (HA-2, HA-3): the copy's effective epoch (the reader
/// already maxed it with this node's log), or this node's log alone when no copy is here. An
/// unverified copy contributes nothing of its own.
fn effective_of(copy: Option<&PlacementView>, local: Option<Epoch>) -> Option<Epoch> {
    let Some(copy) = copy else {
        return local;
    };
    let n = copy.effective_epoch_n?;
    let claimant = copy.effective_epoch_claimant.as_deref()?.parse().ok()?;
    Some(Epoch { n, claimant })
}

/// The next wait while a document is away: doubles from [`FIRST_RETRY`] up to [`MAX_RETRY`].
fn next_retry(current: Duration) -> Duration {
    (current * 2).min(MAX_RETRY)
}

/// One change listener per listed document, each waking the publisher (HA-6). A listener is
/// registered once per document, not once per read, and dropped with the watches.
struct Watches {
    wake: Arc<Notify>,
    listeners: BTreeMap<DocUrl, AbortHandle>,
}

impl Watches {
    fn new() -> Self {
        Self {
            wake: Arc::new(Notify::new()),
            listeners: BTreeMap::new(),
        }
    }

    /// Listens to every document in `listed` and to no other. Returns whether one is not here yet.
    /// A listener added after the read that listed its document wakes the publisher once, so a
    /// change made between that read and the listener is read too.
    async fn follow<S: Store + 'static>(&mut self, inner: &Inner<S>, listed: &[DocUrl]) -> bool {
        self.listeners.retain(|url, listener| {
            let keep = listed.contains(url);
            if !keep {
                listener.abort();
            }
            keep
        });
        let mut missing = false;
        for url in listed {
            if self.listeners.contains_key(url) {
                continue;
            }
            match inner
                .catalog
                .forward_changes(url, Arc::clone(&self.wake))
                .await
            {
                Ok(Some(forward)) => {
                    let task = tokio::spawn(forward);
                    self.listeners.insert(*url, task.abort_handle());
                    self.wake.notify_one();
                }
                _ => missing = true,
            }
        }
        missing
    }
}

impl Drop for Watches {
    fn drop(&mut self) {
        for listener in self.listeners.values() {
            listener.abort();
        }
    }
}

/// Publishes `snapshot`'s view unless it equals the current one (HA-7).
fn publish_view(sender: &watch::Sender<Option<Arc<HeldView>>>, view: HeldView) {
    sender.send_if_modified(|current| {
        let changed = current.as_deref() != Some(&view);
        if changed {
            *current = Some(Arc::new(view));
        }
        changed
    });
}

/// Keeps `sender` at the current view until every receiver is gone or the node stops (HA-6..HA-8).
async fn publish<S: Store + 'static>(
    inner: Arc<Inner<S>>,
    sender: watch::Sender<Option<Arc<HeldView>>>,
) {
    let mut membership = inner.membership.subscribe();
    let mut presence = inner.presence.subscribe();
    let mut watches = Watches::new();
    let mut retry = FIRST_RETRY;
    loop {
        let snapshot = inner.held_snapshot().await;
        let missing = watches.follow(&inner, &snapshot.listed).await;
        let pending = snapshot.pending || missing;
        publish_view(&sender, snapshot.view);
        let wait = retry;
        retry = if pending {
            next_retry(retry)
        } else {
            FIRST_RETRY
        };
        let stop = tokio::select! {
            () = sender.closed() => true,
            changed = membership.changed() => changed.is_err(),
            changed = presence.changed() => changed.is_err(),
            () = watches.wake.notified() => false,
            () = tokio::time::sleep(wait), if pending => false,
        };
        if stop {
            return;
        }
        tokio::time::sleep(SETTLE).await;
    }
}

impl<S: Store + 'static> Node<S> {
    /// Every agent the catalog directory lists and who holds it (held-agents-v1), read from this
    /// node's replica.
    ///
    /// # Errors
    ///
    /// [`NodeError::Stopped`].
    pub async fn held_agents(&self) -> Result<HeldView, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { inner.held_snapshot().await.view })
            .await
    }

    /// The held-agents view: none until the first read, then the latest view after each change
    /// (HA-7). One task on the node's runtime keeps it, until every receiver is dropped or the node
    /// stops.
    #[must_use]
    pub fn subscribe_held_agents(&self) -> watch::Receiver<Option<Arc<HeldView>>> {
        let (sender, receiver) = watch::channel(None);
        self.runtime()
            .spawn(publish(Arc::clone(&self.inner), sender));
        receiver
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_catalog::model::{ActorRef, DirEntry};
    use core_testkit::load_value;
    use serde_json::Value;

    #[test]
    fn the_retry_doubles_up_to_its_ceiling() {
        let mut wait = FIRST_RETRY;
        let mut seen = Vec::new();
        for _ in 0..7 {
            seen.push(wait.as_secs());
            wait = next_retry(wait);
        }
        assert_eq!(seen, [1, 2, 4, 8, 16, 30, 30]);
    }

    fn node(ids: &Value, alias: &Value) -> Option<NodeId> {
        let alias = alias.as_str()?;
        ids[alias].as_str()?.parse().ok()
    }

    fn epoch(ids: &Value, value: &Value) -> Option<Epoch> {
        Some(Epoch {
            n: value.get("n")?.as_u64()?,
            claimant: node(ids, &value["claimant"])?,
        })
    }

    fn copy(ids: &Value, value: &Value) -> Option<PlacementView> {
        let effective = epoch(ids, &value["effective"]);
        let plain = node(ids, &value["holder"]).map(|node| node.to_hex())?;
        Some(PlacementView {
            holder: plain.clone(),
            epoch_n: value["epoch_n"].as_u64()?,
            epoch_claimant: plain,
            state: "active".into(),
            verified: value["verified"].as_bool()?,
            effective_epoch_n: effective.map(|epoch| epoch.n),
            effective_epoch_claimant: effective.map(|epoch| epoch.claimant.to_hex()),
        })
    }

    fn entry(agent: &str, name: &str) -> AgentDirView {
        AgentDirView {
            entry: DirEntry {
                agent_id: agent.to_owned(),
                kind: "standard".into(),
                name: name.to_owned(),
                description: None,
                avatar_token: None,
                doc_url: None,
                tree_agent_id: None,
                created_at_ms: 0,
                created_by: ActorRef::node(String::new()),
                deleted_at_ms: None,
            },
            superseded_doc_urls: Vec::new(),
        }
    }

    /// HA-2..HA-4 against the shared fixture: each case's copy and local log name the holder.
    #[test]
    fn each_fixture_case_names_the_holder_the_contract_expects() {
        let fixture = load_value("held-agents/held-agents-v1.json").expect("fixture");
        let ids = &fixture["ids"];
        let cases = fixture["holdings"].as_array().expect("holdings");
        assert!(!cases.is_empty());
        for case in cases {
            let label = case["name"].as_str().expect("name");
            let agent = case["agent_id"].as_str().expect("agent");
            let copy = copy(ids, &case["copy"]);
            let local = epoch(ids, &case["local"]);
            let effective = effective_of(copy.as_ref(), local);
            let dir_name = case["directory_name"].as_str().expect("directory name");
            let got = holding(AgentId::new(agent), &entry(agent, dir_name), effective);
            let expect = &case["expect"];
            assert_eq!(got.name, expect["name"].as_str().expect("name"), "{label}");
            assert_eq!(got.holder, node(ids, &expect["holder"]), "{label}");
            assert_eq!(got.epoch_n, expect["epoch_n"].as_u64(), "{label}");
        }
    }
}
