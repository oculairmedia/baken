//! Local catalog document creation, registration, edits and reads.

use std::sync::Arc;

use automerge::transaction::{CommitOptions, Transaction};
use automerge::{ActorId, AutoCommit, Automerge};
use core_proto::crypto::blake3_hash;
use core_store::{CatalogDoc, DocId, DocState, Store, StoreError};
use futures::StreamExt as _;
use futures::future::BoxFuture;
use samod::storage::{Storage, StorageKey};
use tokio::sync::Notify;

use super::CatalogNode;
use crate::canonical::canonical_view;
use crate::error::CatalogError;
use crate::ids::{DocClass, DocUrl, doc_id_of, samod_id};
use crate::policy::{Access, CatalogPolicy, DocPolicy};
use crate::storage::KvSamodStorage;
use crate::view::{CatalogView, ViewContext, view};
use crate::write::{Genesis, genesis};

/// `doc` with the genesis change of `class` committed at `init.created_at_ms`.
fn genesis_doc(
    mut doc: AutoCommit,
    class: DocClass,
    init: &Genesis,
) -> Result<AutoCommit, CatalogError> {
    genesis(&mut doc, class, init)?;
    doc.commit_with(CommitOptions::default().with_time(init.created_at_ms / 1000));
    Ok(doc)
}

impl<S: Store + 'static> CatalogNode<S> {
    /// Reads the registry from the store and republishes the policy with it.
    ///
    /// # Errors
    ///
    /// A store error.
    pub fn refresh_registry(&self) -> Result<(), StoreError> {
        let docs = self.shared.store.read(|txn| txn.catalog_docs())?;
        let current = self.policy();
        self.set_policy(CatalogPolicy::new(
            current.membership().clone(),
            &docs,
            current.grants().clone(),
        ));
        Ok(())
    }

    /// Creates a catalog document of `class` with its genesis change, registers it, and returns
    /// its URL.
    ///
    /// # Errors
    ///
    /// A schema, store or repository error.
    pub async fn create(&self, class: DocClass, init: &Genesis) -> Result<DocUrl, CatalogError> {
        let mut doc = genesis_doc(AutoCommit::new(), class, init)?;
        let agent = init.agent_id.clone().map(core_proto::AgentId::new);
        self.import(class, agent, Automerge::load(&doc.save())?)
            .await
    }

    /// Registers `url` as `class` and, when this node's store holds no copy of it, stores the
    /// document's genesis change under that id, for a document whose id is fixed before it exists
    /// (the constellation root C1's genesis op names). The change is deterministic (its actor is
    /// derived from the constellation id, its time is `init.created_at_ms`), so a re-run or a
    /// second creator yields the same change and samod merges nothing new.
    ///
    /// # Errors
    ///
    /// A schema or store error.
    pub async fn materialize(
        &self,
        class: DocClass,
        url: &DocUrl,
        init: &Genesis,
    ) -> Result<(), CatalogError> {
        let agent = init.agent_id.clone().map(core_proto::AgentId::new);
        self.register(class, url.doc_id(), agent)?;
        let storage = KvSamodStorage::new(Arc::clone(&self.shared.store));
        let id = samod_id(&url.doc_id());
        if !storage
            .load_range(StorageKey::incremental_prefix(&id))
            .await
            .is_empty()
            || !storage
                .load_range(StorageKey::snapshot_prefix(&id))
                .await
                .is_empty()
        {
            return Ok(());
        }
        let actor =
            blake3_hash(format!("baken.catalog.genesis {}", init.constellation_id).as_bytes());
        let mut doc = genesis_doc(
            AutoCommit::new().with_actor(ActorId::from(&actor[..16])),
            class,
            init,
        )?;
        let Some(head) = doc.get_heads().first().copied() else {
            return Err(CatalogError::Schema("a genesis change has a head".into()));
        };
        storage
            .put(StorageKey::incremental_path(&id, head), doc.save())
            .await;
        Ok(())
    }

    /// Puts an existing document (a notebook, a rollover successor) into the repository under a
    /// fresh id and registers it as `class`.
    ///
    /// # Errors
    ///
    /// A store or repository error.
    pub async fn import(
        &self,
        class: DocClass,
        agent_id: Option<core_proto::AgentId>,
        doc: Automerge,
    ) -> Result<DocUrl, CatalogError> {
        let handle = self
            .shared
            .repo
            .create(doc)
            .await
            .map_err(|_| CatalogError::Stopped)?;
        let id = doc_id_of(handle.document_id())?;
        self.register(class, id, agent_id)?;
        Ok(DocUrl::new(id))
    }

    /// Registers a document the constellation lists (so the gate serves it) and republishes the
    /// policy. A peer then `find`s it.
    ///
    /// # Errors
    ///
    /// A store error.
    pub fn register(
        &self,
        class: DocClass,
        doc_id: DocId,
        agent_id: Option<core_proto::AgentId>,
    ) -> Result<(), CatalogError> {
        let registered = CatalogDoc {
            doc_id,
            class: class.as_str().to_owned(),
            agent_id,
            state: DocState::Live,
            registered_at_ms: (self.shared.clock)(),
        };
        self.shared
            .store
            .write(|txn| txn.register_doc(&registered))?;
        self.refresh_registry()?;
        Ok(())
    }

    /// Asks connected peers for a registered document (after a directory change listed it).
    ///
    /// # Errors
    ///
    /// [`CatalogError::Stopped`].
    pub async fn find(&self, url: &DocUrl) -> Result<Option<samod::DocHandle>, CatalogError> {
        self.shared
            .repo
            .find(samod_id(&url.doc_id()))
            .await
            .map_err(|_| CatalogError::Stopped)
    }

    /// Writes a registered document in one transaction. Refused when this node may only read it.
    ///
    /// # Errors
    ///
    /// [`CatalogError::NotPermitted`], [`CatalogError::UnknownDocument`], or the writer's error.
    pub async fn write<R: Send + 'static>(
        &self,
        url: &DocUrl,
        f: impl FnOnce(&mut Transaction<'_>) -> Result<R, CatalogError> + Send + 'static,
    ) -> Result<R, CatalogError> {
        if self.policy().may(&self.shared.ours, &url.doc_id()) < Access::Write {
            return Err(CatalogError::NotPermitted(url.to_string()));
        }
        let handle = self
            .find(url)
            .await?
            .ok_or_else(|| CatalogError::UnknownDocument(url.to_string()))?;
        let now_s = i64::try_from((self.shared.clock)() / 1000).unwrap_or(i64::MAX);
        tokio::task::spawn_blocking(move || {
            handle.with_document(|doc| {
                let mut tx = doc.transaction();
                crate::write::ensure_live(&tx)?;
                let out = f(&mut tx)?;
                tx.commit_with(CommitOptions::default().with_time(now_s));
                Ok(out)
            })
        })
        .await
        .map_err(|_| CatalogError::Stopped)?
    }

    /// The canonical JSON of a document this node holds.
    ///
    /// # Errors
    ///
    /// [`CatalogError::UnknownDocument`].
    pub async fn canonical(&self, url: &DocUrl) -> Result<serde_json::Value, CatalogError> {
        let handle = self
            .find(url)
            .await?
            .ok_or_else(|| CatalogError::UnknownDocument(url.to_string()))?;
        Ok(handle.with_document(|doc| canonical_view(&*doc)))
    }

    /// The typed view of a registered document.
    ///
    /// # Errors
    ///
    /// [`CatalogError::UnknownDocument`].
    pub async fn view(
        &self,
        url: &DocUrl,
        ctx: &ViewContext<'_>,
    ) -> Result<CatalogView, CatalogError> {
        let class = self
            .policy()
            .class(&url.doc_id())
            .ok_or_else(|| CatalogError::UnknownDocument(url.to_string()))?;
        let root = self.canonical(url).await?;
        Ok(view(class, &root, ctx))
    }

    /// A future that calls `wake` at every change of a document this node holds (a local write or a
    /// merged peer change) and ends when the repository stops; None while the document is not here.
    /// The listener is registered before this returns, so no change made after the call is missed.
    /// Dropping the future drops the listener.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Stopped`].
    pub async fn forward_changes(
        &self,
        url: &DocUrl,
        wake: Arc<Notify>,
    ) -> Result<Option<BoxFuture<'static, ()>>, CatalogError> {
        let Some(handle) = self.find(url).await? else {
            return Ok(None);
        };
        let mut forward: BoxFuture<'static, ()> = Box::pin(async move {
            let mut changes = std::pin::pin!(handle.changes());
            while changes.next().await.is_some() {
                wake.notify_one();
            }
        });
        // The first poll registers the listener; it ends at once only when the repository stopped.
        if futures::poll!(forward.as_mut()).is_ready() {
            return Err(CatalogError::Stopped);
        }
        Ok(Some(forward))
    }

    /// The heads of a document this node holds, hex.
    ///
    /// # Errors
    ///
    /// [`CatalogError::UnknownDocument`].
    pub async fn heads(&self, url: &DocUrl) -> Result<Vec<String>, CatalogError> {
        let handle = self
            .find(url)
            .await?
            .ok_or_else(|| CatalogError::UnknownDocument(url.to_string()))?;
        Ok(handle.with_document(|doc| doc.get_heads().iter().map(ToString::to_string).collect()))
    }
}
