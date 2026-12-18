//! Client branches (catalog-v1 §6.4): the holder of an agent records each fork, edit, rerun and
//! aside a person makes in the agent's session tree. Only the current holder writes; any member
//! reads the tree from its replica of the agent document, found through the constellation
//! directory.

use std::sync::Arc;

use core_catalog::lineage::{BranchRequest, Recorder, branch_node, record_branch};
use core_catalog::model::ActorRef;
use core_catalog::view::AgentView;
use core_catalog::{CatalogError, CatalogView, DocClass, DocUrl, ViewContext};
use core_proto::AgentId;
use core_store::{LogId, Store};

use super::Writer;
use crate::node::{Inner, Node, NodeError};

impl<S: Store + 'static> Inner<S> {
    /// This node's writer for `log_id` while it holds the agent with the grants a holder needs.
    fn branch_writer(&self, log_id: LogId) -> Result<Writer, NodeError> {
        let root = self
            .root_url()
            .ok_or_else(|| NodeError::Refused("no catalog root".into()))?;
        let record = self
            .record(log_id)?
            .filter(|record| record.may_append(&self.id))
            .ok_or_else(|| NodeError::Refused("not the agent's holder".into()))?;
        let writer = Writer {
            root,
            log_id,
            epoch: record.epoch,
            tip: record.tip.hash,
        };
        self.check_writer(writer, root)?;
        Ok(writer)
    }

    /// Whether this node still holds the agent in the epoch it started the write under, with the
    /// grants and root it had. Only indexed reads: this runs under the document lock. A tip that
    /// moved on (a turn appended) does not matter for a branch.
    fn still_holder(&self, writer: Writer, url: DocUrl) -> Result<(), CatalogError> {
        self.authorized_tip(writer, url).map(|_| ())
    }

    /// The agent's session tree from the document its constellation directory lists, registering
    /// the listed documents first so a replica that never held the agent can read it. None while
    /// the directory or the document has not arrived here.
    async fn session_tree(&self, agent: &AgentId) -> Result<Option<AgentView>, NodeError> {
        let Some(root) = self.root_url() else {
            return Ok(None);
        };
        let directory = self.constellation(&root).await?;
        self.register_listed(&directory)?;
        let Some(url) = directory
            .agents
            .get(agent.as_str())
            .and_then(|entry| entry.entry.doc_url.as_deref())
            .and_then(|url| url.parse::<DocUrl>().ok())
        else {
            return Ok(None);
        };
        if self.catalog.find(&url).await?.is_none() {
            return Ok(None);
        }
        match self.catalog.view(&url, &ViewContext::default()).await? {
            CatalogView::Agent(view) if view.agent_id == agent.as_str() => Ok(Some(view)),
            _ => Ok(None),
        }
    }

    async fn record_branch(self: &Arc<Self>, request: BranchRequest) -> Result<bool, NodeError> {
        let agent = AgentId::new(request.agent_id.clone());
        let writer = self.branch_writer(core_log::hashes::log_id(&agent))?;
        let recorder = Recorder {
            by: ActorRef::node(self.id.to_hex()),
            at_ms: i64::try_from(self.clock.wall_ms()).unwrap_or(i64::MAX),
        };
        let child = branch_node(&request, &recorder)?;
        let url = self.agent_doc(writer, &agent).await?;
        let inner = Arc::clone(self);
        Ok(self
            .catalog
            .write(&url, move |tx| {
                inner.still_holder(writer, url)?;
                let canonical = core_catalog::canonical::canonical_view(tx);
                inner.check_header(DocClass::Agent, &canonical)?;
                record_branch(tx, agent.as_str(), &child)
            })
            .await?)
    }
}

impl<S: Store + 'static> Node<S> {
    /// Records a client branch in the agent's session tree. Returns false when the tree already
    /// holds that exact branch.
    ///
    /// # Errors
    ///
    /// [`NodeError::Refused`] unless this node holds the agent with `node.execute` and
    /// `catalog.write`; [`NodeError::Catalog`] for an invalid branch, a value the secrets check
    /// refuses, or a conversation already recorded under another parent or kind.
    pub async fn record_branch(&self, request: BranchRequest) -> Result<bool, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { Box::pin(inner.record_branch(request)).await })
            .await?
    }

    /// The agent's session tree as the constellation directory lists it (catalog-v1 §3.4, after
    /// the §5 conflict rules), or none while it has not reached this node.
    ///
    /// # Errors
    ///
    /// [`NodeError::Catalog`] when the constellation root is not yet available here.
    pub async fn session_tree(&self, agent: &AgentId) -> Result<Option<AgentView>, NodeError> {
        let inner = Arc::clone(&self.inner);
        let agent = agent.clone();
        self.on_node(async move { inner.session_tree(&agent).await })
            .await?
    }
}
