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

use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;

use backon::{ExponentialBuilder, Retryable as _};
use core_catalog::model::{ActorRef, DirEntry, PlacementCopy};
use core_catalog::registry::{RegistrySources, sync_registry};
use core_catalog::view::{AgentDirView, ConstellationView, PlacementView};
use core_catalog::write::{
    Genesis, advance_placement, put_dir_entry, remove_entry, set_entry, set_shell_doc,
};
use core_catalog::{CatalogError, CatalogView, DocClass, DocUrl, ViewContext};
use core_log::AgentLog;
use core_log::payload::{Payload, kind};
use core_membership::OpPayload;
use core_proto::AgentId;
use core_store::{DocId, LogId, Store, StoreError, StoredEntry};

use crate::node::{Inner, Node, NodeError};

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

    async fn write_shell(&self, key: String, value: Option<String>) -> Result<i64, NodeError> {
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
        tokio::spawn(async move {
            let backoff = ExponentialBuilder::default()
                .with_min_delay(Duration::from_millis(200))
                .with_max_delay(Duration::from_secs(5))
                .with_max_times(10);
            let _ = (|| inner.write_placement_copy(log_id))
                .retry(backoff)
                .sleep(tokio::time::sleep)
                .await;
        });
    }

    /// Writes the copy when this node holds `log_id` and the catalog's verified copy is older.
    async fn write_placement_copy(&self, log_id: LogId) -> Result<(), NodeError> {
        let (Some(root), Some((agent, copy))) = (self.root_url(), self.held_copy(log_id)?) else {
            return Ok(());
        };
        let url = self.agent_doc(&root, &agent).await?;
        self.catalog
            .write(&url, move |tx| advance_placement(tx, &copy))
            .await?;
        Ok(())
    }

    /// The copy of the current epoch's `epoch_open`, when this node may append to the log.
    fn held_copy(&self, log_id: LogId) -> Result<Option<(AgentId, PlacementCopy)>, NodeError> {
        let Some(record) = self.record(log_id)? else {
            return Ok(None);
        };
        if !record.may_append(&self.id) {
            return Ok(None);
        }
        let judge = self.judge();
        let log = AgentLog::new(log_id, &judge);
        let line = self.store.read(|txn| log.canonical_line(txn))?;
        let Some(open) = line
            .iter()
            .find(|e| e.kind == kind::EPOCH_OPEN && e.epoch == record.epoch)
        else {
            return Ok(None);
        };
        let now = i64::try_from(self.clock.wall_ms()).unwrap_or(i64::MAX);
        let copy = PlacementCopy::of_open(open, &self.id.to_hex(), now).map(|mut copy| {
            copy.prev_holder = self.prior_holder(open);
            copy
        });
        Ok(copy.map(|copy| (record.agent_id, copy)))
    }

    /// The claimant of the epoch an `epoch_open` claimed over, from its payload when held.
    fn prior_holder(&self, open: &StoredEntry) -> Option<String> {
        let bytes = self
            .store
            .read::<_, StoreError>(|txn| txn.blob(&open.payload_hash))
            .ok()??;
        match Payload::decode(open.kind, &bytes).ok()? {
            Payload::EpochOpen(payload) => payload.prior_epoch.map(|e| e.claimant.to_hex()),
            _ => None,
        }
    }

    /// The agent's listed document, or a new one listed in the directory.
    async fn agent_doc(&self, root: &DocUrl, agent: &AgentId) -> Result<DocUrl, NodeError> {
        let directory = self.constellation(root).await?;
        if let Some(url) = directory
            .agents
            .get(agent.as_str())
            .and_then(|entry| entry.entry.doc_url.as_deref())
            .and_then(|url| url.parse::<DocUrl>().ok())
        {
            self.catalog
                .register(DocClass::Agent, url.doc_id(), Some(agent.clone()))?;
            return Ok(url);
        }
        self.create_agent_doc(root, &directory, agent).await
    }

    async fn create_agent_doc(
        &self,
        root: &DocUrl,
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
        self.catalog
            .write(root, move |tx| put_dir_entry(tx, &entry))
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
