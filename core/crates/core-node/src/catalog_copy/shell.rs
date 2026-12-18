//! The shell-state v1 and pins v1 wire over the catalog shell document (catalog-v1 §6.5). Only the
//! genesis node writes the shell (§4), so a host whose core is that node keeps both documents in the
//! catalog with the v1 compare-and-set semantics exactly; any member reads them from its replica.

use std::sync::Arc;

use core_catalog::shell_v1::{self, Asker, PinsRequest, Proposal};
use core_catalog::{CatalogView, ViewContext};
use core_store::Store;
use serde_json::Value;

use crate::node::{Inner, Node, NodeError};

/// The outcome of a v1 write.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ShellWrite {
    /// Accepted: the v1 document (`shell.state.*`) or list (`pins.*`) after it, and whether it
    /// changed anything (and so is pushed).
    Applied {
        /// The v1 document after the write.
        document: Value,
        /// Whether the write changed anything.
        changed: bool,
    },
    /// Refused with a v1 code; nothing was written.
    Refused(shell_v1::Refusal),
}

impl ShellWrite {
    fn of(result: Result<(Value, bool), core_catalog::CatalogError>) -> Result<Self, NodeError> {
        match result {
            Ok((document, changed)) => Ok(Self::Applied { document, changed }),
            Err(error) => shell_v1::Refusal::of(&error)
                .map(Self::Refused)
                .ok_or_else(|| error.into()),
        }
    }
}

impl<S: Store + 'static> Inner<S> {
    /// The shell for a v1 write, refused unless this node is the shell's only writer (§4).
    async fn writer_shell(&self) -> Result<core_catalog::DocUrl, NodeError> {
        if self.membership.view().genesis_issuer() != Some(self.id) {
            return Err(NodeError::Refused(
                "only the genesis node writes the shell".into(),
            ));
        }
        self.shell_url().await
    }

    fn asker(&self, client_id: String) -> Asker {
        Asker {
            node_id: self.id.to_hex(),
            client_id,
            at_ms: i64::try_from(self.clock.wall_ms()).unwrap_or(i64::MAX),
        }
    }

    /// The shell as this node's replica holds it; any member may read it.
    async fn shell_view(&self) -> Result<core_catalog::view::ShellView, NodeError> {
        let root = self
            .root_url()
            .ok_or_else(|| NodeError::Refused("no catalog root".into()))?;
        let directory = self.shell_directory(&root).await?;
        let url: core_catalog::DocUrl = directory
            .shell_doc
            .as_deref()
            .ok_or_else(|| NodeError::Refused("no shell document".into()))?
            .parse()?;
        self.register_listed(&directory)?;
        match self.catalog.view(&url, &ViewContext::default()).await? {
            CatalogView::Shell(view) => Ok(view),
            _ => Err(NodeError::Refused("not a shell document".into())),
        }
    }
}

impl<S: Store + 'static> Node<S> {
    /// The shell-state v1 document from this node's replica of the shell.
    ///
    /// # Errors
    ///
    /// [`NodeError::Refused`] before the shell document exists or when it is not one this build
    /// writes; catalog failures.
    pub async fn shell_state(&self) -> Result<Value, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { Ok(shell_v1::shell_state_document(&inner.shell_view().await?)) })
            .await?
    }

    /// The pins v1 list from this node's replica of the shell.
    ///
    /// # Errors
    ///
    /// As [`Node::shell_state`].
    pub async fn shell_pins(&self) -> Result<Value, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { Ok(shell_v1::pins_document(&inner.shell_view().await?)) })
            .await?
    }

    /// Applies a `shell.state.propose` for `client_id`, all or none.
    ///
    /// # Errors
    ///
    /// [`NodeError::Catalog`] for a value the secrets and paths check refuses;
    /// [`NodeError::Refused`] off the shell's writer or before the shell exists.
    pub async fn propose_shell(
        &self,
        proposal: Proposal,
        client_id: String,
    ) -> Result<ShellWrite, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move {
            let url = inner.writer_shell().await?;
            let asker = inner.asker(client_id);
            ShellWrite::of(
                inner
                    .catalog
                    .write(&url, move |tx| shell_v1::propose(tx, &proposal, &asker))
                    .await,
            )
        })
        .await?
    }

    /// Replaces the pinned agents for `client_id` when the expected revision is current.
    ///
    /// # Errors
    ///
    /// As [`Node::propose_shell`].
    pub async fn set_pins(
        &self,
        request: PinsRequest,
        client_id: String,
    ) -> Result<ShellWrite, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move {
            let url = inner.writer_shell().await?;
            let asker = inner.asker(client_id);
            ShellWrite::of(
                inner
                    .catalog
                    .write(&url, move |tx| shell_v1::set_pins(tx, &request, &asker))
                    .await,
            )
        })
        .await?
    }
}
