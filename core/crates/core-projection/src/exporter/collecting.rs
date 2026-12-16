//! Compatibility adapter for callers that need a full in-memory batch and folded contents.

use super::{
    BTreeSet, Checkpoint, ConversationId, ExportBatch, GitBackend, Path, PathBuf, Payload,
    ProjectionError, SecretScanner, StateFold, StreamingExporter,
};

/// The collecting exporter for callers that need a full batch and access to folded file bytes.
/// Holders use the same scan through the bounded streaming exporter.
pub struct StoreExporter<G> {
    exporter: StreamingExporter<G>,
    fold: StateFold,
}

impl<G: GitBackend> StoreExporter<G> {
    /// Start with no exported files.
    pub fn new(root: impl Into<PathBuf>, git: G, agent: &str, scanner: SecretScanner) -> Self {
        Self {
            exporter: StreamingExporter::new(root, git, agent, scanner),
            fold: StateFold::new(),
        }
    }

    /// Include a subagent in this log.
    pub fn add_subagent(&mut self, agent: &str) {
        self.exporter.add_subagent(agent);
    }

    /// The agent and its subagents.
    #[must_use]
    pub const fn scope(&self) -> &BTreeSet<String> {
        self.exporter.scope()
    }

    /// The backend root.
    #[must_use]
    pub fn root(&self) -> &Path {
        self.exporter.root()
    }

    /// Start from previously exported canonical payloads.
    ///
    /// # Errors
    ///
    /// The payloads could not be folded.
    pub fn seed<'a>(
        &mut self,
        payloads: impl IntoIterator<Item = &'a Payload>,
    ) -> Result<(), ProjectionError> {
        let payloads: Vec<_> = payloads.into_iter().collect();
        for payload in &payloads {
            self.fold.apply(payload)?;
        }
        self.exporter.seed(payloads)
    }

    /// The file tree and refs as exported.
    #[must_use]
    pub const fn fold(&self) -> &StateFold {
        &self.fold
    }

    /// The latest findings, in checkpoint order.
    #[must_use]
    pub fn findings(&self) -> Vec<String> {
        self.exporter.findings()
    }

    /// Collect a scan. A failed append requires reseeding from the committed log.
    ///
    /// # Errors
    ///
    /// A file or repository could not be read or its payloads failed to fold.
    pub fn scan(&mut self) -> Result<ExportBatch, ProjectionError> {
        let mut staged = self.exporter.scan()?;
        let mut payloads = Vec::new();
        for item in staged.payloads()? {
            let payload = item?;
            self.fold.apply(&payload)?;
            payloads.push(payload);
        }
        Ok(ExportBatch {
            payloads,
            blocked: staged.blocked,
        })
    }

    /// A checkpoint of the exported state.
    #[must_use]
    pub fn checkpoint(
        &self,
        feed_heads: Vec<(ConversationId, u64)>,
        runtime_parity: &str,
    ) -> Checkpoint {
        self.exporter.checkpoint(feed_heads, runtime_parity)
    }
}
