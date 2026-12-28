//! Runtime attachment and local writes while this node holds the agent.
mod sweep;
pub(super) use sweep::SweepJob;

use super::{
    Actor, CHECKPOINT_EVERY_ENTRIES, CHECKPOINT_EVERY_MS, Command, FeedEntry, Holder, NodeError,
    Probe, feed_history, install_intent, pending_fences, target_projection,
};
use crate::host::{AgentRuntime, runtime_env};
use crate::node::lock;
use core_log::payload::{EpochOpen, Payload, Reason};
use core_log::{AgentLog, Pos, SignedEntry};
use core_placement::PlacementRecord;
use core_projection::exporter::StreamingExporter;
use core_projection::lint::SecretScanner;
use core_projection::{BackendWatcher, Change, Gitoxide};
use core_proto::{AgentId, ConversationId, Epoch};
use core_store::{FeedRow, Store};
use std::collections::BTreeSet;
use std::sync::{Arc, Mutex};

const MAX_DIRTY_PATHS: usize = 1024;

#[derive(Default)]
pub(crate) struct Dirty(Mutex<Option<Pending>>);

enum Pending {
    Paths(BTreeSet<String>),
    Full,
}

impl Dirty {
    /// Returns true only when the actor needs a new wakeup.
    fn mark(&self, change: Change) -> bool {
        let mut pending = lock(&self.0);
        let wake = pending.is_none();
        let Pending::Paths(paths) = pending.get_or_insert_with(|| Pending::Paths(BTreeSet::new()))
        else {
            return wake;
        };
        let Change::Paths(new) = change else {
            *pending = Some(Pending::Full);
            return wake;
        };
        for path in new {
            if path.len() > 4096 {
                *pending = Some(Pending::Full);
                break;
            }
            paths.insert(path);
            if paths.len() > MAX_DIRTY_PATHS {
                *pending = Some(Pending::Full);
                break;
            }
        }
        wake
    }
}

#[derive(Default)]
pub(super) struct WatchRetry {
    deadline: u64,
    delay: u64,
}

impl WatchRetry {
    fn ready(&mut self, now: u64, log: core_store::LogId) -> bool {
        if self.delay == 0 {
            eprintln!("backend watcher degraded for {log:?}; using metadata sweeps");
            self.delay = 10_000;
            self.deadline = now + self.delay;
            return false;
        }
        if now < self.deadline {
            return false;
        }
        self.delay = (self.delay * 2).min(300_000);
        self.deadline = now + self.delay;
        true
    }
}

fn start_watcher(
    root: &std::path::Path,
    debounce: std::time::Duration,
    tx: tokio::sync::mpsc::UnboundedSender<Command>,
    dirty: &Arc<Dirty>,
) -> Option<BackendWatcher> {
    let dirty = Arc::clone(dirty);
    BackendWatcher::start(root, debounce, move |change| {
        if dirty.mark(change) {
            let _ = tx.send(Command::Changed(Arc::clone(&dirty)));
        }
    })
    .ok()
}

enum Scan {
    Full,
    Paths(BTreeSet<String>),
}

impl<S: Store + 'static> Actor<S> {
    pub(super) async fn create(&mut self, agent: AgentId) -> Result<Pos, NodeError> {
        self.inner.while_accepting_holdings(|| Ok(()))?;
        self.require_execution()?;
        if let Some(record) = self.record() {
            return self.create_again(&record).await;
        }
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let open = EpochOpen {
            agent_id: Some(agent.clone()),
            reason: Reason::Genesis,
            prior_epoch: None,
            votes: Vec::new(),
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: Some(self.inner.parity.clone()),
            prior_head_seen: None,
            uncertain: Vec::new(),
        };
        let key = Arc::clone(&self.inner.key);
        let ts = self.inner.clock.wall_ms();
        let entry = self.inner.while_accepting_holdings(|| {
            self.inner
                .write_as_executor(|txn| log.genesis(txn, &key, open, ts))
                .map_err(NodeError::from)
        })?;
        self.inner.publish(self.log_id, &[entry]);
        self.agent = Some(agent);
        self.become_holder(None).await
    }

    /// A create for a log this node already has. An earlier create here that wrote the genesis but
    /// failed to take the holder role (the runtime did not start) left only the genesis, with this
    /// node its claimant and nothing holding, moving or probing the agent: this create finishes
    /// it. Any other existing log (held, moving, being probed, or another node's) is refused.
    async fn create_again(&mut self, record: &PlacementRecord) -> Result<Pos, NodeError> {
        let genesis_only_here = record.epoch.claimant == self.me() && record.tip.seq == 0;
        let busy = [
            self.holder.is_some(),
            self.source.is_some(),
            self.target.is_some(),
            self.probe.is_some(),
            self.claim.is_some(),
        ]
        .contains(&true);
        if genesis_only_here && !busy {
            return self.become_holder(None).await;
        }
        Err(NodeError::Refused(format!(
            "agent {} already exists",
            record.agent_id.as_str()
        )))
    }

    /// Takes the holder role over the current canonical line: seeds the exporter with it, starts
    /// the runtime and the watcher, exports anything newer and writes the post-open checkpoint.
    pub(super) async fn become_holder(&mut self, probe: Option<&Probe>) -> Result<Pos, NodeError> {
        if self.holder.is_some() {
            return Err(NodeError::Refused("runtime already attached".into()));
        }
        let record = self
            .record()
            .filter(|record| record.may_append(&self.me()))
            .ok_or_else(|| NodeError::Refused("no placement".into()))?;
        if install_intent::pending(self.inner.store.as_ref(), self.log_id)? {
            return Err(NodeError::Refused("backend install pending".into()));
        }
        let bindings = self.inner.store.bindings().bindings()?;
        let runtime = AgentRuntime {
            agent_id: record.agent_id.clone(),
            backend_dir: self.inner.config.backend_dir.clone(),
            hooks_dir: self.inner.hooks_dir()?,
            env: runtime_env(&self.inner.config.backend_dir, &bindings),
        };
        let inner = Arc::clone(&self.inner);
        let tx = self.tx.clone();
        let subagents = self.subagents.clone();
        let hooks_dir = runtime.hooks_dir.clone();
        let holder = self
            .inner
            .backend_jobs
            .spawn(move || {
                let Some(seed) = feed_history::HolderSeed::recover(&inner, &record)? else {
                    return Ok(None);
                };
                let bindings = bindings.into_iter().map(|(_, value)| value);
                let backend = &inner.config.backend_dir;
                target_projection::ensure_dir(backend)
                    .map_err(|e| NodeError::Refused(e.to_string()))?;
                let mut exporter = StreamingExporter::new(
                    backend,
                    Gitoxide,
                    record.agent_id.as_str(),
                    SecretScanner::new(bindings),
                );
                for sub in &subagents {
                    exporter.add_subagent(sub.as_str());
                }
                exporter.seed(seed.payloads.iter())?;
                let dirty = Arc::new(Dirty::default());
                let watcher = start_watcher(backend, inner.config.watch_debounce, tx, &dirty);
                target_projection::ensure_dir(&hooks_dir)
                    .map_err(|e| NodeError::Refused(e.to_string()))?;
                let sweep = SweepJob::new(backend, exporter.scope(), inner.clock.mono_ms());
                Ok::<_, NodeError>(Some(Holder {
                    exporter: Arc::new(Mutex::new(exporter)),
                    exporter_out_of_step: false,
                    epoch: record.epoch,
                    feed_heads: seed.feed_heads,
                    since_checkpoint: 0,
                    checkpoint_due_ms: None,
                    sweep,
                    dirty,
                    watcher,
                    watch_retry: WatchRetry::default(),
                }))
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        let Some(holder) = holder else {
            self.set_install_wait(true);
            return Err(NodeError::Refused("holder awaiting payload".into()));
        };
        self.activate_holder(holder, &runtime, probe).await
    }

    async fn activate_holder(
        &mut self,
        holder: Holder,
        runtime: &AgentRuntime,
        probe: Option<&Probe>,
    ) -> Result<Pos, NodeError> {
        let epoch = holder.epoch;
        self.require_execution()?;
        self.attach_runtime(runtime, epoch, probe).await?;
        self.holder = Some(holder);
        if let Err(error) = self.require_execution() {
            self.fence_holder().await;
            return Err(error);
        }
        let checkpoint = self.write_checkpoint().await;
        if checkpoint.is_ok() {
            self.inner.set_serving(self.log_id, Some(epoch));
            self.inner.copy_placement(self.log_id);
        } else {
            self.stop_holding().await;
        }
        checkpoint
    }

    /// Lost startup evidence can be refreshed. A changed writer, revoked grant or
    /// failed placement read cannot authorize a retry of this attachment.
    async fn attach_runtime(
        &mut self,
        runtime: &AgentRuntime,
        epoch: Epoch,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        self.require_start_authority(epoch, probe)?;
        if probe.is_some_and(|p| !self.still_admitted(p)) {
            self.retry_start(epoch, probe);
            return Err(NodeError::Refused("startup evidence changed".into()));
        }
        self.inner.host.start(runtime).await?;
        if let Err(error) = self.require_start_authority(epoch, probe) {
            let _ = self.inner.host.stop(&runtime.agent_id).await;
            return Err(error);
        }
        if probe.is_some_and(|p| !self.still_admitted(p)) {
            self.detach_for_retry(&runtime.agent_id, epoch, probe).await;
            return Err(NodeError::Refused("startup evidence changed".into()));
        }
        Ok(())
    }

    pub(super) async fn stop_holding(&mut self) {
        self.inner.set_serving(self.log_id, None);
        self.pending_fences = pending_fences::PendingFences::default();
        if self.holder.take().is_some()
            && let Some(agent) = self.agent.clone()
        {
            let _ = self.inner.host.stop(&agent).await;
        }
    }

    async fn append(
        &mut self,
        write: impl FnOnce(
            &mut dyn core_store::Txn,
            &AgentLog<'_, crate::membership::LiveJudge>,
            &core_proto::crypto::NodeKey,
            u64,
        ) -> Result<Vec<SignedEntry>, NodeError>
        + Send
        + 'static,
    ) -> Result<Vec<SignedEntry>, NodeError> {
        let inner = Arc::clone(&self.inner);
        let log_id = self.log_id;
        let entries = self
            .inner
            .backend_jobs
            .spawn(move || {
                let judge = inner.judge();
                let log = AgentLog::new(log_id, &judge);
                let ts = inner.clock.wall_ms();
                inner.write_as_executor(|txn| write(txn, &log, &inner.key, ts))
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        self.inner.publish(self.log_id, &entries);
        if let Some(holder) = &mut self.holder {
            holder.since_checkpoint += entries.len() as u64;
            holder
                .checkpoint_due_ms
                .get_or_insert(self.inner.clock.mono_ms() + CHECKPOINT_EVERY_MS);
        }
        Ok(entries)
    }

    fn tip(&mut self) -> Result<Pos, NodeError> {
        self.record()
            .map(|r| r.tip)
            .ok_or_else(|| NodeError::Refused("no placement".into()))
    }

    pub(super) async fn flush(&mut self) -> Result<Pos, NodeError> {
        self.reconcile(Scan::Full).await?;
        if self.checkpoint_due() {
            return self.checkpoint_now().await;
        }
        self.tip()
    }

    pub(super) async fn flush_dirty(&mut self, dirty: &Arc<Dirty>) {
        if !self
            .holder
            .as_ref()
            .is_some_and(|h| Arc::ptr_eq(&h.dirty, dirty))
        {
            return;
        }
        if self.reconcile_pending().await.is_ok() && self.checkpoint_due() {
            let _ = self.checkpoint_now().await;
        }
    }

    async fn reconcile_pending(&mut self) -> Result<(), NodeError> {
        self.require_execution()?;
        let holder = self.holder.as_ref().ok_or(NodeError::Stopped)?;
        let pending = lock(&holder.dirty.0).take();
        let full = holder.exporter_out_of_step || lock(&holder.exporter).needs_full_scan();
        let result = match pending {
            Some(Pending::Paths(paths)) if !full => {
                if self.reconcile(Scan::Paths(paths)).await.is_ok() {
                    return Ok(());
                }
                self.reconcile(Scan::Full).await
            }
            None if !full => return Ok(()),
            _ => self.reconcile(Scan::Full).await,
        };
        // The paths are consumed even if reconciliation failed before starting a job.
        if result.is_err()
            && let Some(holder) = &self.holder
        {
            lock(&holder.exporter).require_full_scan();
        }
        result.map(|_| ())
    }

    async fn reconcile(&mut self, scan: Scan) -> Result<Pos, NodeError> {
        let exporter = self.prepare_export().await?;
        let staged = self
            .inner
            .backend_jobs
            .spawn(move || match scan {
                Scan::Paths(paths) => lock(&exporter).scan_paths(&paths),
                Scan::Full => lock(&exporter).scan(),
            })?
            .await
            .map_err(|_| NodeError::Stopped)
            .and_then(|batch| batch.map_err(NodeError::from));
        match staged {
            Ok(batch) => self.commit_export(batch).await,
            Err(error) => {
                self.reseed().await?;
                Err(error)
            }
        }
    }

    async fn commit_export(
        &mut self,
        mut batch: core_projection::exporter::StagedBatch,
    ) -> Result<Pos, NodeError> {
        self.require_execution()?;
        if !batch.is_empty() {
            let result = self
                .append(move |txn, log, key, ts| {
                    batch
                        .payloads()?
                        .map(|payload| Ok(log.append(txn, key, &payload?, ts)?))
                        .collect()
                })
                .await;
            if let Err(error) = result {
                self.reseed().await?;
                return Err(error);
            }
        }
        if let Some(holder) = &mut self.holder {
            holder.exporter_out_of_step = false;
        }
        self.tip()
    }

    pub(super) async fn poll_backend(&mut self) {
        let now = self.now();
        if let Some(holder) = &mut self.holder {
            let exporter = Arc::clone(&holder.exporter);
            let dirty = Arc::clone(&holder.dirty);
            let tx = self.tx.clone();
            holder.sweep.poll(now, |state| {
                let _ = self.inner.backend_jobs.spawn(move || {
                    let scope = lock(&exporter).scope().clone();
                    let paths = state.observe(&scope);
                    if !paths.is_empty() && dirty.mark(Change::Paths(paths)) {
                        let _ = tx.send(Command::Changed(dirty));
                    }
                });
            });
        }
        if self.restart_watcher(now).await {
            let _ = self.reconcile_pending().await;
        }
    }

    async fn restart_watcher(&mut self, now: u64) -> bool {
        let Some(holder) = &mut self.holder else {
            return false;
        };
        if holder
            .watcher
            .as_ref()
            .is_some_and(BackendWatcher::is_healthy)
        {
            return false;
        }
        if !holder.watch_retry.ready(now, self.log_id) {
            return false;
        }
        holder.watcher = None;
        let root = self.inner.config.backend_dir.clone();
        let debounce = self.inner.config.watch_debounce;
        let tx = self.tx.clone();
        let dirty = Arc::clone(&holder.dirty);
        let Ok(job) = self
            .inner
            .backend_jobs
            .spawn(move || start_watcher(&root, debounce, tx, &dirty))
        else {
            return false;
        };
        let Ok(Some(watcher)) = job.await else {
            return false;
        };
        holder.watcher = Some(watcher);
        holder.watch_retry = WatchRetry::default();
        lock(&holder.exporter).require_full_scan();
        true
    }

    pub(super) fn checkpoint_due(&self) -> bool {
        self.holder.as_ref().is_some_and(|h| {
            h.since_checkpoint >= CHECKPOINT_EVERY_ENTRIES
                || h.checkpoint_due_ms.is_some_and(|t| t <= self.now())
        })
    }

    pub(super) async fn periodic_checkpoint(&mut self) -> Result<Pos, NodeError> {
        self.reconcile_pending().await?;
        // E4 describes the signed fold, not the latest disk state. Events still
        // in the debounce queue remain pending for the next export; findings
        // describe the most recent reconciliation of each part of the scope.
        self.checkpoint_now().await
    }

    async fn prepare_export(
        &mut self,
    ) -> Result<Arc<Mutex<StreamingExporter<Gitoxide>>>, NodeError> {
        self.require_execution()?;
        if self.holder.as_ref().is_some_and(|h| h.exporter_out_of_step) {
            self.reseed().await?;
            self.require_execution()?;
        }
        let holder = self
            .holder
            .as_mut()
            .ok_or_else(|| NodeError::Refused("not_holder".into()))?;
        // A scan can update stamps before its batch commits, including if its job is lost.
        holder.exporter_out_of_step = true;
        Ok(Arc::clone(&holder.exporter))
    }

    async fn reseed(&mut self) -> Result<(), NodeError> {
        let holder = self.holder.as_mut().ok_or(NodeError::Stopped)?;
        let agent = self.agent.clone().ok_or(NodeError::Stopped)?;
        let current_exporter = Arc::clone(&holder.exporter);
        let inner = Arc::clone(&self.inner);
        let log_id = self.log_id;
        self.inner
            .backend_jobs
            .spawn(move || {
                let line = inner.canonical(log_id, None)?;
                let mut current = lock(&current_exporter);
                let backend = current.root().to_path_buf();
                let scope = current.scope().clone();
                let bindings = inner.store.bindings().bindings()?;
                let mut exporter = StreamingExporter::new(
                    &backend,
                    Gitoxide,
                    agent.as_str(),
                    SecretScanner::new(bindings.into_iter().map(|(_, value)| value)),
                );
                for agent in scope {
                    exporter.add_subagent(&agent);
                }
                exporter.seed(line.iter().map(|(_, p)| p))?;
                *current = exporter;
                Ok::<_, NodeError>(())
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        holder.exporter_out_of_step = false;
        Ok(())
    }

    /// RH-7b: after the host's idle fence, include working tree edits in the exported refs.
    /// A regular periodic checkpoint never commits a live turn's unfinished edits.
    pub(super) async fn move_checkpoint(&mut self) -> Result<Pos, NodeError> {
        let holder = self.holder.as_ref().ok_or(NodeError::Stopped)?;
        let (root, scope) = {
            let exporter = lock(&holder.exporter);
            (exporter.root().to_path_buf(), exporter.scope().clone())
        };
        let node = self.me();
        let seconds = self.inner.clock.wall_ms() / 1000;
        let job = self
            .inner
            .backend_jobs
            .spawn(move || checkpoint_scope_memory(&root, scope, node.as_bytes(), seconds))?;
        job.await.map_err(|_| NodeError::Stopped)??;
        self.write_checkpoint().await
    }

    pub(super) async fn write_checkpoint(&mut self) -> Result<Pos, NodeError> {
        self.reconcile(Scan::Full).await?;
        self.checkpoint_now().await
    }

    async fn checkpoint_now(&mut self) -> Result<Pos, NodeError> {
        let Some(holder) = &self.holder else {
            return Err(NodeError::Refused("not_holder".into()));
        };
        if holder.exporter_out_of_step {
            return Err(NodeError::Refused("exporter out of step with log".into()));
        }
        let heads: Vec<(ConversationId, u64)> = holder
            .feed_heads
            .iter()
            .map(|(c, s)| (c.clone(), *s))
            .collect();
        let checkpoint = lock(&holder.exporter).checkpoint(heads, &self.inner.parity);
        let entries = self
            .append(move |txn, log, key, ts| {
                Ok(vec![log.append(
                    txn,
                    key,
                    &Payload::Checkpoint(checkpoint),
                    ts,
                )?])
            })
            .await?;
        if let Some(holder) = &mut self.holder {
            holder.since_checkpoint = 0;
            holder.checkpoint_due_ms = None;
        }
        let entry = entries.first().ok_or(NodeError::Stopped)?;
        Ok(Pos {
            seq: entry.header().seq,
            hash: entry.hash(),
        })
    }

    pub(super) async fn append_feed(&mut self, feed: FeedEntry) -> Result<u64, NodeError> {
        let Some(holder) = &self.holder else {
            return Err(NodeError::Refused("not_holder".into()));
        };
        let signed_head = holder
            .feed_heads
            .get(&feed.conversation_id)
            .copied()
            .unwrap_or(0);
        let inner = Arc::clone(&self.inner);
        let log_id = self.log_id;
        let conversation = feed.conversation_id.clone();
        let (entry, seq) = self
            .inner
            .backend_jobs
            .spawn(move || {
                let judge = inner.judge();
                let log = AgentLog::new(log_id, &judge);
                let key = &inner.key;
                let ts = inner.clock.wall_ms();
                inner.write_as_executor(|txn| {
                    // The index may have lost a row to retention. It must never advance
                    // beyond the signed history of the writer we attached.
                    if txn
                        .feed_head(&feed.conversation_id)?
                        .is_some_and(|head| head > signed_head)
                    {
                        return Err(NodeError::Refused(
                            "feed index ahead of signed history".into(),
                        ));
                    }
                    let seq = signed_head
                        .checked_add(1)
                        .ok_or_else(|| NodeError::Refused("feed sequence exhausted".into()))?;
                    let payload = Payload::FeedAppend {
                        conversation_id: feed.conversation_id.clone(),
                        feed_seq: seq,
                        turn: feed.turn.clone(),
                        entry_kind: feed.kind.clone(),
                        entry: feed.entry.clone(),
                        replaces_feed_seq: feed.replaces_feed_seq,
                    };
                    let entry = log.append(txn, key, &payload, ts)?;
                    txn.put_feed_row(&FeedRow {
                        conversation_id: feed.conversation_id.clone(),
                        feed_seq: seq,
                        entry_hash: entry.hash(),
                    })?;
                    Ok::<_, NodeError>((entry, seq))
                })
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        self.inner
            .publish(self.log_id, std::slice::from_ref(&entry));
        if let Some(holder) = &mut self.holder {
            holder.feed_heads.insert(conversation, seq);
            holder.since_checkpoint += 1;
            holder
                .checkpoint_due_ms
                .get_or_insert(self.inner.clock.mono_ms() + CHECKPOINT_EVERY_MS);
        }
        Ok(seq)
    }
}

// As before, the working tree can change between this check and the commit.
fn checkpoint_scope_memory(
    root: &std::path::Path,
    scope: BTreeSet<String>,
    node: &[u8; 32],
    seconds: u64,
) -> Result<(), core_projection::ProjectionError> {
    use core_projection::{GitBackend as _, ProjectionError, layout};

    let mut repos = Vec::new();
    for agent in scope {
        if let Some(repo) = layout::checked_memory_repo(root, &agent)? {
            if let Some(reason) = Gitoxide.check_move_memory(&repo)? {
                return Err(ProjectionError::MemoryMoveRefused(format!(
                    "memory checkpoint for agent {agent}: {reason}"
                )));
            }
            repos.push(repo);
        }
    }
    for repo in repos {
        Gitoxide.commit_memory(&repo, node, seconds)?;
    }
    Ok(())
}

#[cfg(test)]
#[path = "move_memory_tests.rs"]
mod move_memory_tests;

#[cfg(test)]
mod dirty_tests {
    use super::*;

    #[test]
    fn watcher_coalesces_wakes_and_overflow_requires_full_scan() {
        let dirty = Dirty::default();
        assert!(dirty.mark(Change::Paths(vec!["one".into()])));
        assert!(!dirty.mark(Change::Paths(vec!["one".into(), "two".into()])));
        assert!(matches!(lock(&dirty.0).take(), Some(Pending::Paths(paths)) if paths.len() == 2));
        assert!(dirty.mark(Change::Paths(
            (0..=MAX_DIRTY_PATHS).map(|n| n.to_string()).collect()
        )));
        assert!(!dirty.mark(Change::Paths(vec!["later".into()])));
        assert!(matches!(lock(&dirty.0).take(), Some(Pending::Full)));
        assert!(dirty.mark(Change::Rescan));
        assert!(matches!(lock(&dirty.0).take(), Some(Pending::Full)));
    }
}
