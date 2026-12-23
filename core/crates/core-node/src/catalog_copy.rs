//! The catalog placement copy (catalog-v1 §3.4, §6.1; node-v1 §7): the holder of an agent writes
//! its `epoch_open` record into the agent document whenever it takes the holder role, and any
//! node enumerates agents and their verified holders from the catalog.
//!
//! The log stays authoritative. A copy is the signed `epoch_open` entry header verbatim, so a
//! reader verifies it against the agent's log id and the claimant's key, and acts on
//! `max(verified copy, local high-water mark)`. A failed write is retried with backoff and then
//! dropped: placement never waits on the catalog.
//!
//! Who creates what (catalog-v1 §2): the node that issued C1's genesis op materializes the
//! constellation root at the id genesis names; every other node registers that id and finds it
//! over sync. The first holder of an agent creates its agent document and lists it in the
//! constellation directory; later holders write the listed one.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use backon::{BackoffBuilder as _, ExponentialBuilder};
use core_catalog::model::{ActorRef, DirEntry, PlacementCopy};
use core_catalog::registry::{RegistrySources, sync_registry};
use core_catalog::view::{AgentDirView, ConstellationView, PlacementView};
use core_catalog::write::{
    Genesis, advance_placement, insert_divergences, put_dir_entry, remove_entry, set_entry,
    set_shell_doc,
};
use core_catalog::{Access, CatalogError, CatalogView, DocClass, DocPolicy, DocUrl, ViewContext};
use core_log::AgentLog;
use core_log::payload::{Payload, kind};
use core_membership::{Capability, OpPayload};
use core_proto::{AgentId, Epoch};
use core_store::{DocId, LogId, PayloadState, Store, StoredEntry, Txn};

use crate::node::{Inner, Node, NodeError};

mod divergence;
mod held;
mod lineage;
mod shell;

pub use held::{HeldView, Holding};
pub use shell::{ShellRequest, ShellWrite};

const MAX_COPY_DELAY: Duration = Duration::from_secs(5);

#[derive(Clone, Copy)]
struct Writer {
    root: DocUrl,
    log_id: LogId,
    epoch: Epoch,
    tip: core_store::EntryHash,
}

// A normal failure exhausts its bounded backoff. If a new append overtook the
// final snapshot, that newer tip still needs its own reconciliation. The last
// append may already have happened, so do not wait for another log event.
fn next_copy_delay(
    delays: &mut impl Iterator<Item = Duration>,
    attempted: Option<Writer>,
    authorized_tip: impl FnOnce(Writer) -> Option<core_store::EntryHash>,
) -> Option<Duration> {
    delays.next().or_else(|| {
        let writer = attempted?;
        (authorized_tip(writer)? != writer.tip).then_some(MAX_COPY_DELAY)
    })
}

/// The claimant of the prior epoch when its pointer is available.
fn prior_holder(txn: &dyn Txn, open: &StoredEntry) -> Option<String> {
    let bytes = txn.blob(&open.payload_hash).ok()??;
    match Payload::decode(open.kind, &bytes).ok()? {
        Payload::EpochOpen(payload) => payload.prior_epoch.map(|e| e.claimant.to_hex()),
        _ => None,
    }
}

/// A blob can arrive and its LogChanged can run after the canonical snapshot
/// but before we subscribe. Serialize just the fresh indexed reads with taking
/// a marker. Earlier arrivals are included now; later ones wake the copier.
fn refresh_missing_recordings(
    store: &impl Store,
    pending: &Mutex<BTreeSet<LogId>>,
    line: &mut [StoredEntry],
) -> Result<(), NodeError> {
    let mut missing = line
        .iter_mut()
        .filter(|entry| {
            entry.kind == kind::DIVERGENCE && entry.payload_state == PayloadState::Missing
        })
        .peekable();
    if missing.peek().is_none() {
        return Ok(());
    }
    let mut waiting = pending
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    store.read(|txn| {
        for entry in missing {
            let current = txn
                .entry(&entry.entry_hash)?
                .ok_or_else(|| NodeError::Catalog("missing divergence header".into()))?;
            entry.payload_state = current.payload_state;
            if entry.payload_state == PayloadState::Missing {
                waiting.insert(entry.log_id);
            }
        }
        Ok(())
    })
}

impl From<CatalogError> for NodeError {
    fn from(error: CatalogError) -> Self {
        Self::Catalog(error.to_string())
    }
}

impl<S: Store + 'static> Inner<S> {
    /// The current constellation root (C1's `catalog_root`).
    fn root_url(&self) -> Option<DocUrl> {
        let root = self.membership.view().catalog_root()?;
        Some(DocUrl::new(DocId::from_bytes(root.0)))
    }

    /// Registers the constellation root; the genesis issuer also materializes it.
    pub(crate) async fn open_catalog_root(&self) -> Result<(), NodeError> {
        let Some(root) = self.root_url() else {
            return Ok(());
        };
        match self.root_genesis(&root) {
            Some(init) => {
                self.catalog
                    .materialize(DocClass::Constellation, &root, &init)
                    .await?;
            }
            None => self
                .catalog
                .register(DocClass::Constellation, root.doc_id(), None)?,
        }
        Ok(())
    }

    /// The root's genesis values when this node issued C1's genesis op and the root is still the
    /// one genesis names (after a rollover the new root's writer created it).
    fn root_genesis(&self, root: &DocUrl) -> Option<Genesis> {
        let constellation = self.membership.constellation();
        let ops = self.membership.ops();
        let genesis = ops.iter().find(|op| op.id() == constellation)?.op();
        let OpPayload::Genesis {
            label,
            catalog_root,
            ..
        } = &genesis.payload
        else {
            return None;
        };
        (genesis.header.issuer == self.id && catalog_root.0 == *root.doc_id().as_bytes()).then(
            || Genesis {
                constellation_id: hex::encode(constellation.as_bytes()),
                created_at_ms: i64::try_from(genesis.header.ts_ms).unwrap_or(0),
                agent_id: None,
                name: label.clone(),
            },
        )
    }

    fn writable_root(&self) -> Result<DocUrl, NodeError> {
        let view = self.membership.view();
        if !view.has_capability(&self.id, core_membership::Capability::CATALOG_WRITE) {
            return Err(NodeError::Refused("catalog.write required".into()));
        }
        self.root_url()
            .ok_or_else(|| NodeError::Refused("no catalog root".into()))
    }

    async fn shell_directory(&self, root: &DocUrl) -> Result<ConstellationView, NodeError> {
        let directory = self.constellation(root).await?;
        let writable = directory.header.writable && directory.header.superseded_by.is_none();
        if !writable
            || directory.header.constellation_id
                != hex::encode(self.membership.constellation().as_bytes())
        {
            return Err(NodeError::Refused("incompatible catalog root".into()));
        }
        Ok(directory)
    }

    async fn create_shell(&self) -> Result<DocUrl, NodeError> {
        let _guard = self.shell_creation.lock().await;
        let root = self.writable_root()?;
        let mut init = self
            .root_genesis(&root)
            .ok_or_else(|| NodeError::Refused("only the genesis node creates the shell".into()))?;
        let directory = self.shell_directory(&root).await?;
        if let Some(url) = directory.shell_doc {
            return Ok(url.parse()?);
        }
        init.created_at_ms = i64::try_from(self.clock.wall_ms()).unwrap_or(i64::MAX);
        init.name = None;
        let shell = self.catalog.create(DocClass::Shell, &init).await?;
        self.catalog
            .write(&root, move |tx| set_shell_doc(tx, &shell))
            .await?;
        Ok(shell)
    }

    /// The current shell document, checked writable and of this constellation.
    async fn shell_url(&self) -> Result<DocUrl, NodeError> {
        let root = self.writable_root()?;
        let directory = self.shell_directory(&root).await?;
        let url: DocUrl = directory
            .shell_doc
            .as_deref()
            .ok_or_else(|| NodeError::Refused("no shell document".into()))?
            .parse()?;
        self.register_listed(&directory)?;
        let CatalogView::Shell(view) = self.catalog.view(&url, &ViewContext::default()).await?
        else {
            return Err(NodeError::Refused("not a shell document".into()));
        };
        if !view.header.writable
            || view.header.constellation_id != directory.header.constellation_id
        {
            return Err(NodeError::Refused("incompatible shell".into()));
        }
        Ok(url)
    }

    async fn write_shell(&self, key: String, value: Option<String>) -> Result<i64, NodeError> {
        let url = self.shell_url().await?;
        let by = ActorRef::node(self.id.to_hex());
        let now = i64::try_from(self.clock.wall_ms()).unwrap_or(i64::MAX);
        Ok(self
            .catalog
            .write(&url, move |tx| match value {
                Some(json) => set_entry(tx, &key, &json, &by, now),
                None => remove_entry(tx, &key),
            })
            .await?)
    }

    /// Writes the placement copy of `log_id` in the background, retrying with backoff.
    pub(crate) fn copy_placement(self: &Arc<Self>, log_id: LogId) {
        let inner = Arc::clone(self);
        self.runtime.spawn(async move {
            let mut delays = ExponentialBuilder::default()
                .with_min_delay(Duration::from_millis(200))
                .with_max_delay(MAX_COPY_DELAY)
                .with_max_times(10)
                .build();
            loop {
                let mut attempted = None;
                if Box::pin(inner.write_placement_copy(log_id, &mut attempted))
                    .await
                    .is_ok()
                {
                    return;
                }
                let Some(delay) = next_copy_delay(&mut delays, attempted, |writer| {
                    inner.authorized_tip(writer, writer.root).ok()
                }) else {
                    return;
                };
                tokio::time::sleep(delay).await;
            }
        });
    }

    /// A recording can arrive after the catalog backoff has run out. Take the
    /// marker only once per notification and release it before starting a copy.
    pub(crate) fn retry_catalog(self: &Arc<Self>, log_id: LogId) {
        let waiting = self
            .pending_catalog
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .remove(&log_id);
        if waiting {
            self.copy_placement(log_id);
        }
    }

    /// Directory lookup and document sync can both suspend. Recheck authority
    /// inside each document transaction against the same root and holder epoch.
    fn check_writer(&self, writer: Writer, url: DocUrl) -> Result<(), CatalogError> {
        if self.authorized_tip(writer, url)? != writer.tip {
            return Err(CatalogError::NotPermitted(url.to_string()));
        }
        Ok(())
    }

    fn placement_tip(
        &self,
        writer: Writer,
    ) -> Result<Option<core_store::EntryHash>, core_store::StoreError> {
        // Only indexed reads under the Automerge document lock. The signed
        // canonical line is verified outside that lock before publication.
        self.store.read(|txn| -> Result<_, core_store::StoreError> {
            let Some(row) = txn.placement(&writer.log_id)? else {
                return Ok(None);
            };
            let active = row.state == core_store::PlacementState::Active;
            let ours = row.epoch == writer.epoch && row.holder() == self.id;
            if !active || !ours {
                return Ok(None);
            }
            if txn.max_n_seen(&writer.log_id)? != Some(writer.epoch.n) {
                return Ok(None);
            }
            Ok(txn
                .segment(&writer.log_id, &writer.epoch)?
                .map(|s| s.head_hash))
        })
    }

    fn authorized_tip(
        &self,
        writer: Writer,
        url: DocUrl,
    ) -> Result<core_store::EntryHash, CatalogError> {
        let tip = self.placement_tip(writer)?;
        let view = self.membership.view();
        let correct_root =
            view.catalog_root().map(|root| root.0) == Some(*writer.root.doc_id().as_bytes());
        let grants = view.has_capability(&self.id, Capability::NODE_EXECUTE)
            && view.has_capability(&self.id, Capability::CATALOG_WRITE);
        if !correct_root || !grants {
            return Err(CatalogError::NotPermitted(url.to_string()));
        }
        if self.catalog.policy().may(&self.id, &url.doc_id()) != Access::Write {
            return Err(CatalogError::NotPermitted(url.to_string()));
        }
        tip.ok_or_else(|| CatalogError::NotPermitted(url.to_string()))
    }

    /// Check the document actually opened after sync. Do not guess a winner
    /// for a conflict on an immutable header field.
    fn check_header(&self, class: DocClass, root: &serde_json::Value) -> Result<(), CatalogError> {
        let live =
            core_catalog::view::supports_writes(class, root) && root["supersededBy"].is_null();
        if !live
            || root["constellationId"] != hex::encode(self.membership.constellation().as_bytes())
        {
            return Err(CatalogError::Schema("incompatible catalog document".into()));
        }
        Ok(())
    }

    fn placement_snapshot(
        &self,
        writer: Writer,
    ) -> Result<(PlacementCopy, Vec<StoredEntry>), NodeError> {
        let judge = self.judge();
        let log = AgentLog::new(writer.log_id, &judge);
        self.store.read(|txn| {
            let line = log.canonical_line(txn)?;
            if line.last().map(|e| e.entry_hash) != Some(writer.tip) {
                return Err(NodeError::Refused("holder tip changed".into()));
            }
            let open = line
                .iter()
                .find(|e| e.kind == kind::EPOCH_OPEN && e.epoch == writer.epoch)
                .ok_or_else(|| NodeError::Refused("holder superseded".into()))?;
            let now = i64::try_from(self.clock.wall_ms()).unwrap_or(i64::MAX);
            let mut copy = PlacementCopy::of_open(open, &self.id.to_hex(), now)
                .ok_or_else(|| NodeError::Refused("missing epoch open".into()))?;
            copy.prev_holder = prior_holder(txn, open);
            Ok::<_, NodeError>((copy, line))
        })
    }

    /// Reconcile the tree even when the placement copy is already current.
    /// Keep placement independent of a missing payload or rejected catalog field.
    async fn write_placement_copy(
        self: &Arc<Self>,
        log_id: LogId,
        attempted: &mut Option<Writer>,
    ) -> Result<(), NodeError> {
        let Some(root) = self.root_url() else {
            return Ok(());
        };
        let Some(record) = self.record(log_id)?.filter(|r| r.may_append(&self.id)) else {
            return Ok(());
        };
        let writer = Writer {
            root,
            log_id,
            epoch: record.epoch,
            tip: record.tip.hash,
        };
        *attempted = Some(writer);
        self.check_writer(writer, root)?;
        let url = self.agent_doc(writer, &record.agent_id).await?;
        let (copy, mut line) = self.placement_snapshot(writer)?;
        let branches = if line.iter().any(|entry| entry.kind == kind::DIVERGENCE) {
            refresh_missing_recordings(self.store.as_ref(), &self.pending_catalog, &mut line)
                .and_then(|()| {
                    self.store
                        .read(|txn| divergence::nodes(txn, &record, &line))
                })
        } else {
            Ok(Vec::new())
        };
        drop(line);
        let inner = Arc::clone(self);
        self.catalog
            .write(&url, move |tx| {
                inner.check_writer(writer, url)?;
                let canonical = core_catalog::canonical::canonical_view(tx);
                inner.check_header(DocClass::Agent, &canonical)?;
                advance_placement(tx, &copy)?;
                inner.check_writer(writer, url)
            })
            .await?;
        let nodes = branches?;
        if !nodes.is_empty() {
            let inner = Arc::clone(self);
            self.catalog
                .write(&url, move |tx| {
                    inner.check_writer(writer, url)?;
                    let canonical = core_catalog::canonical::canonical_view(tx);
                    inner.check_header(DocClass::Agent, &canonical)?;
                    insert_divergences(tx, record.agent_id.as_str(), writer.epoch, &nodes)?;
                    inner.check_writer(writer, url)
                })
                .await?;
        }
        Ok(())
    }

    /// The agent's listed document, or a new one listed in the directory.
    ///
    /// The placement copy a node starts on taking the agent and a branch recorded right after
    /// both arrive here before the directory lists a document. Creation is serialized and the
    /// directory reread under the lock, so the second caller writes the document the first
    /// listed instead of failing with "agent already listed".
    async fn agent_doc(
        self: &Arc<Self>,
        writer: Writer,
        agent: &AgentId,
    ) -> Result<DocUrl, NodeError> {
        if let Some(url) = Box::pin(self.listed_agent_doc(writer, agent)).await?.1 {
            return Ok(url);
        }
        let _guard = self.agent_doc_creation.lock().await;
        match Box::pin(self.listed_agent_doc(writer, agent)).await? {
            (_, Some(url)) => Ok(url),
            (directory, None) => Box::pin(self.create_agent_doc(writer, &directory, agent)).await,
        }
    }

    /// The writable directory and, registered, the agent's document when it lists one.
    async fn listed_agent_doc(
        &self,
        writer: Writer,
        agent: &AgentId,
    ) -> Result<(ConstellationView, Option<DocUrl>), NodeError> {
        let directory = self.shell_directory(&writer.root).await?;
        self.check_writer(writer, writer.root)?;
        let url = directory
            .agents
            .get(agent.as_str())
            .and_then(|entry| entry.entry.doc_url.as_deref())
            .and_then(|url| url.parse::<DocUrl>().ok());
        if let Some(url) = url {
            self.catalog
                .register(DocClass::Agent, url.doc_id(), Some(agent.clone()))?;
        }
        Ok((directory, url))
    }

    async fn create_agent_doc(
        self: &Arc<Self>,
        writer: Writer,
        directory: &ConstellationView,
        agent: &AgentId,
    ) -> Result<DocUrl, NodeError> {
        let now = i64::try_from(self.clock.wall_ms()).unwrap_or(i64::MAX);
        let init = Genesis {
            constellation_id: directory.header.constellation_id.clone(),
            created_at_ms: now,
            agent_id: Some(agent.as_str().to_owned()),
            name: None,
        };
        let url = self.catalog.create(DocClass::Agent, &init).await?;
        let entry = DirEntry {
            agent_id: agent.as_str().to_owned(),
            kind: "standard".into(),
            name: agent.as_str().to_owned(),
            description: None,
            avatar_token: None,
            doc_url: Some(url.to_string()),
            tree_agent_id: None,
            created_at_ms: now,
            created_by: ActorRef::node(self.id.to_hex()),
            deleted_at_ms: None,
        };
        let inner = Arc::clone(self);
        self.catalog
            .write(&writer.root, move |tx| {
                inner.check_writer(writer, writer.root)?;
                // A deleted or concurrently created directory entry must not be replaced.
                let root = core_catalog::canonical::canonical_view(tx);
                inner.check_header(DocClass::Constellation, &root)?;
                if core_catalog::canonical::values_of(&root["agents"])
                    .iter()
                    .any(|map| map.get(entry.agent_id.as_str()).is_some())
                {
                    return Err(CatalogError::Schema("agent already listed".into()));
                }
                put_dir_entry(tx, &entry)?;
                inner.check_writer(writer, writer.root)
            })
            .await?;
        Ok(url)
    }

    /// The constellation view, found locally or over sync.
    async fn constellation(&self, root: &DocUrl) -> Result<ConstellationView, NodeError> {
        self.catalog
            .find(root)
            .await?
            .ok_or_else(|| CatalogError::UnknownDocument(root.to_string()))?;
        match self.catalog.view(root, &ViewContext::default()).await? {
            CatalogView::Constellation(view) => Ok(view),
            _ => Err(NodeError::Catalog(format!("{root} is not a constellation"))),
        }
    }

    /// Every agent the constellation lists, with the placement its agent document proves.
    async fn catalog_placements(&self) -> Result<BTreeMap<AgentId, PlacementView>, NodeError> {
        let Some(root) = self.root_url() else {
            return Ok(BTreeMap::new());
        };
        let directory = self.constellation(&root).await?;
        self.register_listed(&directory)?;
        let mut out = BTreeMap::new();
        for (agent, entry) in &directory.agents {
            let agent = AgentId::new(agent.clone());
            if let Some(placement) = self.agent_placement(&agent, entry).await {
                out.insert(agent, placement);
            }
        }
        Ok(out)
    }

    /// Registers every document the constellation lists (catalog-v1 §2), so the gate serves them.
    fn register_listed(&self, directory: &ConstellationView) -> Result<(), NodeError> {
        let sources = RegistrySources::from_views(&self.membership.view(), Some(directory));
        let now = self.clock.wall_ms();
        self.store.write(|txn| sync_registry(txn, &sources, now))?;
        self.catalog.refresh_registry()?;
        Ok(())
    }

    /// The best placement among the agent's listed documents (the winning URL and any superseded
    /// one), maxed with this node's own log as the high-water mark.
    async fn agent_placement(
        &self,
        agent: &AgentId,
        entry: &AgentDirView,
    ) -> Option<PlacementView> {
        let hwm = self
            .record(core_log::hashes::log_id(agent))
            .ok()
            .flatten()
            .map(|record| record.epoch);
        let ctx = ViewContext {
            membership: None,
            placement_hwm: hwm,
        };
        let urls = entry
            .entry
            .doc_url
            .iter()
            .chain(&entry.superseded_doc_urls)
            .filter_map(|url| url.parse::<DocUrl>().ok());
        let mut best: Option<PlacementView> = None;
        for url in urls {
            if let Some(placement) = self.doc_placement(&url, &ctx).await {
                best = Some(better(best, placement));
            }
        }
        best
    }

    async fn doc_placement(&self, url: &DocUrl, ctx: &ViewContext<'_>) -> Option<PlacementView> {
        self.catalog.find(url).await.ok()??;
        match self.catalog.view(url, ctx).await.ok()? {
            CatalogView::Agent(view) => view.placement,
            _ => None,
        }
    }
}

/// The placement a reader prefers: verified over unverified, then the higher epoch.
fn better(current: Option<PlacementView>, candidate: PlacementView) -> PlacementView {
    let rank = |p: &PlacementView| (p.verified, p.epoch_n, p.epoch_claimant.clone());
    match current {
        Some(current) if rank(&current) >= rank(&candidate) => current,
        _ => candidate,
    }
}

impl<S: Store + 'static> Node<S> {
    /// Creates and publishes the constellation's single shell document, or returns its URL on retry.
    ///
    /// # Errors
    ///
    /// Refused outside the genesis node or without catalog write access. Catalog and store failures propagate.
    pub async fn create_shell(&self) -> Result<DocUrl, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { inner.create_shell().await })
            .await?
    }

    /// Sets a shell entry or removes it for `None`. Returns the new document revision.
    ///
    /// # Errors
    ///
    /// Refused for an empty key, an invalid JSON value, missing access or an incompatible document.
    pub async fn write_shell(&self, key: String, value: Option<String>) -> Result<i64, NodeError> {
        if key.trim().is_empty()
            || value.as_ref().is_some_and(|json| {
                json.len() > 8192 || serde_json::from_str::<serde_json::Value>(json).is_err()
            })
        {
            return Err(NodeError::Refused("invalid shell entry".into()));
        }
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { inner.write_shell(key, value).await })
            .await?
    }

    /// Every agent the catalog lists, with the placement its agent document's copy proves
    /// (catalog-v1 §5: the highest verified copy, `effective` maxed with this node's log). Registers
    /// the documents the constellation lists on the way.
    ///
    /// # Errors
    ///
    /// [`NodeError::Catalog`] when the constellation root is not yet available here.
    pub async fn catalog_placements(&self) -> Result<BTreeMap<AgentId, PlacementView>, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { inner.catalog_placements().await })
            .await?
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_log::{EntryHeader, SignedEntry};
    use core_proto::crypto::NodeKey;
    use core_store::{EntryHash, MemoryStore};

    #[test]
    fn last_append_is_reconciled_after_backoff_but_a_stable_or_retired_writer_stops() {
        let writer = Writer {
            root: DocUrl::new(DocId::from_bytes([1; 16])),
            log_id: LogId::from_bytes([2; 32]),
            epoch: Epoch::genesis(NodeKey::from_seed(&[3; 32]).node_id()),
            tip: EntryHash::from_bytes([4; 32]),
        };
        let first = Duration::from_millis(200);
        let mut backoff = [first].into_iter();
        assert_eq!(
            next_copy_delay(&mut backoff, Some(writer), |_| panic!("early tip read")),
            Some(first)
        );
        let mut attempted = writer;
        for next in [5, 6] {
            let advanced = EntryHash::from_bytes([next; 32]);
            assert_eq!(
                next_copy_delay(&mut backoff, Some(attempted), |_| Some(advanced)),
                Some(MAX_COPY_DELAY)
            );
            attempted.tip = advanced;
        }
        assert_eq!(
            next_copy_delay(&mut backoff, Some(attempted), |w| Some(w.tip)),
            None
        );
        assert_eq!(next_copy_delay(&mut backoff, Some(writer), |_| None), None);
        assert_eq!(
            next_copy_delay(&mut backoff, None, |_| panic!("unpinned")),
            None
        );
    }

    #[test]
    fn catalog_observes_a_recording_attached_before_the_wait_was_armed() {
        let store = MemoryStore::new();
        let pending = Mutex::new(BTreeSet::new());
        let key = NodeKey::from_seed(&[1; 32]);
        let payload = b"recording";
        let header = EntryHeader {
            log_id: LogId::from_bytes([2; 32]),
            epoch: Epoch {
                n: 1,
                claimant: key.node_id(),
            },
            seq: 1,
            prev: EntryHash::from_bytes([3; 32]),
            kind: kind::DIVERGENCE,
            flags: 0,
            ts_ms: 1,
            payload_len: payload.len() as u64,
            payload_hash: core_log::hashes::payload_hash(payload),
        };
        let entry = SignedEntry::sign(header, &key)
            .expect("signed")
            .to_stored(PayloadState::Missing);
        store.write(|tx| tx.put_entry(&entry)).expect("header");
        let mut observed = [entry];
        // The only notification ran before the copier registered its interest.
        store
            .write(|tx| tx.attach_payload(&observed[0].entry_hash, payload))
            .expect("attach");
        refresh_missing_recordings(&store, &pending, &mut observed).expect("fresh snapshot");
        assert_eq!(observed[0].payload_state, PayloadState::Stored);
        assert!(pending.lock().expect("pending").is_empty());
    }
}
