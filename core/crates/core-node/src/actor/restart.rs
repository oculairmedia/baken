//! Restart crash table, inventory admission and runtime attachment retries.
use super::{Actor, NodeError, SourceMove, install_intent, target_projection};
use core_log::Pos;
use core_membership::Capability;
use core_placement::failover::{StartupProbe, may_resume, self_fenced};
use core_placement::pipeline::{MoveSource, TargetEvent, recover_source, recover_target};
use core_placement::{PlacementRecord, SourceRecovery, TargetRecovery};
use core_projection::Materialized;
use core_proto::{AgentId, Epoch};
use core_store::Store;
use std::path::PathBuf;
use std::sync::Arc;

/// A restarted node's startup probe (C1 §5.6): it may resume, or open a sealed-to epoch, once
/// peers answered (a majority of voters with a quorum) or, with no answer, when `resume_alone`.
pub(super) struct Probe {
    started_ms: u64,
    deadline_ms: u64,
    retry: Option<StartRetry>,
}

impl Probe {
    // Reading the marker may block. Keep the watch and any remaining retry
    // budget until the read succeeds and the inventory is still current.
    fn take_for_resume(
        slot: &mut Option<Self>,
        marker: Result<bool, NodeError>,
        current: bool,
    ) -> Option<(Self, bool)> {
        let pending = marker.ok()?;
        if !current {
            return None;
        }
        Some((slot.take()?, pending))
    }
}

// The backend has already been installed. Retry only acquiring the runtime, never the install or an input.
const START_DELAYS_MS: &[u64] = &[1_000, 2_000, 4_000];

#[derive(Clone, Copy)]
struct StartRetry {
    epoch: Epoch,
    due_ms: u64,
    remaining: &'static [u64],
}

#[derive(Default)]
pub(super) struct InstallRetry {
    due: u64,
    delay: u64,
}

impl InstallRetry {
    pub(super) fn ready(&self, now: u64) -> bool {
        now >= self.due
    }
    fn failed(&mut self, now: u64) {
        self.delay = (self.delay * 2).clamp(5_000, 300_000);
        self.due = now.saturating_add(self.delay);
    }
}

impl<S: Store + 'static> Actor<S> {
    pub(super) fn require_start_authority(
        &self,
        epoch: Epoch,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        let current = self.inner.record(self.log_id)?;
        let view = self.inner.membership.view();
        let owns_epoch = current.is_some_and(|r| r.epoch == epoch && r.may_append(&self.me()));
        let superseded = probe
            .and_then(|p| p.retry)
            .is_some_and(|retry| retry.epoch != epoch);
        let authorized = view.has_capability(&self.me(), Capability::NODE_EXECUTE) && owns_epoch;
        if !authorized || superseded {
            return Err(NodeError::Refused(
                "holder superseded during startup".into(),
            ));
        }
        Ok(())
    }

    /// Start only after the claimed backend is installed, verified and marked complete.
    pub(super) async fn install_pending(
        &mut self,
        prepared: Option<Materialized>,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        if !self.install_retry.ready(self.now()) {
            self.defer_install();
            return Err(NodeError::Refused("backend install retry pending".into()));
        }
        // A live move can reach installation without a restart probe. Capture any
        // inventory that arrives during the install, attach or failed detach.
        self.inner.watch_recovery(self.log_id, self.now());
        // A live takeover can overtake a parked retry for an earlier epoch.
        // Keep its inventory bounds, but retire the old retry before any install
        // or attach. It must never restart the new writer after a failed detach.
        let superseded = self.probe.take().map(|mut old| {
            old.retry = None;
            old
        });
        let started = std::time::Instant::now();
        let node = self.inner.id.to_hex();
        let agent = self.agent.as_ref().map(|id| id.as_str().to_owned());
        eprintln!(
            "{}",
            serde_json::json!({"event":"install_start","node":node,"agent_id":agent,"prepared":prepared.is_some()})
        );
        let result = self
            .install_and_start(prepared, probe.or(superseded.as_ref()))
            .await;
        eprintln!(
            "{}",
            serde_json::json!({
                "event": "install_end", "node": node, "agent_id": agent,
                "elapsed_ms": started.elapsed().as_millis(), "ok": result.is_ok(),
                "awaiting_blob": self.awaiting_install_blob,
            })
        );
        if result.is_err() && self.install_retry_needed() {
            self.defer_install();
            self.install_retry.failed(self.now());
        } else if result.is_ok() {
            self.install_retry = InstallRetry::default();
        }
        self.end_watch_unless_retrying();
        result
    }

    fn defer_install(&mut self) {
        self.pending_install = true;
        // Preserve the public recovery fence without arming blob-wait resumption.
        self.inner.set_install_wait(self.log_id, true);
    }

    fn install_retry_needed(&self) -> bool {
        !self.awaiting_install_blob
            && self.late_retry_ms.is_none()
            && install_intent::pending(self.inner.store.as_ref(), self.log_id).unwrap_or(true)
    }

    fn end_watch_unless_retrying(&self) {
        if self.probe.is_none() && !self.awaiting_install_blob {
            self.inner.finish_recovery(self.log_id);
        }
    }

    async fn install_and_start(
        &mut self,
        prepared: Option<Materialized>,
        probe: Option<&Probe>,
    ) -> Result<(), NodeError> {
        let staging = self.staging_dir();
        let inner = Arc::clone(&self.inner);
        let log_id = self.log_id;
        self.set_install_wait(false);
        if self.inner.replication.late_failure(log_id)
            && self.late_retry_ms.is_some_and(|due| self.now() < due)
        {
            self.defer_install();
            return Err(NodeError::Refused(
                "late-write recovery retry pending".into(),
            ));
        }
        if let Err(error) = self.keep_late_writes().await {
            self.defer_install();
            return Err(error);
        }
        let subagents = self.subagents.clone();
        let queued = std::time::Instant::now();
        let installed = self
            .inner
            .backend_jobs
            .spawn(move || {
                let started = std::time::Instant::now();
                let node = inner.id.to_hex();
                let log = hex::encode(log_id.as_bytes());
                let event = serde_json::json!({
                    "event": "backend_install_start", "node": node, "log": log,
                    "queue_ms": queued.elapsed().as_millis(),
                });
                eprintln!("{event}");
                let result = target_projection::install_pending(
                    &inner, log_id, &staging, prepared, &subagents,
                );
                let event = serde_json::json!({
                    "event": "backend_install_end", "node": node, "log": log,
                    "elapsed_ms": started.elapsed().as_millis(), "ok": result.is_ok(),
                });
                eprintln!("{event}");
                result
            })?
            .await
            .map_err(|_| NodeError::Stopped)??;
        if !installed {
            self.set_install_wait(true);
            return Err(NodeError::Refused("install awaiting payload".into()));
        }
        self.start_installed(probe).await
    }

    /// A host failure after the install transaction must not require restarting the whole node.
    /// A failed detach leaves the runtime's ownership uncertain, so never retry it automatically.
    async fn start_installed(&mut self, probe: Option<&Probe>) -> Result<(), NodeError> {
        let record = self
            .record()
            .ok_or_else(|| NodeError::Refused("no placement".into()))?;
        let result = self.become_holder(probe).await.map(|_| ());
        if matches!(result, Err(NodeError::Runtime(_))) {
            self.detach_for_retry(&record.agent_id, record.epoch, probe)
                .await;
        }
        result
    }

    pub(super) async fn detach_for_retry(
        &mut self,
        agent: &AgentId,
        epoch: Epoch,
        probe: Option<&Probe>,
    ) {
        if matches!(
            self.inner.host.stop(agent).await,
            Ok(()) | Err(crate::host::RuntimeError::NotRunning)
        ) {
            self.retry_start(epoch, probe);
        }
    }

    pub(super) fn retry_start(&mut self, epoch: Epoch, probe: Option<&Probe>) {
        let delays = probe
            .and_then(|p| p.retry)
            .map_or(START_DELAYS_MS, |retry| retry.remaining);
        if let Some((&delay, remaining)) = delays.split_first()
            && self.require_start_authority(epoch, probe).is_ok()
        {
            self.probe_with_retry(Some(StartRetry {
                epoch,
                due_ms: self.now().saturating_add(delay),
                remaining,
            }));
        }
    }

    // ----- restart: the crash table and the startup probe -----

    /// After a restart, from the log alone (C1 §5.5 crash table): a source that sealed keeps
    /// resending `commit` and never writes again; a holder of record, or a target whose seal has
    /// no open yet, first runs the startup probe; anything else discards stale staging and waits
    /// for replication.
    pub(super) async fn resume(&mut self) {
        self.resume_due = None;
        match self.inner.record(self.log_id) {
            Ok(Some(record)) => {
                self.agent.get_or_insert_with(|| record.agent_id.clone());
                self.resume_record(record).await;
            }
            Ok(None) => {}
            Err(_) => self.defer_resume(),
        }
        if self.resume_due.is_none() && self.probe.is_none() {
            self.inner.finish_recovery(self.log_id);
        }
    }

    fn defer_resume(&mut self) {
        self.resume_due = Some(self.now().saturating_add(1_000));
    }

    async fn resume_record(&mut self, record: PlacementRecord) {
        let me = self.me();
        // Resume placement first. Background recovery runs after startup on an actor
        // tick; installation always performs its own synchronous check.
        if record.epoch.claimant != me
            || matches!(record.state, core_store::PlacementState::SealedTo(_))
        {
            self.late_retry_ms = Some(self.now().saturating_add(500));
        }
        match recover_source(&record, &me) {
            SourceRecovery::ResendCommit { to, seal } => {
                self.resend_commit(&record, to, seal).await;
            }
            SourceRecovery::ResumeAfterStartupCheck => self.start_probe(),
            SourceRecovery::NotHolder => match recover_target(&record, &me) {
                TargetRecovery::WriteOpen { .. } | TargetRecovery::ResumeAfterStartupCheck => {
                    self.start_probe();
                }
                TargetRecovery::Nothing => {
                    target_projection::discard_stage(&self.inner.backend_jobs, self.staging_dir())
                        .await;
                }
            },
        }
    }

    pub(super) fn staging_dir(&self) -> PathBuf {
        self.inner
            .config
            .data_dir
            .join("staging")
            .join(hex::encode(self.log_id.as_bytes()))
    }

    /// A source restarted after its seal: committed, resending `commit` to the target until its
    /// `epoch_open` (or any higher epoch) is seen.
    async fn resend_commit(&mut self, record: &PlacementRecord, to: Epoch, seal: Pos) {
        let (machine, actions) = MoveSource::resume_committed(
            record,
            to,
            seal,
            core_log::allowlist::STORE_FORMAT,
            self.inner.parity.clone(),
            self.now(),
        );
        let Ok(id) = core_placement::wire::MoveId::for_source(
            self.inner.store.as_ref(),
            self.log_id,
            to,
            true,
        ) else {
            // Re-read placement after the pause: the target may already have opened.
            self.defer_resume();
            return;
        };
        self.inner.note_move(to.claimant, self.log_id);
        self.source = Some(SourceMove {
            probe_at: self
                .now()
                .saturating_add(core_placement::pipeline::COMMIT_RESEND_MS),
            id,
            machine,
            refusal_detail: Vec::new(),
            target: to.claimant,
            reply: None,
        });
        for action in actions {
            let _ = self.perform_source(action).await;
        }
    }

    pub(super) fn start_probe(&mut self) {
        self.probe_with_retry(None);
    }

    fn probe_with_retry(&mut self, retry: Option<StartRetry>) {
        let now = self.now();
        let started_ms = self.inner.watch_recovery(self.log_id, now);
        let window = u64::try_from(self.inner.config.startup_probe.as_millis()).unwrap_or(u64::MAX);
        self.probe = Some(Probe {
            started_ms,
            deadline_ms: now.saturating_add(window),
            retry,
        });
    }

    /// A stream proves liveness immediately, but a returning writer also needs to know
    /// whether the peer has already recorded a successor. Never time out past that evidence.
    fn probe_outcome(&self, probe: &Probe) -> Option<(StartupProbe, u64)> {
        let view = self.inner.membership.view();
        let policy = view.policy();
        let me = self.me();
        let now = self.now();
        let mut evidence = self.inner.startup.evidence(
            self.log_id,
            &view,
            probe.started_ms,
            probe.retry.is_some(),
        )?;
        let answered = if policy.quorum.is_some() {
            self.quorum_answer(policy, &mut evidence.answers, now)
        } else {
            evidence
                .answers
                .keys()
                .any(|node| *node != me && view.has_capability(node, Capability::STORE))
                .then_some(StartupProbe::PeerAnswered)
        };
        let outcome = answered.or((now >= probe.deadline_ms).then_some(StartupProbe::NoAnswer))?;
        if !evidence.targets.is_empty() {
            let local = self.inner.record(self.log_id).ok()??;
            for target in evidence.targets {
                if !target.covered(&local, |pos| self.contains_tip(local.epoch, pos)) {
                    return None;
                }
            }
        }
        Some((outcome, evidence.revision))
    }

    fn quorum_answer(
        &self,
        policy: &core_membership::policy::FailoverPolicy,
        answers: &mut std::collections::BTreeMap<core_proto::NodeId, u64>,
        now: u64,
    ) -> Option<StartupProbe> {
        // A heartbeat can refresh a voter that answered on a still-live
        // session. It cannot substitute for an authenticated inventory.
        for (peer, at) in answers.iter_mut() {
            if let Some(heard) = self.inner.last_heard(peer) {
                *at = (*at).max(heard);
            }
        }
        (!self_fenced(policy, &self.me(), answers, now)).then_some(StartupProbe::MajorityAnswered)
    }

    fn contains_tip(&self, epoch: Epoch, pos: Pos) -> bool {
        let Ok(Some(row)) = self.inner.store.read(|txn| txn.entry(&pos.hash)) else {
            return false;
        };
        let same_log = row.log_id == self.log_id && row.epoch == epoch;
        same_log && row.seq == pos.seq
    }

    /// A blocked attachment can outlive its voter majority or a peer's new inventory.
    pub(super) fn still_admitted(&self, probe: &Probe) -> bool {
        self.probe_outcome(probe)
            .is_some_and(|(outcome, revision)| {
                may_resume(self.inner.membership.view().policy(), outcome)
                    && self.inner.startup.current(self.log_id, revision)
            })
    }

    fn admitted_record(&mut self) -> Option<(PlacementRecord, u64)> {
        let probe = self.probe.as_ref()?;
        if probe.retry.is_some_and(|retry| self.now() < retry.due_ms) {
            return None;
        }
        let (outcome, revision) = self.probe_outcome(probe)?;
        if !may_resume(self.inner.membership.view().policy(), outcome) {
            return None;
        }
        let record = self.record()?;
        self.inner
            .startup
            .current(self.log_id, revision)
            .then_some((record, revision))
    }

    fn retire_retry(&mut self, record: &PlacementRecord) {
        self.probe = None;
        self.inner.finish_recovery(self.log_id);
        if record.may_append(&self.me())
            || matches!(
                recover_target(record, &self.me()),
                TargetRecovery::WriteOpen { .. }
            )
        {
            self.start_probe();
        }
    }

    /// After the probe allows resuming (P-44), act on the log as it is now:
    /// resume holding, or open the epoch a seal names for this node. A peer that revealed a higher
    /// epoch has fenced this node through the log by then. Without an outcome that allows it, the
    /// node keeps waiting for answers.
    pub(super) async fn advance_probe(&mut self) {
        let Some((record, revision)) = self.admitted_record() else {
            return;
        };
        let retry = self.probe.as_ref().and_then(|probe| probe.retry);
        if retry.is_some_and(|attempt| attempt.epoch != record.epoch) {
            self.retire_retry(&record);
            return;
        }
        if record.may_append(&self.me()) {
            let marker = install_intent::pending(self.inner.store.as_ref(), self.log_id);
            let current = self.inner.startup.current(self.log_id, revision);
            let Some((approved, pending)) =
                Probe::take_for_resume(&mut self.probe, marker, current)
            else {
                return;
            };
            if pending {
                let _ = self.install_pending(None, Some(&approved)).await;
            } else {
                let _ = self.start_installed(Some(&approved)).await;
            }
        } else {
            let approved = self.probe.take();
            self.open_if_sealed_to_me(&record, approved.as_ref()).await;
        }
        self.end_watch_unless_retrying();
    }

    /// The target's crash-table row without a move in progress: a seal names this node's epoch
    /// and no open followed. Once the seal is stored with its payload, writes the `epoch_open` over
    /// it (the epoch and seq are fixed by the seal), materializes the line and takes over.
    pub(super) async fn open_if_sealed_to_me(
        &mut self,
        record: &PlacementRecord,
        probe: Option<&Probe>,
    ) {
        if self.target.is_some() || self.holder.is_some() {
            return;
        }
        let TargetRecovery::WriteOpen {
            prior_epoch, seal, ..
        } = recover_target(record, &self.me())
        else {
            return;
        };
        if self.sealed_checkpoint(record).is_none() {
            return;
        }
        if matches!(
            self.write_move_open(prior_epoch, seal),
            TargetEvent::OpenWritten
        ) {
            let _ = self.install_pending(None, probe).await;
        }
    }
}

#[cfg(test)]
mod probe_tests {
    use super::{NodeError, Probe, StartRetry};
    use core_proto::{Epoch, NodeId};
    use core_store::StoreError;

    #[test]
    fn an_unreadable_marker_or_changed_inventory_preserves_the_probe_for_the_next_tick() {
        let epoch = Epoch::genesis(NodeId::from_bytes([1; 32]));
        let mut slot = Some(Probe {
            started_ms: 10,
            deadline_ms: 20,
            retry: Some(StartRetry {
                epoch,
                due_ms: 30,
                remaining: &[1000],
            }),
        });
        let error = NodeError::Store(StoreError::Backend("marker unavailable".into()));
        assert!(Probe::take_for_resume(&mut slot, Err(error), true).is_none());
        assert!(Probe::take_for_resume(&mut slot, Ok(false), false).is_none());
        let (approved, pending) =
            Probe::take_for_resume(&mut slot, Ok(true), true).expect("fresh inventory");
        assert!(pending);
        assert!(slot.is_none());
        assert_eq!((approved.started_ms, approved.deadline_ms), (10, 20));
        let retry = approved.retry.expect("same retry");
        assert_eq!(retry.epoch, epoch);
        assert_eq!(retry.due_ms, 30);
        assert_eq!(retry.remaining, &[1000]);
    }
}

#[cfg(test)]
mod install_retry_tests {
    use super::InstallRetry;
    #[test]
    fn failed_publications_back_off() {
        let mut retry = InstallRetry::default();
        let mut now = 0;
        for delay in [
            5_000, 10_000, 20_000, 40_000, 80_000, 160_000, 300_000, 300_000,
        ] {
            assert!(retry.ready(now));
            retry.failed(now);
            now += delay;
            assert!(!retry.ready(now - 1));
        }
    }
}
