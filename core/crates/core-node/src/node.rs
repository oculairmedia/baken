//! The node: one tokio runtime holding the store, membership, the catalog, the carrier with the
//! node's protocols, the log hub and one actor per agent log.

use std::collections::{BTreeMap, BTreeSet};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use async_trait::async_trait;
use backon::{BackoffBuilder as _, ExponentialBuilder};
use core_carrier::{
    AcceptedLink, AccessDecision, AccessHook, AppClose, ByteStream, Carrier, CarrierError, Frame,
    LinkClosure, MembershipAccess, NodeAddr, ProtocolHandler, Protocols, StreamHandler, StreamLink,
    VerifiedPeer,
};
use core_catalog::{CatalogAccess, CatalogNode, CatalogPolicy};
use core_log::allowlist::STORE_FORMAT;
use core_log::driver::{Hub, Notice, run_session};
use core_log::payload::Payload;
use core_log::{AgentLog, LogError, Mode, Pos, SessionConfig, SessionEvent, SignedEntry};
use core_membership::{
    Admission, Capability, MemberStatus, MembershipView, OpId, PushLimits, SignedOp,
};
use core_placement::{Gate, MembershipJudge, NodeClass, PlaceMessage, PlacementRecord};
use core_projection::ProjectionError;
use core_proto::alpn::Alpn;
use core_proto::closure::Closure;
use core_proto::crypto::NodeKey;
use core_proto::frames::{AdminRpcResponse, AuthResponse, ControlFrame, ErrorFrame, Pairing};
use core_proto::{AgentId, Epoch, NodeId};
use core_store::{BindingKey, LogId, PayloadState, Store, StoreError};
use thiserror::Error;
use tokio::runtime::Runtime;
use tokio::sync::{oneshot, watch};

use crate::actor::{self, AgentHandle, Command};
use crate::backend_lease::{BackendJobs, BackendLease};
use crate::blob::{BlobHandler, Blobs};
use crate::clock::NodeClock;
use crate::host::{RuntimeError, RuntimeHost};
use crate::info::{NodeInfo, node_info, runtime_parity};
use crate::membership::{LiveJudge, MemberQuery, Membership, PushReply};
use crate::presence::{Presence, Present};
use crate::wire::{self, BLOB_ALPN, LOG_ALPN, MEMBER_ALPN, MemberPush, PLACE_ALPN};

mod startup;

/// Why a node operation failed.
#[derive(Clone, Debug, Error, PartialEq, Eq)]
pub enum NodeError {
    /// The log refused.
    #[error("log: {0}")]
    Log(#[from] LogError),
    /// The store failed.
    #[error("store: {0}")]
    Store(#[from] StoreError),
    /// The projection failed.
    #[error("projection: {0}")]
    Projection(#[from] ProjectionError),
    /// The runtime host failed.
    #[error("runtime: {0}")]
    Runtime(#[from] RuntimeError),
    /// A move ended without committing (the wire reason).
    #[error("move aborted: {reason}")]
    MoveAborted {
        /// The placement abort name.
        reason: String,
        /// The target's P-31 code when `reason` is `refused` (move-check-v1 NC-4).
        refusal: Option<String>,
        /// A target refusal's bounded, host-neutral findings.
        detail: Vec<String>,
    },
    /// The request was refused (the reason).
    #[error("refused: {0}")]
    Refused(String),
    /// The stored membership log cannot be used: a stored op no longer decodes or verifies, is
    /// stored under another id, or belongs to another constellation. Start fails with it.
    #[error("membership log: {0}")]
    Membership(String),
    /// The catalog failed (the reason).
    #[error("catalog: {0}")]
    Catalog(String),
    /// The node or the agent's actor has stopped.
    #[error("stopped")]
    Stopped,
}

/// How a node is set up.
#[derive(Debug)]
pub struct NodeConfig {
    /// The node's key; its public half is the NodeId.
    pub key: Arc<NodeKey>,
    /// letta-code's local backend directory.
    pub backend_dir: PathBuf,
    /// The node's own data directory (staging, the hooks dir).
    pub data_dir: PathBuf,
    /// The node's class, as node.info reports it.
    pub class: NodeClass,
    /// The Baken build.
    pub app_version: String,
    /// Tokio worker threads (2 on phones, 4 on desktop).
    pub worker_threads: usize,
    /// The constellation (the genesis op id).
    pub constellation: OpId,
    /// The membership ops the node holds at start.
    pub membership_ops: Vec<SignedOp>,
    /// Complete node-local bindings to install before resuming any agent. None preserves
    /// the store's existing table for callers that provision it directly.
    pub bindings: Option<BTreeMap<BindingKey, String>>,
    /// Classes other nodes reported in node.info (failover ranking).
    pub peer_classes: BTreeMap<NodeId, NodeClass>,
    /// The agent actors' tick (move deadlines, failover, periodic checkpoints).
    pub tick: Duration,
    /// The backend watcher's debounce.
    pub watch_debounce: Duration,
    /// How long a restarted holder waits for peers to answer its startup probe before it decides
    /// with no answer (placement-v1 P-44).
    pub startup_probe: Duration,
}

impl NodeConfig {
    /// A config with the defaults: desktop class, 4 workers, a 500 ms tick, a 200 ms debounce, a
    /// 10 s startup probe.
    #[must_use]
    pub fn new(
        key: Arc<NodeKey>,
        backend_dir: PathBuf,
        data_dir: PathBuf,
        constellation: OpId,
        membership_ops: Vec<SignedOp>,
    ) -> Self {
        Self {
            key,
            backend_dir,
            data_dir,
            class: NodeClass::Desktop,
            app_version: "unknown".into(),
            worker_threads: 4,
            constellation,
            membership_ops,
            bindings: None,
            peer_classes: BTreeMap::new(),
            tick: Duration::from_millis(500),
            watch_debounce: Duration::from_millis(200),
            startup_probe: Duration::from_secs(10),
        }
    }

    /// The node's hooks directory for memfs (I3).
    #[must_use]
    pub fn hooks_dir(&self) -> PathBuf {
        self.data_dir.join("hooks")
    }
}

/// What every task of the node shares.
pub(crate) struct Inner<S> {
    pub(crate) key: Arc<NodeKey>,
    pub(crate) id: NodeId,
    pub(crate) config: NodeConfig,
    pub(crate) store: Arc<S>,
    pub(crate) hub: Hub,
    pub(crate) carrier: Arc<dyn Carrier>,
    pub(crate) host: Arc<dyn RuntimeHost>,
    pub(crate) membership: Membership,
    pub(crate) catalog: CatalogNode<S>,
    pub(crate) clock: NodeClock,
    pub(crate) parity: String,
    pub(crate) blobs: Blobs,
    actors: Mutex<BTreeMap<LogId, AgentHandle>>,
    peers: Mutex<BTreeMap<NodeId, NodeAddr>>,
    activity: crate::LinkActivity,
    heard: Mutex<BTreeMap<NodeId, u64>>,
    pub(crate) startup: startup::Startup,
    pub(crate) presence: Presence,
    dial_failures: Mutex<BTreeMap<NodeId, u64>>,
    /// Which log a move with a peer is about (replies carry no log id).
    moves: Mutex<BTreeMap<NodeId, LogId>>,
    /// Logs whose move this node is sourcing with its gate set to `moving` (node-v1 N-14a).
    moving: Mutex<BTreeSet<LogId>>,
    /// A local claim alone cannot admit turns. Each actor publishes its started epoch here.
    serving: Mutex<BTreeMap<LogId, Epoch>>,
    pub(crate) shell_creation: tokio::sync::Mutex<()>,
    /// Serializes finding or creating an agent's document, so the background placement copy and
    /// a branch record racing right after a node takes the agent list one document, not two.
    pub(crate) agent_doc_creation: tokio::sync::Mutex<()>,
    /// Holder logs awaiting a signed divergence payload for the session tree.
    pub(crate) pending_catalog: Mutex<BTreeSet<LogId>>,
    /// Move checks this node sent and awaits, by nonce (placement-v1 A2-5).
    pub(crate) checks: crate::move_check::Checks,
    /// A move check's target facts per (log, canonical tip) (A2-7).
    pub(crate) facts_cache: crate::move_check::FactsCache,
    pub(crate) backend_jobs: BackendJobs,
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl<S: Store + 'static> Inner<S> {
    /// Both projection and execution resolve the same node-local hooks binding.
    pub(crate) fn hooks_dir(&self) -> Result<PathBuf, NodeError> {
        Ok(self
            .store
            .bindings()
            .binding(&BindingKey::HooksDir)?
            .map_or_else(|| self.config.hooks_dir(), PathBuf::from))
    }

    /// The actor of `log_id`, started on first use.
    pub(crate) fn actor(self: &Arc<Self>, log_id: LogId) -> AgentHandle {
        let mut actors = lock(&self.actors);
        if let Some(handle) = actors.get(&log_id)
            && !handle.is_closed()
        {
            return handle.clone();
        }
        let handle = actor::spawn(Arc::clone(self), log_id);
        actors.insert(log_id, handle.clone());
        handle
    }

    pub(crate) fn judge(&self) -> LiveJudge {
        LiveJudge::new(&self.membership, None)
    }

    /// The placement record of a log.
    pub(crate) fn record(&self, log_id: LogId) -> Result<Option<PlacementRecord>, NodeError> {
        let judge = self.judge();
        let log = AgentLog::new(log_id, &judge);
        Ok(self.store.read(|txn| PlacementRecord::derive(&log, txn))?)
    }

    /// The canonical line's payloads (held ones), with positions, up to `upto` inclusive.
    pub(crate) fn canonical(
        &self,
        log_id: LogId,
        upto: Option<u64>,
    ) -> Result<Vec<(Pos, Payload)>, NodeError> {
        let judge = self.judge();
        let log = AgentLog::new(log_id, &judge);
        Ok(self.store.read(|txn| {
            let mut out = Vec::new();
            for entry in log.canonical_line(txn)? {
                if upto.is_some_and(|k| entry.seq > k) {
                    break;
                }
                if entry.payload_state != PayloadState::Stored {
                    continue;
                }
                let Some(bytes) = txn.blob(&entry.payload_hash)? else {
                    continue;
                };
                let payload = Payload::decode(entry.kind, &bytes).map_err(LogError::from)?;
                out.push((
                    Pos {
                        seq: entry.seq,
                        hash: entry.entry_hash,
                    },
                    payload,
                ));
            }
            Ok::<_, LogError>(out)
        })?)
    }

    /// Hands newly committed local entries to every log session (live tail) and to the actor.
    pub(crate) fn publish(&self, log_id: LogId, entries: &[SignedEntry]) {
        if entries.is_empty() {
            return;
        }
        self.hub.publish(
            None,
            &Notice {
                log_id,
                entries: entries.iter().map(SignedEntry::hash).collect(),
            },
        );
    }

    pub(crate) fn addr(&self, node: NodeId) -> NodeAddr {
        lock(&self.peers)
            .get(&node)
            .cloned()
            .unwrap_or_else(|| NodeAddr::new(node))
    }

    /// Sends one `baken/place/1` message (fire and forget; a failed dial is a dial failure).
    pub(crate) fn send_place(self: &Arc<Self>, to: NodeId, message: &PlaceMessage) {
        let body = wire::encode_place(message);
        let inner = Arc::clone(self);
        tokio::spawn(async move {
            let target = inner.addr(to);
            if wire::send_one(&*inner.carrier, &target, PLACE_ALPN, body)
                .await
                .is_err()
            {
                inner.dial_failed(to);
            }
        });
    }

    pub(crate) fn note_move(&self, peer: NodeId, log_id: LogId) {
        lock(&self.moves).insert(peer, log_id);
    }

    pub(crate) fn end_move(&self, peer: &NodeId) {
        lock(&self.moves).remove(peer);
    }

    /// Sets or clears the `moving` gate of `log_id` (the source's `GateMoving` and `GateReopen`).
    pub(crate) fn set_moving(&self, log_id: LogId, moving: bool) {
        let mut logs = lock(&self.moving);
        if moving {
            logs.insert(log_id);
        } else {
            logs.remove(&log_id);
        }
    }

    /// Whether this node is sourcing a move of `log_id` with its gate set to `moving`.
    pub(crate) fn is_moving(&self, log_id: LogId) -> bool {
        lock(&self.moving).contains(&log_id)
    }

    pub(crate) fn set_serving(&self, log_id: LogId, epoch: Option<Epoch>) {
        let mut serving = lock(&self.serving);
        if let Some(epoch) = epoch {
            serving.insert(log_id, epoch);
        } else {
            serving.remove(&log_id);
        }
    }

    pub(crate) fn heard(&self, node: NodeId) {
        lock(&self.heard).insert(node, self.clock.mono_ms());
    }

    pub(crate) fn last_heard(&self, node: &NodeId) -> Option<u64> {
        lock(&self.heard).get(node).copied()
    }

    /// Every peer the node was told to connect to or has heard.
    pub(crate) fn peer_ids(&self) -> Vec<NodeId> {
        let mut ids: Vec<NodeId> = lock(&self.peers).keys().copied().collect();
        ids.extend(lock(&self.heard).keys().copied());
        ids
    }

    pub(crate) fn dial_failed(&self, node: NodeId) {
        lock(&self.dial_failures).insert(node, self.clock.mono_ms());
    }

    pub(crate) fn last_dial_failure(&self, node: &NodeId) -> Option<u64> {
        lock(&self.dial_failures).get(node).copied()
    }

    fn session_config(&self) -> SessionConfig {
        SessionConfig {
            node_id: self.id,
            constellation_id: *self.membership.constellation().as_bytes(),
            member_heads: self
                .membership
                .heads()
                .iter()
                .map(|h| *h.as_bytes())
                .collect(),
            mode: Mode::Live,
            store_format: STORE_FORMAT,
        }
    }

    pub(crate) fn can_replicate(&self, members: &MembershipView, peer: &NodeId) -> bool {
        members.has_capability(peer, Capability::NODE_REPLICATE)
            && members.has_capability(&self.id, Capability::NODE_REPLICATE)
    }

    /// A stream admitted by the carrier can outlive either party's membership. Check the current
    /// grant before polling the exchange, then give loss of that grant priority over queued work.
    pub(crate) async fn while_replicating(
        &self,
        peer: NodeId,
        control: &dyn core_carrier::LinkControl,
        exchange: impl Future<Output = ()>,
    ) {
        let mut view = self.membership.subscribe();
        tokio::select! {
            biased;
            _ = view.wait_for(|members| !self.can_replicate(members, &peer)) => {
                control.close(Closure::PEER_NOT_ALLOWED.into());
            }
            () = exchange => {}
        }
    }

    async fn serve_log(self: &Arc<Self>, peer: NodeId, link: StreamLink) {
        self.while_replicating(
            peer,
            link.control.as_ref(),
            self.run_log_session(peer, link.stream),
        )
        .await;
    }

    /// An explicitly configured peer may have a sibling add that we have not seen yet.
    /// Probe control admission without sending a frame. Only the pinned peer's refusal
    /// permits a proof, whether the carrier reports it during the dial or just after.
    async fn refused_on_control(&self, peer: &NodeAddr) -> bool {
        match self.carrier.dial(peer, Alpn::AppServer.as_bytes()).await {
            Err(error) => refused_as_stranger(&error),
            Ok(probe) => {
                let closed = tokio::time::timeout(PROBE_CLOSE_TIMEOUT, probe.link.closed()).await;
                probe.link.close(AppClose::closed());
                closed.is_ok_and(|reason| reason == LinkClosure::from(Closure::PEER_NOT_ALLOWED))
            }
        }
    }

    /// A freshly added device may hold only genesis. Exchange heads with a known member
    /// on the membership protocol so we can learn our own add before opening the log.
    async fn exchange_with(self: &Arc<Self>, peer: &NodeAddr, members: &MembershipView) -> bool {
        if !self.can_replicate(members, &peer.id) {
            if members.is_member(&peer.id) {
                let heads = MemberPush::of_ops(self.membership.heads(), &[]);
                let _ = wire::send_one(&*self.carrier, peer, MEMBER_ALPN, heads.encode()).await;
            } else if members.status(&peer.id).is_none()
                && members.is_member(&self.id)
                && self.refused_on_control(peer).await
            {
                self.push_proof(peer).await;
            }
            return false;
        }
        match self.carrier.dial_stream(peer, LOG_ALPN).await {
            Ok(link) => {
                self.serve_log(peer.id, link).await;
                true
            }
            Err(error) => {
                self.dial_failed(peer.id);
                if refused_as_stranger(&error) {
                    self.push_proof(peer).await;
                }
                false
            }
        }
    }

    /// Runs one log session with the peer over the stream until it ends.
    async fn run_log_session(self: &Arc<Self>, peer: NodeId, stream: Box<dyn ByteStream>) {
        let mut opening = self.startup.open(peer);
        // Online for as long as this session runs, however it ends (presence-v1 PR-1).
        let _present = Present::new(&self.presence, peer, &self.clock);
        self.heard(peer);
        self.sweep_missing(peer);
        let (reader, writer) = tokio::io::split(stream);
        let judge = self.judge();
        let observer = Arc::clone(self);
        let _ = run_session(
            reader,
            writer,
            &*self.store,
            &judge,
            &self.hub,
            &self.clock,
            self.session_config(),
            move |event| {
                if let SessionEvent::Inventory {
                    peer: announced,
                    logs,
                } = event
                {
                    opening.answer(*announced, logs, observer.clock.mono_ms());
                }
                observer.on_blob_event(peer, event);
                observer.on_session_event(peer, event);
            },
        )
        .await;
    }

    fn on_session_event(self: &Arc<Self>, peer: NodeId, event: &SessionEvent) {
        self.heard(peer);
        match event {
            SessionEvent::Stored { log_id, .. } | SessionEvent::Evaluated { log_id, .. } => {
                self.actor(*log_id).send(Command::LogChanged);
            }
            SessionEvent::MembershipDiffers => self.push_members(peer, MemberStatus::Active),
            _ => {}
        }
    }

    /// Capture this update before spawning. A queued member sync cannot turn into a
    /// revocation notice or outlive either side's authorization during the dial.
    fn push_members(self: &Arc<Self>, peer: NodeId, expected: MemberStatus) {
        let push = MemberPush::of_ops(self.membership.heads(), &self.membership.ops());
        let mut view = self.membership.subscribe();
        let inner = Arc::clone(self);
        tokio::spawn(async move {
            let target = inner.addr(peer);
            tokio::select! {
                biased;
                _ = view.wait_for(|members| {
                    !members.is_member(&inner.id) || members.status(&peer) != Some(expected)
                }) => {}
                _ = wire::send_one(&*inner.carrier, &target, MEMBER_ALPN, push.encode()) => {}
            }
        });
    }

    /// Pushes every membership op to `peer` after [`MEMBER_RETRY_DELAY`]: the answer to a push
    /// whose write failed, so the peer resends at that pace rather than at once.
    fn push_members_later(self: &Arc<Self>, peer: NodeId) {
        let inner = Arc::clone(self);
        tokio::spawn(async move {
            tokio::time::sleep(MEMBER_RETRY_DELAY).await;
            inner.push_members(peer, MemberStatus::Active);
        });
    }

    /// One `baken/member/1` body from `peer`. An active member's push is taken whole; any other
    /// id's is bounded and kept only when it proves the pusher's membership (membership-v1 7.4),
    /// after which it is answered as a member's. A tombstoned pusher's is dropped (the access hook
    /// already refuses it; a revoke may have landed since).
    fn on_member_body(self: &Arc<Self>, peer: NodeId, body: &[u8]) {
        let Some(push) = MemberPush::decode(body) else {
            return;
        };
        let previous = self.membership.view();
        let received = match previous.admission(&peer) {
            Admission::Member => {
                // An immediate revoke must reach the joiner even before its first log dial.
                self.heard(peer);
                self.membership.receive(push.ops(), &push.heads)
            }
            Admission::Stranger => {
                let Ok(received) = self.membership.receive_proof(peer, &push) else {
                    return;
                };
                if self.membership.view().is_member(&peer) {
                    self.heard(peer);
                }
                received
            }
            Admission::Refused => return,
        };
        if received.changed {
            self.publish_membership(&previous, Some(peer));
        }
        self.answer_push(peer, received.reply);
    }

    fn answer_push(self: &Arc<Self>, peer: NodeId, reply: PushReply) {
        match reply {
            PushReply::Now => self.push_members(peer, MemberStatus::Active),
            PushReply::Later => self.push_members_later(peer),
            PushReply::None => {}
        }
    }

    /// Pushes this node's membership proof to `peer`, which refused it as a non-member
    /// (membership-v1 7.4). Nothing when this node holds no proof within the push limits.
    async fn push_proof(&self, peer: &NodeAddr) {
        let Ok(envelopes) = self.membership.proof_of(&self.id, PushLimits::default()) else {
            return;
        };
        let push = MemberPush {
            heads: self.membership.heads(),
            envelopes,
        };
        // A revoke or rotation can land while the admission probe or proof dial is in flight.
        let mut view = self.membership.subscribe();
        tokio::select! {
            biased;
            _ = view.wait_for(|members| {
                !members.is_member(&self.id)
                    || matches!(
                        members.status(&peer.id),
                        Some(MemberStatus::Revoked | MemberStatus::Rotated { .. })
                    )
            }) => {}
            _ = wire::send_one(&*self.carrier, peer, MEMBER_ALPN, push.encode()) => {}
        }
    }

    /// Applies a new membership view: the catalog's policy and registry, then every actor.
    fn membership_changed(&self) {
        let view = self.membership.view();
        let current = self.catalog.policy();
        self.catalog.set_policy(CatalogPolicy::new(
            (*view).clone(),
            &[],
            current.grants().clone(),
        ));
        let _ = self.catalog.refresh_registry();
        let handles: Vec<AgentHandle> = lock(&self.actors).values().cloned().collect();
        for handle in handles {
            handle.send(Command::LogChanged);
        }
    }

    /// A fresh insert triggers a flood, regardless of where the ops arrived. The sender
    /// gets its own heads-based reply, including any delayed retry after a partial write.
    fn publish_membership(self: &Arc<Self>, previous: &MembershipView, sender: Option<NodeId>) {
        self.membership_changed();
        let members = self.membership.view();
        if !members.is_member(&self.id) {
            return;
        }
        let mut peers: BTreeSet<_> = self.peer_ids().into_iter().collect();
        peers.remove(&self.id);
        if let Some(sender) = sender {
            peers.remove(&sender);
        }
        for peer in peers {
            match members.status(&peer) {
                Some(MemberStatus::Active) => self.push_members(peer, MemberStatus::Active),
                Some(MemberStatus::Revoked) if previous.is_member(&peer) => {
                    self.push_members(peer, MemberStatus::Revoked);
                }
                _ => {}
            }
        }
    }

    /// Inserts membership ops this node's host hands it (an op it signed, or one it got out of
    /// band). New ops go to connected members, including a member receiving its own revocation.
    /// An unknown peer cannot receive the full log through this path. A failed store write is
    /// returned after the ops before it take effect, so the host can hand the ops again.
    fn add_membership_ops(self: &Arc<Self>, ops: Vec<SignedOp>) -> Result<bool, NodeError> {
        let previous = self.membership.view();
        let (fresh, failed) = match self.membership.insert(ops) {
            Ok(fresh) => (fresh, None),
            Err(failed) => (failed.fresh, Some(failed.error)),
        };
        if fresh {
            self.publish_membership(&previous, None);
        }
        failed.map_or(Ok(fresh), |error| Err(persist_error(error)))
    }

    fn on_place(self: &Arc<Self>, peer: NodeId, message: PlaceMessage) {
        self.heard(peer);
        // Placement-v1 A2 is answered at the node: a check never reaches an actor's move state (MV-1).
        let message = match message {
            PlaceMessage::MoveCheck {
                log_id,
                store_format,
                runtime_parity,
                nonce,
            } => {
                self.answer_move_check(peer, log_id, store_format, &runtime_parity, nonce);
                return;
            }
            PlaceMessage::MoveCheckResult {
                nonce,
                reason,
                detail,
            } => {
                let reason = (!reason.is_empty()).then_some(reason);
                self.checks
                    .on_result(peer, nonce, crate::MoveCheckAnswer { reason, detail });
                return;
            }
            other => other,
        };
        let log_id = match &message {
            PlaceMessage::MoveRequest { log_id, .. }
            | PlaceMessage::Prepare { log_id, .. }
            | PlaceMessage::ClaimRequest { log_id, .. } => Some(*log_id),
            PlaceMessage::Fenced(report) => Some(report.log_id),
            PlaceMessage::ClaimVote { vote } => Some(vote.vote().log_id),
            PlaceMessage::Commit { seal } => SignedEntry::from_bytes(seal)
                .ok()
                .map(|entry| entry.header().log_id),
            _ => lock(&self.moves).get(&peer).copied(),
        };
        if let Some(log_id) = log_id {
            self.actor(log_id).send(Command::Place {
                from: peer,
                message,
            });
        }
    }

    /// The target side of a move check (A2-2, A2-3): answers only the holder of record, runs prepare's checks except
    /// `bad_epoch` against facts cached per canonical tip, and changes nothing (MV-2).
    fn answer_move_check(
        self: &Arc<Self>,
        from: NodeId,
        log_id: LogId,
        store_format: u64,
        runtime_parity: &str,
        nonce: u64,
    ) {
        let Ok(Some(record)) = self.record(log_id) else {
            return;
        };
        if !record.may_append(&from) {
            return;
        }
        let tip = Some(record.tip);
        let facts = match self.facts_cache.get(log_id, tip) {
            Some(facts) => facts,
            None => match self.target_facts(log_id, tip) {
                Ok(facts) => {
                    self.facts_cache.put(log_id, tip, facts.clone());
                    facts
                }
                Err(_) => return,
            },
        };
        let view = self.membership.view();
        let refusal = core_placement::pipeline::check_move(
            store_format,
            runtime_parity,
            &view,
            &self.id,
            &facts,
        )
        .err();
        let reason = refusal
            .as_ref()
            .map(|r| r.code().to_owned())
            .unwrap_or_default();
        let detail = refusal.map(|r| r.detail()).unwrap_or_default();
        self.send_place(
            from,
            &PlaceMessage::MoveCheckResult {
                nonce,
                reason,
                detail,
            },
        );
    }

    /// The holder side of one move check (A2-1, A2-5): only an online, eligible member is asked, one check per
    /// (log, target) is in flight, and no answer within the timeout is `None`.
    async fn check_target(
        self: &Arc<Self>,
        log_id: LogId,
        target: NodeId,
    ) -> Option<crate::MoveCheckAnswer> {
        if target == self.id || !self.may_check(&target) {
            return None;
        }
        let (nonce, answer, publish) = match self.checks.begin(log_id, target) {
            crate::move_check::Begin::Join(shared) => {
                return crate::move_check::joined(shared).await;
            }
            crate::move_check::Begin::Start {
                nonce,
                answer,
                publish,
            } => (nonce, answer, publish),
        };
        self.send_place(
            target,
            &PlaceMessage::MoveCheck {
                log_id,
                store_format: core_log::allowlist::STORE_FORMAT,
                runtime_parity: self.parity.clone(),
                nonce,
            },
        );
        let result = tokio::time::timeout(crate::CHECK_TIMEOUT, answer)
            .await
            .ok()
            .and_then(Result::ok);
        self.checks
            .finish(log_id, target, nonce, &publish, result.clone());
        result
    }

    /// A member the holder may check: active with `node.execute` and `store`, and online by this node's presence.
    fn may_check(&self, target: &NodeId) -> bool {
        let view = self.membership.view();
        let eligible = view.status(target) == Some(core_membership::MemberStatus::Active)
            && view.has_capability(target, Capability::NODE_EXECUTE)
            && view.has_capability(target, Capability::STORE);
        eligible
            && self
                .presence
                .view()
                .iter()
                .any(|peer| peer.node == *target && peer.online)
    }

    /// node.info for this node.
    pub(crate) fn info(&self) -> NodeInfo {
        let view = self.membership.view();
        node_info(
            &self.id,
            Some(&view),
            self.config.class,
            &self.config.app_version,
            &self.host.info(),
        )
    }
}

/// A Baken node.
pub struct Node<S: Store + 'static> {
    pub(crate) inner: Arc<Inner<S>>,
    runtime: Option<Runtime>,
    _backend_lease: BackendLease,
}

impl<S: Store + 'static> std::fmt::Debug for Node<S> {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("Node")
            .field("id", &self.inner.id)
            .finish_non_exhaustive()
    }
}

/// The node's own multi-thread runtime.
fn build_runtime(worker_threads: usize) -> Result<Runtime, NodeError> {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(worker_threads.max(1))
        .thread_name("baken-node")
        .enable_all()
        .build()
        .map_err(|_| NodeError::Stopped)
}

/// A peer that accepts the empty control probe has no reason to close first.
const PROBE_CLOSE_TIMEOUT: Duration = Duration::from_secs(5);

/// How long a node waits before it answers a membership push whose write failed.
const MEMBER_RETRY_DELAY: Duration = Duration::from_secs(5);

/// Opens the persisted membership for the configured constellation.
fn open_membership<S: Store + 'static>(
    config: &NodeConfig,
    store: &Arc<S>,
) -> Result<Membership, NodeError> {
    Membership::open(
        config.constellation,
        config.membership_ops.clone(),
        Arc::clone(store),
    )
    .map_err(persist_error)
}

/// A membership store failure as a node error: the store's own error when the store failed.
fn persist_error(error: core_membership::PersistError) -> NodeError {
    match error {
        core_membership::PersistError::Store(store) => NodeError::Store(store),
        other => NodeError::Membership(other.to_string()),
    }
}

/// Starts the catalog node on `runtime`, with a policy from the current membership view.
async fn start_catalog<S: Store + 'static>(
    runtime: &Runtime,
    id: NodeId,
    store: &Arc<S>,
    membership: &Membership,
) -> Result<CatalogNode<S>, NodeError> {
    let policy = CatalogPolicy::new((*membership.view()).clone(), &[], BTreeMap::new());
    let catalog_store = Arc::clone(store);
    runtime
        .spawn(async move {
            CatalogNode::start(
                id,
                catalog_store,
                policy,
                core_catalog::protocol::system_clock(),
            )
            .await
        })
        .await
        .map_err(|_| NodeError::Stopped)
}

/// Opens the catalog root, then resumes one actor per agent log the store already holds.
async fn resume_actors<S: Store + 'static>(
    runtime: &Runtime,
    inner: &Arc<Inner<S>>,
) -> Result<(), NodeError> {
    let logs = inner.store.read(|txn| txn.logs())?;
    let starter = Arc::clone(inner);
    runtime
        .spawn(async move {
            let _ = starter.open_catalog_root().await;
            for log_id in logs {
                starter.startup.watch(log_id, starter.clock.mono_ms());
                starter.actor(log_id).send(Command::Resume);
            }
        })
        .await
        .map_err(|_| NodeError::Stopped)
}

impl<S: Store + 'static> Node<S> {
    /// Starts a node on its own tokio runtime: membership from the configured ops, the catalog on
    /// `store`, and the node's actors (one per agent log the store already holds).
    ///
    /// # Errors
    ///
    /// [`NodeError::Stopped`] when the runtime cannot start, or [`NodeError::Refused`] if the backend
    /// cannot be locked exclusively. [`NodeError::Membership`] when the stored membership log is
    /// invalid or belongs to another constellation, and [`NodeError::Store`] when the store fails,
    /// including the write of a configured membership op. Membership opens before the runtime is
    /// built, so these return without dropping a runtime inside the caller's async context.
    pub async fn start(
        config: NodeConfig,
        store: Arc<S>,
        carrier: Arc<dyn Carrier>,
        host: Arc<dyn RuntimeHost>,
    ) -> Result<Self, NodeError> {
        let backend_lease = BackendLease::acquire(config.backend_dir.clone()).await?;
        let membership = open_membership(&config, &store)?;
        if let Some(bindings) = &config.bindings {
            store.bindings().replace_bindings(bindings)?;
        }
        let runtime = build_runtime(config.worker_threads)?;
        let id = config.key.node_id();
        let catalog = start_catalog(&runtime, id, &store, &membership).await?;
        let parity = runtime_parity(&host.info());
        let inner = Arc::new(Inner {
            key: Arc::clone(&config.key),
            id,
            config,
            store,
            hub: Hub::new(),
            carrier,
            host,
            membership,
            catalog,
            clock: NodeClock::new(),
            parity,
            blobs: Blobs::new(),
            actors: Mutex::new(BTreeMap::new()),
            peers: Mutex::new(BTreeMap::new()),
            activity: crate::LinkActivity::default(),
            heard: Mutex::new(BTreeMap::new()),
            startup: startup::Startup::default(),
            presence: Presence::new(id),
            dial_failures: Mutex::new(BTreeMap::new()),
            moves: Mutex::new(BTreeMap::new()),
            moving: Mutex::new(BTreeSet::new()),
            serving: Mutex::new(BTreeMap::new()),
            shell_creation: tokio::sync::Mutex::new(()),
            agent_doc_creation: tokio::sync::Mutex::new(()),
            pending_catalog: Mutex::new(BTreeSet::new()),
            checks: crate::move_check::Checks::default(),
            facts_cache: crate::move_check::FactsCache::default(),
            backend_jobs: backend_lease.jobs(),
        });
        resume_actors(&runtime, &inner).await?;
        Ok(Self {
            inner,
            runtime: Some(runtime),
            _backend_lease: backend_lease,
        })
    }

    /// The read-only move check of `agent` against each of `targets` (placement-v1 A2): an answer per target, `None`
    /// when there is none. Only the holder of record asks, and only members its presence view shows online with
    /// `node.execute` and `store` (A2-1); the rest read `None` with nothing sent. All checks run at once and the call
    /// returns within [`crate::CHECK_TIMEOUT`]. A check changes nothing on either node.
    ///
    /// # Errors
    ///
    /// [`NodeError::Refused`] (`not_holder`) when this node does not hold the agent; a store error reading it.
    pub fn move_check(
        &self,
        agent: &AgentId,
        targets: Vec<NodeId>,
    ) -> impl std::future::Future<Output = Result<Vec<Option<crate::MoveCheckAnswer>>, NodeError>>
    + Send
    + 'static {
        let inner = Arc::clone(&self.inner);
        let log_id = core_log::hashes::log_id(agent);
        async move {
            let record = inner.record(log_id)?;
            if !record.is_some_and(|r| r.may_append(&inner.id)) {
                return Err(NodeError::Refused("not_holder".into()));
            }
            let checks = targets.into_iter().map(|target| {
                let inner = Arc::clone(&inner);
                async move { inner.check_target(log_id, target).await }
            });
            Ok(futures::future::join_all(checks).await)
        }
    }

    /// This node's id.
    #[must_use]
    pub fn id(&self) -> NodeId {
        self.inner.id
    }

    fn handle(&self) -> &tokio::runtime::Handle {
        self.runtime
            .as_ref()
            .map(Runtime::handle)
            .expect("the runtime lives as long as the node")
    }

    /// Runs `future` on the node's runtime and waits for it from any executor.
    pub(crate) async fn on_node<T: Send + 'static>(
        &self,
        future: impl std::future::Future<Output = T> + Send + 'static,
    ) -> Result<T, NodeError> {
        self.handle()
            .spawn(future)
            .await
            .map_err(|_| NodeError::Stopped)
    }

    /// The protocols the node serves, for its transport: the node session (`/letta/appserver/0`),
    /// `baken/log/1`, `baken/place/1`, `baken/member/1`, `baken/blob/1` and the catalog's
    /// `meridian/automerge-repo/1`, behind one access hook (members only; membership pushes from
    /// every id the view has not tombstoned; the catalog applies its own gate).
    #[must_use]
    pub fn protocols(&self) -> Protocols {
        let inner = &self.inner;
        Protocols::builder()
            .access(NodeAccess {
                catalog: inner.catalog.access_hook(),
                members: MembershipAccess::new(MemberQuery(inner.membership.subscribe())),
                view: inner.membership.subscribe(),
            })
            .accept(
                Alpn::AppServer.as_bytes(),
                SessionHandler {
                    inner: Arc::clone(inner),
                },
            )
            .accept_stream(
                LOG_ALPN,
                LogHandler {
                    inner: Arc::clone(inner),
                },
            )
            .accept_stream(
                PLACE_ALPN,
                PlaceHandler {
                    inner: Arc::clone(inner),
                },
            )
            .accept_stream(
                MEMBER_ALPN,
                MemberHandler {
                    inner: Arc::clone(inner),
                },
            )
            .accept_stream(
                BLOB_ALPN,
                BlobHandler {
                    inner: Arc::clone(inner),
                },
            )
            .accept_stream(core_catalog::ALPN, inner.catalog.handler())
            .build()
    }

    /// The foreground signal for this node's lifetime. Only phone redials follow the signal.
    #[must_use]
    pub fn link_activity(&self) -> crate::LinkActivity {
        self.inner.activity.clone()
    }

    /// Keeps a `baken/log/1` session (and a catalog sync) with `peer`, redialling with backoff.
    /// Supply only a host-selected peer. Its authenticated refusal of a control dial can
    /// trigger a bounded membership proof even before its own add has arrived.
    ///
    /// # Errors
    ///
    /// [`NodeError::Stopped`] when the node's runtime has stopped.
    pub async fn connect(&self, peer: NodeAddr) -> Result<(), NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move {
            lock(&inner.peers).insert(peer.id, peer.clone());
            let _ = inner.catalog.dial(Arc::clone(&inner.carrier), peer.clone());
            let dialer = Arc::clone(&inner);
            tokio::spawn(async move {
                let schedule = || {
                    ExponentialBuilder::default()
                        .with_min_delay(Duration::from_millis(200))
                        .with_max_delay(Duration::from_secs(30))
                        .without_max_times()
                        .build()
                };
                let mut delays = schedule();
                loop {
                    let members = dialer.membership.view();
                    if members.admission(&peer.id) == Admission::Refused
                        || members.admission(&dialer.id) == Admission::Refused
                    {
                        return;
                    }
                    if dialer.exchange_with(&peer, &members).await {
                        delays = schedule();
                    }
                    let delay = delays.next().unwrap_or(Duration::from_secs(30));
                    if dialer.config.class == NodeClass::Phone {
                        dialer.activity.wait_for_redial(delay).await;
                    } else {
                        tokio::time::sleep(delay).await;
                    }
                }
            });
        })
        .await
    }

    /// Creates `agent`'s log with this node as holder (genesis), exports its files and writes the
    /// first checkpoint. When an earlier create here wrote the genesis but the runtime did not
    /// start, creating again finishes it.
    ///
    /// # Errors
    ///
    /// [`NodeError::Refused`] when the log already exists otherwise (held here, moving, or
    /// another node's). [`NodeError::Runtime`] when the runtime does not start; the genesis stays
    /// written, so creating again retries. Another [`NodeError`] when the export fails.
    pub async fn create_agent(&self, agent: &AgentId) -> Result<Pos, NodeError> {
        let handle = self.agent(agent);
        let agent = agent.clone();
        self.on_node(async move {
            handle
                .request(|reply| Command::Create { agent, reply })
                .await
        })
        .await?
    }

    /// Inserts membership ops the host hands the running node (for example an add op an admin
    /// signed against [`Membership::heads`]). Returns whether any was new; a new op re-evaluates
    /// the view, updates the catalog's policy, wakes every agent actor and is pushed to connected
    /// members over `baken/member/1`. Ops that are already held or do not verify change
    /// nothing.
    ///
    /// # Errors
    ///
    /// [`NodeError::Stopped`] when the node's runtime has stopped. [`NodeError::Store`] when
    /// writing an op fails; the ops before it took effect, and handing the ops again retries.
    pub async fn add_membership_ops(&self, ops: Vec<SignedOp>) -> Result<bool, NodeError> {
        let inner = Arc::clone(&self.inner);
        self.on_node(async move { inner.add_membership_ops(ops) })
            .await?
    }

    /// The handle of `agent`'s actor.
    #[must_use]
    pub fn agent(&self, agent: &AgentId) -> AgentHandle {
        let inner = Arc::clone(&self.inner);
        let log_id = core_log::hashes::log_id(agent);
        let _guard = self.handle().enter();
        inner.actor(log_id)
    }

    /// The placement record of `agent`, from this node's log.
    ///
    /// # Errors
    ///
    /// A store or log error.
    pub fn placement(&self, agent: &AgentId) -> Result<Option<PlacementRecord>, NodeError> {
        self.inner.record(core_log::hashes::log_id(agent))
    }

    /// Read the placement and input gate together. Only an agent without a stored log is
    /// ungoverned. Losing the only valid writer can invalidate every segment of a known log.
    ///
    /// # Errors
    ///
    /// A store or log error, including [`LogError::NotHolder`] when no stored claim is valid.
    pub fn placement_for_admission(
        &self,
        agent: &AgentId,
    ) -> Result<Option<(PlacementRecord, Gate)>, NodeError> {
        self.gated_placement(agent, true)
    }

    fn gated_placement(
        &self,
        agent: &AgentId,
        require_valid_claim: bool,
    ) -> Result<Option<(PlacementRecord, Gate)>, NodeError> {
        let log_id = core_log::hashes::log_id(agent);
        self.inner.membership.while_current(|view| {
            let judge = MembershipJudge::new(view, None);
            let log = AgentLog::new(log_id, &judge);
            let record = self.inner.store.read(|txn| {
                let Some(max_n_seen) = txn.max_n_seen(&log_id)? else {
                    return Ok(None);
                };
                let analysis = log.analyze(txn)?;
                let record = PlacementRecord::from_analysis(log_id, &analysis, max_n_seen);
                if require_valid_claim && record.is_none() {
                    return Err(LogError::NotHolder(
                        "no valid placement for stored log".into(),
                    ));
                }
                Ok(record)
            })?;
            let Some(record) = record else {
                return Ok(None);
            };
            // Sample runtime state only after releasing the store transaction.
            let moving = self.inner.is_moving(log_id);
            // A local claim alone cannot admit turns until its actor has started that epoch.
            let started = lock(&self.inner.serving).get(&log_id) == Some(&record.epoch);
            let gate = record.gate(&self.inner.id, moving || !started);
            Ok(Some((record, gate)))
        })
    }

    /// The findings inherited by the current failover or takeover epoch, from the last checkpoint
    /// before the claim. Later clean checkpoints by the new holder do not hide them.
    ///
    /// # Errors
    ///
    /// A store or log error, including unavailable claim or checkpoint payloads.
    pub fn failover_findings(&self, agent: &AgentId) -> Result<Vec<String>, NodeError> {
        use core_log::payload::{Reason, kind};

        let judge = self.inner.judge();
        let log = AgentLog::new(core_log::hashes::log_id(agent), &judge);
        self.inner.store.read(|txn| {
            let line = log.canonical_line(txn)?;
            let mut previous = line.iter().rev();
            let Some(open) = previous.find(|e| e.kind == kind::EPOCH_OPEN) else {
                return Ok(Vec::new());
            };
            let read = |entry: &core_store::StoredEntry| {
                let bytes = txn.blob(&entry.payload_hash)?.ok_or_else(|| {
                    StoreError::NotFound(format!("missing payload at seq {}", entry.seq))
                })?;
                Ok::<_, LogError>(Payload::decode(entry.kind, &bytes)?)
            };
            if !matches!(
                read(open)?,
                Payload::EpochOpen(epoch) if matches!(epoch.reason, Reason::Failover | Reason::Takeover)
            ) {
                return Ok(Vec::new());
            }
            if let Some(entry) = previous.find(|e| e.kind == kind::CHECKPOINT)
                && let Payload::Checkpoint(checkpoint) = read(entry)?
            {
                return Ok(checkpoint.h1_violations);
            }
            Ok(Vec::new())
        })
    }

    /// The input gate of `agent` on this node. A local holder reports the retryable `moving`
    /// gate until its probe, install and runtime start finish, and while it sources a move.
    ///
    /// # Errors
    ///
    /// A store or log error.
    pub fn gate(&self, agent: &AgentId) -> Result<Gate, NodeError> {
        Ok(self
            .gated_placement(agent, false)?
            .map_or(Gate::Placeless, |(_, gate)| gate))
    }

    /// node.info.
    #[must_use]
    pub fn info(&self) -> NodeInfo {
        self.inner.info()
    }

    /// This core's node.info core binding to the shell endpoint `endpoint` (info-v1 "Core binding").
    #[must_use]
    pub fn core_binding(&self, endpoint: &NodeId) -> crate::binding::CoreBinding {
        crate::binding::sign_core_binding(&self.inner.key, endpoint)
    }

    /// Local transport counters, kept separate from the network node.info response.
    #[must_use]
    pub fn endpoint_counters(&self) -> Option<core_carrier::EndpointCounters> {
        self.inner.carrier.endpoint_counters()
    }

    /// The node's membership: the ops it holds and the view evaluated from them.
    #[must_use]
    pub fn membership(&self) -> &Membership {
        &self.inner.membership
    }

    /// Which peers this node runs a log session with now, and when each last changed
    /// (presence-v1).
    #[must_use]
    pub fn presence(&self) -> &Presence {
        &self.inner.presence
    }

    /// A handle to the node's own tokio runtime, for bindings that hop their calls onto it.
    #[must_use]
    pub fn runtime(&self) -> tokio::runtime::Handle {
        self.handle().clone()
    }

    /// The I6 runtime parity this node reports.
    #[must_use]
    pub fn runtime_parity(&self) -> &str {
        &self.inner.parity
    }

    /// The catalog node.
    #[must_use]
    pub fn catalog(&self) -> &CatalogNode<S> {
        &self.inner.catalog
    }

    /// The node's store.
    #[must_use]
    pub fn store(&self) -> &Arc<S> {
        &self.inner.store
    }

    /// Stops every actor (each stops its runtime and watcher) and the catalog, then the runtime.
    pub async fn shutdown(mut self) {
        let inner = Arc::clone(&self.inner);
        let _ = self
            .on_node(async move {
                let handles: Vec<AgentHandle> = lock(&inner.actors).values().cloned().collect();
                for handle in handles {
                    let (reply, done) = oneshot::channel();
                    handle.send(Command::Stop(reply));
                    let _ = done.await;
                }
                inner.catalog.stop().await;
            })
            .await;
        if let Some(runtime) = self.runtime.take() {
            runtime.shutdown_background();
        }
    }
}

impl<S: Store + 'static> Drop for Node<S> {
    fn drop(&mut self) {
        if let Some(runtime) = self.runtime.take() {
            runtime.shutdown_background();
        }
    }
}

/// Whether a dial failed because the peer does not hold this node as a member: its access hook
/// closed the dial `4403 peer_not_allowed`.
fn refused_as_stranger(error: &CarrierError) -> bool {
    matches!(error, CarrierError::Closed(LinkClosure::App(close))
        if *close == AppClose::from(Closure::PEER_NOT_ALLOWED))
}

/// The node's access hook: the catalog's gate for its ALPN, membership pushes from every id the
/// view has not tombstoned, members for everything else.
struct NodeAccess {
    catalog: CatalogAccess,
    members: MembershipAccess<MemberQuery>,
    view: watch::Receiver<Arc<MembershipView>>,
}

#[async_trait]
impl AccessHook for NodeAccess {
    async fn check(&self, peer: &VerifiedPeer, alpn: &[u8]) -> AccessDecision {
        if alpn == core_catalog::ALPN {
            self.catalog.check(peer, alpn).await
        } else if alpn == MEMBER_ALPN {
            let revoked = matches!(peer, VerifiedPeer::Node(id)
                if self.view.borrow().admission(id) == Admission::Refused);
            if revoked {
                AccessDecision::Reject(Closure::PEER_NOT_ALLOWED.into())
            } else {
                AccessDecision::Admit
            }
        } else {
            self.members.check(peer, alpn).await
        }
    }
}

struct LogHandler<S> {
    inner: Arc<Inner<S>>,
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for LogHandler<S> {
    async fn serve(&self, link: StreamLink) {
        if let Some(peer) = link.control.remote().node_id().copied() {
            self.inner.serve_log(peer, link).await;
        }
    }
}

struct PlaceHandler<S> {
    inner: Arc<Inner<S>>,
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for PlaceHandler<S> {
    async fn serve(&self, link: StreamLink) {
        let Some(peer) = link.control.remote().node_id().copied() else {
            return;
        };
        if let Some(body) = wire::read_one(link.stream).await
            && let Ok(message) = PlaceMessage::decode_body(&body)
        {
            self.inner.on_place(peer, message);
        }
    }
}

struct MemberHandler<S> {
    inner: Arc<Inner<S>>,
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for MemberHandler<S> {
    async fn serve(&self, link: StreamLink) {
        let Some(peer) = link.control.remote().node_id().copied() else {
            return;
        };
        let inner = Arc::clone(&self.inner);
        wire::handle_one(link.stream, move |body| inner.on_member_body(peer, &body)).await;
    }
}

/// The node session's control lane, as far as the core serves it: `auth` (members and the
/// in-process shell are paired peers), then `admin_rpc` `node.info`. Turn commands stay with the
/// App Server, which the shell reaches through the runtime host's endpoint.
struct SessionHandler<S> {
    inner: Arc<Inner<S>>,
}

fn authenticate_session(accepted: &AcceptedLink, auth: core_proto::frames::Auth) -> AuthResponse {
    let Some(request_id) = auth.request_id else {
        accepted.link.on_peer_capabilities(&[]);
        return AuthResponse::refused(None, core_proto::auth::AuthErrorCode::RequestIdRequired);
    };
    accepted
        .link
        .on_peer_capabilities(auth.capabilities.as_deref().unwrap_or_default());
    AuthResponse::accepted(request_id, Vec::new(), Pairing::NotReported)
}

impl<S: Store + 'static> SessionHandler<S> {
    fn admin(&self, frame: &core_proto::frames::AdminRpc) -> AdminRpcResponse {
        let request_id = frame
            .request_id
            .clone()
            .unwrap_or_else(|| core_proto::RequestId::new(""));
        match frame.method.as_deref() {
            Some("node.info") => {
                let mut body = serde_json::Map::new();
                body.insert(
                    "result".into(),
                    serde_json::to_value(self.inner.info()).unwrap_or_default(),
                );
                AdminRpcResponse {
                    request_id: Some(request_id),
                    success: true,
                    error: None,
                    capability: None,
                    body,
                }
            }
            Some(method) => {
                AdminRpcResponse::failed(request_id, format!("Unknown admin method: {method}"))
            }
            None => AdminRpcResponse::failed(request_id, "method is required"),
        }
    }

    fn close_if_revoked(&self, accepted: &AcceptedLink) -> bool {
        let VerifiedPeer::Node(id) = accepted.link.remote() else {
            return false;
        };
        if self.inner.membership.view().is_member(&id) {
            return false;
        }
        accepted.link.close(Closure::PEER_REVOKED.into());
        true
    }

    async fn control(&self, mut accepted: AcceptedLink) {
        let mut authenticated = false;
        while let Some(frame) = accepted.control.recv().await {
            if self.close_if_revoked(&accepted) {
                break;
            }
            let reply = match ControlFrame::parse(frame.as_str()) {
                Err(error) => ControlFrame::Error(ErrorFrame::parse_failure(error.diagnostic())),
                Ok(ControlFrame::Auth(auth)) => {
                    let response = authenticate_session(&accepted, auth);
                    authenticated = response.success;
                    ControlFrame::AuthResponse(response)
                }
                Ok(other) if !authenticated => ControlFrame::Error(ErrorFrame::unauthorized(
                    other.request_id().map(core_proto::RequestId::new).as_ref(),
                )),
                Ok(ControlFrame::AdminRpc(call)) => {
                    ControlFrame::AdminRpcResponse(self.admin(&call))
                }
                Ok(other) => {
                    ControlFrame::Error(ErrorFrame::unknown_command_type(Some(other.type_name())))
                }
            };
            if self.close_if_revoked(&accepted)
                || accepted
                    .link
                    .send_control(Frame::new(reply.to_json()))
                    .await
                    .is_err()
            {
                break;
            }
        }
    }
}

#[async_trait]
impl<S: Store + 'static> ProtocolHandler for SessionHandler<S> {
    async fn serve(&self, accepted: AcceptedLink) {
        let VerifiedPeer::Node(id) = accepted.link.remote() else {
            return self.control(accepted).await;
        };
        // A blocked reader or writer must not keep a revoked session alive.
        let mut members = self.inner.membership.subscribe();
        let link = Arc::clone(&accepted.link);
        tokio::select! {
            biased;
            _ = members.wait_for(|view| !view.is_member(&id)) => {
                link.close(Closure::PEER_REVOKED.into());
            }
            () = self.control(accepted) => {}
        }
    }
}
