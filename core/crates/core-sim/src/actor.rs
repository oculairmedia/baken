//! Each node's agent actor: what a node does for every agent it replicates, built from the pure
//! state machines of core-log and core-placement.
//!
//! - **Holder:** turns and tool calls append through [`AgentLog::append`] after the F4 gate, the
//!   startup probe, the move gate and the quorum self-fence; divergences are recorded as
//!   `divergence` entries.
//! - **Move:** [`MoveSource`] and [`MoveTarget`] driven by `baken/place/1` messages; the checkpoint
//!   is folded with [`StateFold`] and verified by the target the same way. Crashes can be injected
//!   at the nine points of [`MovePoint`].
//! - **Failover:** the evaluator of core-placement each tick, the probe dial, claims with or
//!   without a quorum (votes cast with persisted promises), and restart recovery.
//!
//! Turns are atomic here (a turn appends all its entries in one transaction), so a move's quiesce
//! completes at once.

use std::collections::{BTreeMap, VecDeque};
use std::rc::Rc;

use core_log::driver::Notice;
use core_log::fold::StateFold;
use core_log::hashes::log_id;
use core_log::payload::{Action, ActionState, Checkpoint, kind};
use core_log::{
    AgentLog, DivergenceProjection, EpochOpen, LogError, Payload, Pos, Reason, SignedEntry,
    TouchedConversation,
};
use core_membership::policy::FailoverPolicy;
use core_membership::{MemberStatus, MembershipView};
use core_placement::failover::{self, StartupProbe};
use core_placement::pipeline::{
    MoveOptions, Prepare, SourceEvent, TargetEvent, TargetFacts, TargetPhase, check_prepare,
    check_request, recover_target,
};
use core_placement::voter::{ClaimRequest, VoterView, cast_vote};
use core_placement::wire::MoveId;
use core_placement::{MoveSource, MoveTarget, PlaceMessage, PlacementRecord, SignedVote, Tally};
use core_proto::{AgentId, ConversationId, Epoch, NodeId};
use core_store::{EntryHash, LogId, PayloadState, Store, StoredEntry};

use crate::model::{PARITY, STARTUP_PROBE_MS, STORE_FORMAT, TICK_MS};
use crate::world::{AgentState, MovePoint, Node, PendingClaim, World, crash, send_place};

/// Why a node refused a turn (the input gate, C1 §5.6).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// The node is down.
    Down,
    /// The node has no valid log for the agent.
    NoLog,
    /// The F4 gate fails: the node is not the holder (`not_holder`, `placeless`,
    /// `superseded_unknown`).
    Gate(&'static str),
    /// The holder is moving the agent.
    Moving,
    /// The holder restarted and its startup probe has not finished.
    StartupProbe,
    /// The holder has not heard a majority of voters for `self_fence_ms`.
    SelfFenced,
    /// The log refused the append.
    Log(String),
}

/// Why a move could not start.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MoveRefusal {
    /// The node is down or holds no log.
    NoLog,
    /// core-placement's request check refused it.
    Request(String),
    /// A move or claim is already running.
    Busy,
}

fn read<T>(node: &Node, f: impl FnOnce(&dyn core_store::Txn) -> Result<T, LogError>) -> Option<T> {
    node.store().read(f).ok()
}

/// The placement record of `log` at `node`. Cached on the segment rows, `max_n_seen` and the
/// membership view, which are everything it derives from.
pub(crate) fn record(node: &Node, log: LogId) -> Option<PlacementRecord> {
    let judge = Rc::clone(&node.judge);
    let (segments, max_n) = read(node, |txn| Ok((txn.segments(&log)?, txn.max_n_seen(&log)?)))?;
    let key = (segments, max_n, judge.generation());
    if let Some((cached, record)) = node.record_cache.borrow().get(&log)
        && *cached == key
    {
        return record.clone();
    }
    let record = read(node, |txn| {
        PlacementRecord::derive(&AgentLog::new(log, &*judge), txn)
    })
    .flatten();
    node.record_cache
        .borrow_mut()
        .insert(log, (key, record.clone()));
    record
}

/// The canonical line of `log` at `node`.
pub(crate) fn line(node: &Node, log: LogId) -> Vec<StoredEntry> {
    let judge = Rc::clone(&node.judge);
    read(node, |txn| AgentLog::new(log, &*judge).canonical_line(txn)).unwrap_or_default()
}

/// The decoded payload of a stored entry, when held.
pub(crate) fn payload(node: &Node, entry: &StoredEntry) -> Option<Payload> {
    if entry.payload_state != PayloadState::Stored {
        return None;
    }
    let bytes = read(node, |txn| Ok(txn.blob(&entry.payload_hash)?)).flatten()?;
    Payload::decode(entry.kind, &bytes).ok()
}

fn publish(node: &Node, log: LogId, entries: Vec<EntryHash>) {
    node.hub().publish(
        None,
        &Notice {
            log_id: log,
            entries,
        },
    );
}

fn append(world: &World, node: &Node, log: LogId, payloads: &[Payload]) -> Result<Pos, LogError> {
    let judge = Rc::clone(&node.judge);
    let now = world.now_ms();
    let entries = node.store().write(|txn| {
        let agent_log = AgentLog::new(log, &*judge);
        payloads
            .iter()
            .map(|p| agent_log.append(txn, &node.key, p, now))
            .collect::<Result<Vec<SignedEntry>, LogError>>()
    })?;
    let last = entries.last().map_or(
        Pos {
            seq: 0,
            hash: EntryHash::ZERO,
        },
        |e| Pos {
            seq: e.header().seq,
            hash: e.hash(),
        },
    );
    publish(node, log, entries.iter().map(SignedEntry::hash).collect());
    Ok(last)
}

fn view(node: &Node) -> Option<MembershipView> {
    node.judge.view()
}

fn crash_point(world: &World, name: u8, point: MovePoint) -> bool {
    let armed = world.node(name).st.borrow().crash_at == Some(point);
    if armed {
        world
            .node(name)
            .st
            .borrow_mut()
            .move_log
            .push(format!("crash at {point:?}"));
        crash(world, name);
    }
    armed
}

fn note(world: &World, name: u8, text: String) {
    world.node(name).st.borrow_mut().move_log.push(text);
}

// ----- holder operations -----

/// Creates `agent`'s log at node `name` (the genesis `epoch_open`).
pub(crate) fn create_agent(world: &World, name: u8, agent: &AgentId) -> Result<(), LogError> {
    let node = world.node(name);
    let judge = Rc::clone(&node.judge);
    let now = world.now_ms();
    let open = EpochOpen {
        agent_id: Some(agent.clone()),
        reason: Reason::Genesis,
        prior_epoch: None,
        votes: Vec::new(),
        store_format: STORE_FORMAT,
        runtime_parity: Some(PARITY.into()),
        prior_head_seen: None,
        uncertain: Vec::new(),
    };
    let entry = node
        .store()
        .write(|txn| AgentLog::for_agent(agent, &*judge).genesis(txn, &node.key, open, now))?;
    publish(node, log_id(agent), vec![entry.hash()]);
    Ok(())
}

fn gate(node: &Node, log: LogId) -> Result<(), Refusal> {
    let st = node.st.borrow();
    if !st.up {
        return Err(Refusal::Down);
    }
    drop(st);
    let record = record(node, log).ok_or(Refusal::NoLog)?;
    let me = node.id;
    let g = record.gate(&me, false);
    if !g.accepts() {
        return Err(Refusal::Gate(g.name()));
    }
    let st = node.st.borrow();
    if !st.resumed {
        return Err(Refusal::StartupProbe);
    }
    let agent = st.agents.get(&log);
    if agent.is_some_and(|a| a.moving) {
        return Err(Refusal::Moving);
    }
    if agent.is_some_and(|a| a.self_fenced) {
        return Err(Refusal::SelfFenced);
    }
    Ok(())
}

/// Folds the canonical line (skipping entries whose payload is not held, which prune keeps
/// equivalent).
pub(crate) fn fold_line(node: &Node, line: &[StoredEntry]) -> (StateFold, BTreeMap<String, u64>) {
    let mut fold = StateFold::new();
    let mut feed_heads = BTreeMap::new();
    for entry in line {
        if let Some(p) = payload(node, entry) {
            if let Payload::FeedAppend {
                conversation_id,
                feed_seq,
                ..
            } = &p
            {
                let head = feed_heads
                    .entry(conversation_id.as_str().to_owned())
                    .or_insert(0);
                *head = (*head).max(*feed_seq);
            }
            let _ = fold.apply(&p);
        }
    }
    (fold, feed_heads)
}

/// Runs a turn of `n` messages in conversation `conv` at node `name`: per message a `file_append`
/// to the conversation's `messages.jsonl` and a `feed_append`, the last one closing the turn.
pub(crate) fn turn(
    world: &World,
    name: u8,
    agent: &AgentId,
    conv: &str,
    n: usize,
) -> Result<Pos, Refusal> {
    let node = world.node(name);
    let log = log_id(agent);
    gate(node, log)?;
    let line = line(node, log);
    let (fold, heads) = fold_line(node, &line);
    let path = format!("conversations/{conv}/messages.jsonl");
    let mut offset = fold.file(&path).map_or(0, |f| f.len() as u64);
    let feed_head = heads.get(conv).copied().unwrap_or(0);
    let now = world.now_ms();
    let turn_id = format!("turn-{name}-{now}-{}", line.len());
    let mut payloads = Vec::with_capacity(n * 2);
    for i in 0..n {
        let text = format!(
            "{{\"node\":{name},\"t\":{now},\"seq\":{},\"i\":{i}}}\n",
            line.len()
        );
        payloads.push(Payload::FileAppend {
            path: path.clone(),
            offset,
            bytes: text.clone().into_bytes(),
        });
        offset += text.len() as u64;
        payloads.push(Payload::FeedAppend {
            conversation_id: ConversationId::new(conv),
            feed_seq: feed_head + i as u64 + 1,
            turn: turn_id.clone(),
            entry_kind: if i + 1 == n {
                core_log::prune::TURN_CLOSED.into()
            } else {
                "stream_delta".into()
            },
            entry: text.into_bytes(),
            replaces_feed_seq: None,
        });
    }
    append(world, node, log, &payloads).map_err(|e| Refusal::Log(e.to_string()))
}

/// Appends arbitrary payloads as holder (file puts, tool-call statuses), through the same gate.
pub(crate) fn write(
    world: &World,
    name: u8,
    agent: &AgentId,
    payloads: &[Payload],
) -> Result<Pos, Refusal> {
    let node = world.node(name);
    let log = log_id(agent);
    gate(node, log)?;
    append(world, node, log, payloads).map_err(|e| Refusal::Log(e.to_string()))
}

/// Actions started on `line` and never finished there (C1 §5.9 uncertain actions).
pub(crate) fn uncertain(node: &Node, line: &[StoredEntry]) -> Vec<Action> {
    let mut open: BTreeMap<String, Action> = BTreeMap::new();
    for entry in line.iter().filter(|e| e.kind == kind::ACTION_STATUS) {
        if let Some(Payload::ActionStatus {
            idempotency_key,
            tool_call_id,
            conversation_id,
            state,
        }) = payload(node, entry)
        {
            if state == ActionState::Started {
                open.insert(
                    idempotency_key.clone(),
                    Action {
                        idempotency_key,
                        tool_call_id,
                        conversation_id,
                        started_at: Pos {
                            seq: entry.seq,
                            hash: entry.entry_hash,
                        },
                    },
                );
            } else {
                open.remove(&idempotency_key);
            }
        }
    }
    open.into_values().collect()
}

fn claim(
    world: &World,
    name: u8,
    log: LogId,
    open: &EpochOpen,
    parent: Pos,
) -> Result<SignedEntry, LogError> {
    let node = world.node(name);
    let judge = Rc::clone(&node.judge);
    let now = world.now_ms();
    let (entry, _) = node
        .store()
        .write(|txn| AgentLog::new(log, &*judge).claim(txn, &node.key, open, parent, now))?;
    publish(node, log, vec![entry.hash()]);
    node.st.borrow_mut().dirty.insert(log);
    note(
        world,
        name,
        format!(
            "claimed {:?} n={} at {now}",
            open.reason,
            entry.header().epoch.n
        ),
    );
    Ok(entry)
}

fn takeover_open(
    node: &Node,
    log: LogId,
    record: &PlacementRecord,
    reason: Reason,
    votes: Vec<core_proto::bcbor::Value>,
) -> EpochOpen {
    let line = line(node, log);
    EpochOpen {
        agent_id: None,
        reason,
        prior_epoch: Some(record.epoch),
        votes,
        store_format: STORE_FORMAT,
        runtime_parity: Some(PARITY.into()),
        prior_head_seen: Some(record.tip),
        uncertain: uncertain(node, &line),
    }
}

/// A manual claim (`takeover` or `takeover_forced`) at node `name`.
pub(crate) fn manual_claim(
    world: &World,
    name: u8,
    agent: &AgentId,
    reason: Reason,
) -> Result<(), String> {
    let node = world.node(name);
    let log = log_id(agent);
    let record = record(node, log).ok_or("no log")?;
    let policy = view(node).ok_or("no membership")?.policy().clone();
    if reason == Reason::Takeover && policy.quorum.is_some() {
        start_quorum_claim(world, name, log, &record, reason, &policy);
        return Ok(());
    }
    let open = takeover_open(node, log, &record, reason, Vec::new());
    claim(world, name, log, &open, record.tip)
        .map(|_| ())
        .map_err(|e| e.to_string())
}

// ----- moves -----

/// Starts moving `agent` from node `name` (the holder) to `target`.
pub(crate) fn start_move(
    world: &World,
    name: u8,
    agent: &AgentId,
    target: NodeId,
) -> Result<(), MoveRefusal> {
    let node = world.node(name);
    let log = log_id(agent);
    if !node.is_up() {
        return Err(MoveRefusal::NoLog);
    }
    let record = record(node, log).ok_or(MoveRefusal::NoLog)?;
    let view = view(node).ok_or(MoveRefusal::NoLog)?;
    check_request(&record, &view, &node.id, &target)
        .map_err(|r| MoveRefusal::Request(format!("{r:?}")))?;
    {
        let st = node.st.borrow();
        if st
            .agents
            .get(&log)
            .is_some_and(|a| a.source.is_some() || a.claim.is_some())
        {
            return Err(MoveRefusal::Busy);
        }
    }
    let now = world.now_ms();
    let (source, actions) = MoveSource::start(
        &record,
        target,
        STORE_FORMAT,
        PARITY.into(),
        MoveOptions {
            quiesce_timeout_ms: view.policy().quiesce_timeout_ms,
            stop_turn: false,
        },
        now,
    );
    let id = MoveId::for_source(node.store().as_ref(), log, source.prepare().proposed, false)
        .map_err(|e| MoveRefusal::Request(e.to_string()))?;
    agent_mut(node, log, |a| a.transfer = Some(id));
    note(world, name, format!("move to {target} started at {now}"));
    Handoff::new(world, name, log, target).source(source, actions, VecDeque::new());
    Ok(())
}

pub(crate) fn checkpoint_payload(node: &Node, log: LogId) -> Payload {
    let line = line(node, log);
    let (fold, heads) = fold_line(node, &line);
    Payload::Checkpoint(Checkpoint {
        manifest: fold.manifest(),
        refs: fold.refs(),
        feed_heads: heads
            .into_iter()
            .map(|(conv, seq)| (ConversationId::new(conv), seq))
            .collect(),
        store_format: STORE_FORMAT,
        runtime_parity: PARITY.into(),
        h1_violations: Vec::new(),
    })
}

fn send_commit(world: &World, name: u8, log: LogId, target: NodeId, seal: Pos) {
    let node = world.node(name);
    let Some(entry) = read(node, |txn| Ok(txn.entry(&seal.hash)?)).flatten() else {
        return;
    };
    let Ok(signed) = SignedEntry::from_stored(&entry) else {
        return;
    };
    let Some(record) = record(node, log) else {
        return;
    };
    let core_store::PlacementState::SealedTo(proposed) = record.state else {
        return;
    };
    let Ok(id) = MoveId::for_source(node.store().as_ref(), log, proposed, true) else {
        return;
    };
    let now = world.now_ms();
    agent_mut(node, log, |a| a.last_commit_ms = Some(now));
    send_place(
        world,
        name,
        target,
        &PlaceMessage::Commit {
            id,
            seal: signed.to_bytes(),
        },
    );
}

fn agent_mut(node: &Node, log: LogId, f: impl FnOnce(&mut AgentState)) {
    f(node.st.borrow_mut().agents.entry(log).or_default());
}

/// The target's view of one move.
fn find_checkpoint(node: &Node, log: LogId, from: Epoch, after_seq: u64) -> Option<Pos> {
    let line = line(node, log);
    let checkpoint = line
        .iter()
        .rev()
        .find(|e| e.kind == kind::CHECKPOINT && e.epoch == from && e.seq > after_seq)?;
    let complete = line
        .iter()
        .take_while(|e| e.seq <= checkpoint.seq)
        .all(StoredEntry::payload_complete);
    complete.then_some(Pos {
        seq: checkpoint.seq,
        hash: checkpoint.entry_hash,
    })
}

/// Materializes the canonical line below `checkpoint` and compares it with the checkpoint.
fn verify(node: &Node, log: LogId, checkpoint: Pos) -> bool {
    let line = line(node, log);
    let Some(entry) = line.iter().find(|e| e.entry_hash == checkpoint.hash) else {
        return false;
    };
    let Some(Payload::Checkpoint(expected)) = payload(node, entry) else {
        return false;
    };
    let before: Vec<StoredEntry> = line
        .iter()
        .take_while(|e| e.seq < checkpoint.seq)
        .cloned()
        .collect();
    let (fold, _) = fold_line(node, &before);
    fold.matches(&expected) && !node.st.borrow().corrupt_materialize
}

fn move_open(prior_epoch: Epoch) -> EpochOpen {
    EpochOpen {
        agent_id: None,
        reason: Reason::Move,
        prior_epoch: Some(prior_epoch),
        votes: Vec::new(),
        store_format: STORE_FORMAT,
        runtime_parity: Some(PARITY.into()),
        prior_head_seen: None,
        uncertain: Vec::new(),
    }
}

/// The target's machine plus what it needs that the machine keeps private.
#[derive(Debug)]
pub(crate) struct TargetMove {
    pub(crate) id: MoveId,
    pub(crate) source: NodeId,
    pub(crate) from: Epoch,
    pub(crate) complete: Pos,
    pub(crate) machine: MoveTarget,
}

// ----- quorum claims -----

fn start_quorum_claim(
    world: &World,
    name: u8,
    log: LogId,
    record: &PlacementRecord,
    reason: Reason,
    policy: &FailoverPolicy,
) {
    let Some(quorum) = policy.quorum.clone() else {
        return;
    };
    let node = world.node(name);
    let now = world.now_ms();
    let request = ClaimRequest {
        log_id: log,
        epoch: Epoch {
            n: record.max_n_seen + 1,
            claimant: node.id,
        },
        parent: record.tip,
        manual: reason == Reason::Takeover,
    };
    let mut tally = Tally::new(request, quorum.clone());
    if quorum.voters.contains(&node.id)
        && let Some(vote) = vote(world, name, &request)
    {
        tally.add(vote);
    }
    let attempt = node
        .st
        .borrow()
        .agents
        .get(&log)
        .map_or(0, |a| a.claim_attempt);
    let wait = policy
        .stagger_ms
        .max(TICK_MS)
        .saturating_mul(1 << attempt.min(16));
    agent_mut(node, log, |a| {
        a.claim = Some(PendingClaim {
            tally,
            reason,
            prior: record.epoch,
            parent: record.tip,
            deadline_ms: now + wait,
        });
    });
    for voter in quorum.voters.iter().filter(|v| **v != node.id) {
        send_place(
            world,
            name,
            *voter,
            &PlaceMessage::ClaimRequest {
                log_id: log,
                epoch: request.epoch,
                parent: request.parent,
                reason,
            },
        );
    }
    try_certified_claim(world, name, log);
}

fn try_certified_claim(world: &World, name: u8, log: LogId) {
    let node = world.node(name);
    let ready = {
        let st = node.st.borrow();
        st.agents.get(&log).and_then(|a| {
            a.claim
                .as_ref()
                .and_then(|c| c.tally.certificate().map(|cert| (cert, c.clone())))
        })
    };
    let Some((certificate, pending)) = ready else {
        return;
    };
    agent_mut(node, log, |a| a.claim = None);
    let Some(record) = record(node, log) else {
        return;
    };
    let open = EpochOpen {
        votes: certificate,
        prior_epoch: Some(pending.prior),
        ..takeover_open(node, log, &record, pending.reason, Vec::new())
    };
    match claim(world, name, log, &open, pending.parent) {
        Ok(_) => agent_mut(node, log, |a| a.claim_attempt = 0),
        Err(error) => note(world, name, format!("certified claim refused: {error}")),
    }
}

/// Casts this node's vote for `request` (V1-V4), persisting the promise first.
fn vote(world: &World, name: u8, request: &ClaimRequest) -> Option<core_placement::SignedVote> {
    let node = world.node(name);
    let view = view(node)?;
    let record = record(node, request.log_id)?;
    let line = line(node, request.log_id);
    let now = world.now_ms();
    let holder = record.holder();
    let holder_heard_ms = match holder {
        Some(h) if h == node.id => Some(now),
        Some(h) => node.st.borrow().heard.get(&h).copied(),
        None => None,
    };
    let voter_view = VoterView {
        me: node.id,
        policy: view.policy(),
        line: &line,
        complete_seq: record.tip.seq,
        holder_heard_ms,
        now_ms: now,
    };
    node.store()
        .write(|txn| {
            cast_vote(txn, &node.key, request, &voter_view)
                .map_err(|e| core_store::StoreError::Invalid(e.to_string()))
        })
        .ok()
}

// ----- messages -----

/// Handles one `baken/place/1` message from `peer` at node `name`.
pub(crate) fn on_place(world: &Rc<World>, name: u8, peer: NodeId, message: PlaceMessage) {
    let node = world.node(name);
    if !node.is_up() {
        return;
    }
    node.st.borrow_mut().heard.insert(peer, world.now_ms());
    let source_event = |id, event| on_source_event(world, name, peer, id, event);
    match message {
        PlaceMessage::Prepare {
            probe,
            attempt,
            log_id,
            from,
            proposed,
            store_format,
            runtime_parity,
        } => {
            if probe {
                let id = MoveId {
                    log_id,
                    proposed,
                    attempt,
                };
                reply_to_prepare_probe(world, name, peer, id);
            } else {
                let prepare = Prepare {
                    log_id,
                    from,
                    proposed,
                    store_format,
                    runtime_parity,
                };
                on_prepare(world, name, peer, (prepare, attempt));
            }
        }
        PlaceMessage::Prepared { id, complete } => {
            source_event(id, SourceEvent::Prepared { complete });
        }
        PlaceMessage::Refused { id, reason, .. } => source_event(id, SourceEvent::Refused(reason)),
        PlaceMessage::Verified { id, checkpoint } => {
            source_event(id, SourceEvent::Verified(checkpoint));
        }
        PlaceMessage::VerifyFailed { id, .. } => source_event(id, SourceEvent::VerifyFailed),
        PlaceMessage::Abort { id, reason } if id.proposed.claimant == peer => {
            source_event(id, SourceEvent::PeerAborted(reason));
        }
        PlaceMessage::Abort { id, reason } => abort_target(world, name, peer, id, reason),
        PlaceMessage::Commit { id, seal } => {
            if commit_matches_transfer(node.id, peer, id, &seal) {
                on_commit(world, name, &seal);
            }
        }
        other => on_coordination_message(world, name, peer, other),
    }
}

fn on_coordination_message(world: &Rc<World>, name: u8, peer: NodeId, message: PlaceMessage) {
    match message {
        PlaceMessage::ClaimRequest {
            log_id,
            epoch,
            parent,
            reason,
        } => {
            let request = ClaimRequest {
                log_id,
                epoch,
                parent,
                manual: reason == Reason::Takeover,
            };
            on_claim_request(world, name, peer, &request);
        }
        PlaceMessage::ClaimVote { vote } => on_claim_vote(world, name, world.node(name), vote),
        PlaceMessage::ClaimRefused { .. }
        | PlaceMessage::MoveRequest { .. }
        | PlaceMessage::Fenced(_)
        | PlaceMessage::MoveCheck { .. }
        | PlaceMessage::MoveCheckResult { .. } => {}
        _ => unreachable!("transfer messages are dispatched separately"),
    }
}

fn commit_matches_transfer(target: NodeId, peer: NodeId, id: MoveId, seal: &[u8]) -> bool {
    id.proposed.claimant == target
        && SignedEntry::from_bytes(seal).is_ok_and(|entry| {
            entry.header().log_id == id.log_id && entry.header().epoch.claimant == peer
        })
}

fn reply_to_prepare_probe(world: &Rc<World>, name: u8, peer: NodeId, id: MoveId) {
    if !world
        .node(name)
        .st
        .borrow()
        .targets
        .get(&id.log_id)
        .is_some_and(|t| t.id == id && t.source == peer)
    {
        send_place(
            world,
            name,
            peer,
            &PlaceMessage::Abort {
                id,
                reason: "not_prepared".into(),
            },
        );
    }
}

fn on_claim_request(world: &Rc<World>, name: u8, peer: NodeId, request: &ClaimRequest) {
    let reply = vote(world, name, request).map_or(
        PlaceMessage::ClaimRefused {
            reason: "refused".into(),
        },
        |vote| PlaceMessage::ClaimVote { vote },
    );
    send_place(world, name, peer, &reply);
}

fn on_claim_vote(world: &Rc<World>, name: u8, node: &Node, vote: SignedVote) {
    let log = vote.vote().log_id;
    agent_mut(node, log, |a| {
        if let Some(c) = a.claim.as_mut() {
            c.tally.add(vote);
        }
    });
    try_certified_claim(world, name, log);
}

fn on_source_event(world: &World, name: u8, peer: NodeId, id: MoveId, event: SourceEvent) {
    let node = world.node(name);
    let log = id.log_id;
    if peer != id.proposed.claimant
        || !node
            .st
            .borrow()
            .agents
            .get(&log)
            .is_some_and(|a| a.transfer == Some(id))
    {
        return;
    }
    let Some((target, source)) = agent_take_source(node, log) else {
        return;
    };
    Handoff::new(world, name, log, target).source(source, Vec::new(), VecDeque::from([event]));
}

fn on_prepare(world: &World, name: u8, peer: NodeId, incoming: (Prepare, u64)) {
    let (prepare, attempt) = incoming;
    if prepare.from.claimant != peer {
        return;
    }

    let id = MoveId {
        log_id: prepare.log_id,
        proposed: prepare.proposed,
        attempt,
    };
    let node = world.node(name);
    let log_id = prepare.log_id;
    let Some(view) = view(node) else { return };
    let record = record(node, log_id);
    let facts = TargetFacts {
        store_format: STORE_FORMAT,
        runtime_parity: PARITY.into(),
        missing_profiles: Vec::new(),
        h1_violations: Vec::new(),
        path_conflicts: Vec::new(),
        replica: record.as_ref().map(|r| r.tip),
    };
    let checked = check_prepare(&prepare, &view, &node.id, &facts).and_then(|complete| {
        if !record.is_some_and(|r| {
            r.epoch == prepare.from
                && r.may_append(&peer)
                && r.max_n_seen.checked_add(1) == Some(id.proposed.n)
        }) {
            return Err(core_placement::pipeline::PrepareRefusal::BadEpoch);
        }
        prepare_target(
            &mut node.st.borrow_mut().targets,
            prepare,
            id,
            (complete, world.now_ms()),
        )
    });
    match checked {
        Ok(complete) => {
            send_place(world, name, peer, &PlaceMessage::Prepared { id, complete });
            crash_point(world, name, MovePoint::TargetAfterPrepared);
        }
        Err(refusal) => send_place(
            world,
            name,
            peer,
            &PlaceMessage::Refused {
                id,
                reason: refusal.code().into(),
                detail: refusal.detail(),
            },
        ),
    }
}

fn prepare_target(
    targets: &mut BTreeMap<LogId, TargetMove>,
    prepare: Prepare,
    id: MoveId,
    incoming: (Pos, u64),
) -> Result<Pos, core_placement::pipeline::PrepareRefusal> {
    use core_placement::pipeline::PrepareRefusal;
    let (complete, now) = incoming;
    let from = prepare.from;
    if let Some(target) = targets.get(&id.log_id) {
        if target.from != from
            || target.id.proposed != id.proposed
            || target.id.attempt > id.attempt
        {
            return Err(PrepareRefusal::BadEpoch);
        }
        if target.id == id {
            return Ok(target.complete);
        }
    }
    targets.insert(
        id.log_id,
        TargetMove {
            id,
            source: from.claimant,
            from,
            complete,
            machine: MoveTarget::new(prepare, now),
        },
    );
    Ok(complete)
}

fn abort_target(world: &World, name: u8, peer: NodeId, id: MoveId, reason: String) {
    let node = world.node(name);
    let log = id.log_id;
    if !node
        .st
        .borrow()
        .targets
        .get(&log)
        .is_some_and(|t| t.id == id && t.source == peer)
    {
        return;
    }
    let mv = node.st.borrow_mut().targets.remove(&log);
    if let Some(mv) = mv {
        Handoff::new(world, name, log, mv.source)
            .target(mv, vec![TargetEvent::PeerAborted(reason)]);
    }
}

fn on_commit(world: &World, name: u8, seal: &[u8]) {
    let node = world.node(name);
    let Ok(entry) = SignedEntry::from_bytes(seal) else {
        return;
    };
    let log = entry.header().log_id;
    let pos = Pos {
        seq: entry.header().seq,
        hash: entry.hash(),
    };
    if node.st.borrow().targets.contains_key(&log) {
        agent_mut(node, log, |a| a.pending_commit = Some(pos));
        target_tick(world, name, log);
    } else {
        recover(world, name, log);
    }
}

fn agent_take_source(node: &Node, log: LogId) -> Option<(NodeId, MoveSource)> {
    node.st
        .borrow_mut()
        .agents
        .get_mut(&log)
        .and_then(|a| a.source.take())
}

mod agent_tick;
mod handoff;
use handoff::Handoff;

// ----- the tick -----

/// Runs node `name`'s actor once.
pub(crate) fn tick(world: &Rc<World>, name: u8) {
    let node = world.node(name);
    if !node.is_up() {
        return;
    }
    let now = world.now_ms();
    let Some(view) = view(node) else {
        return;
    };
    {
        let mut st = node.st.borrow_mut();
        let peers: Vec<NodeId> = st.sessions.keys().copied().collect();
        for peer in peers {
            st.heard.insert(peer, now);
        }
    }
    startup_probe(world, name, &view, now);
    let logs = read(node, |txn| Ok(txn.logs()?)).unwrap_or_default();
    for log in logs {
        if !node.is_up() {
            return;
        }
        if !node.st.borrow().recovered {
            recover(world, name, log);
        }
        agent_tick::Tick {
            world,
            name,
            view: &view,
            now,
        }
        .run(log);
    }
    if node.is_up() {
        let mut st = node.st.borrow_mut();
        st.recovered = true;
        st.all_dirty = false;
    }
}

fn probe_answer(majority: bool, answered: bool) -> StartupProbe {
    if majority {
        StartupProbe::MajorityAnswered
    } else if answered {
        StartupProbe::PeerAnswered
    } else {
        StartupProbe::NoAnswer
    }
}

fn startup_probe(world: &World, name: u8, view: &MembershipView, now: u64) {
    let node = world.node(name);
    let mut st = node.st.borrow_mut();
    if st.resumed {
        return;
    }
    let policy = view.policy();
    let settled = now.saturating_sub(st.started_ms) >= 2 * TICK_MS;
    let answered = settled && !st.sessions.is_empty();
    let majority = policy.quorum.as_ref().is_some_and(|quorum| {
        let heard = quorum
            .voters
            .iter()
            .filter(|v| **v == node.id || st.sessions.contains_key(v))
            .count() as u64;
        settled && heard >= quorum.required
    });
    let probe = probe_answer(majority, answered);
    let timed_out = now.saturating_sub(st.started_ms) >= STARTUP_PROBE_MS;
    let ready = probe != StartupProbe::NoAnswer || timed_out;
    if ready && failover::may_resume(policy, probe) {
        st.resumed = true;
    }
}

/// Restart recovery from the log alone (C1 §5.5 crash table): a target that finds a seal addressed
/// to it writes its `epoch_open`.
fn recover(world: &World, name: u8, log: LogId) {
    let node = world.node(name);
    let Some(record) = record(node, log) else {
        return;
    };
    if let core_placement::TargetRecovery::WriteOpen {
        prior_epoch, seal, ..
    } = recover_target(&record, &node.id)
    {
        let _ = claim(world, name, log, &move_open(prior_epoch), seal);
    }
}

fn target_tick(world: &World, name: u8, log: LogId) {
    let node = world.node(name);
    let Some(mv) = node.st.borrow_mut().targets.remove(&log) else {
        return;
    };
    let mut events = vec![TargetEvent::Tick];
    if matches!(mv.machine.phase(), TargetPhase::AwaitingCheckpoint { .. })
        && let Some(checkpoint) = find_checkpoint(node, log, mv.from, mv.complete.seq)
    {
        events.push(TargetEvent::CheckpointComplete(checkpoint));
    }
    let pending = node
        .st
        .borrow()
        .agents
        .get(&log)
        .and_then(|a| a.pending_commit);
    if let Some(seal) = pending {
        let stored = read(node, |txn| Ok(txn.entry(&seal.hash)?))
            .flatten()
            .and_then(|e| payload(node, &e));
        if let Some(Payload::EpochSeal(s)) = stored
            && s.next_epoch.is_some_and(|e| e.claimant == node.id)
        {
            events.push(TargetEvent::Commit {
                seal,
                checkpoint: s.checkpoint,
            });
        }
    }
    Handoff::new(world, name, log, mv.source).target(mv, events);
}

fn record_divergences(world: &World, name: u8, log: LogId, view: &MembershipView) {
    let node = world.node(name);
    let judge = Rc::clone(&node.judge);
    let Some(analysis) = read(node, |txn| AgentLog::new(log, &*judge).analyze(txn)) else {
        return;
    };
    let Some(agent) = analysis.agent_id.clone() else {
        return;
    };
    // A divergence any holder already recorded on the line is not recorded twice.
    for divergence in &analysis.divergences {
        if divergence.recorded_entry.is_some() {
            continue;
        }
        let id = divergence.inputs.id();
        let tail: Vec<StoredEntry> = divergence
            .tail
            .iter()
            .filter_map(|h| read(node, |txn| Ok(txn.entry(h)?)).flatten())
            .collect();
        let stranded = divergence.inputs.stranded_epoch.claimant;
        let projection = DivergenceProjection {
            conversations: touched_conversations(node, &tail, &agent),
            memfs_branches: Vec::new(),
            uncertain: uncertain(node, &tail),
            from_revoked: view.status(&stranded) == Some(MemberStatus::Revoked),
        };
        let now = world.now_ms();
        let written = node.store().write(|txn| {
            AgentLog::new(log, &*judge).record_divergence(
                txn,
                &node.key,
                divergence,
                &projection,
                now,
            )
        });
        match written {
            Ok(entry) => {
                publish(node, log, vec![entry.hash()]);
                note(world, name, format!("recorded divergence {id:?} at {now}"));
            }
            Err(error) => note(world, name, format!("divergence not recorded: {error}")),
        }
    }
}

fn touched_conversations(
    node: &Node,
    tail: &[StoredEntry],
    agent: &AgentId,
) -> Vec<TouchedConversation> {
    let mut conversations: BTreeMap<String, TouchedConversation> = BTreeMap::new();
    for entry in tail {
        let conv = match payload(node, entry) {
            Some(Payload::FeedAppend {
                conversation_id, ..
            }) => Some(conversation_id.as_str().to_owned()),
            Some(Payload::FileAppend { path, .. } | Payload::FilePut { path, .. }) => path
                .strip_prefix("conversations/")
                .and_then(|rest| rest.split('/').next())
                .map(str::to_owned),
            _ => None,
        };
        if let Some(conv) = conv {
            conversations
                .entry(conv.clone())
                .or_insert_with(|| TouchedConversation {
                    conversation_id: ConversationId::new(conv),
                    last_common_message_id: None,
                    owner: agent.clone(),
                });
        }
    }
    conversations.into_values().collect()
}

#[cfg(test)]
mod attempt_tests {
    use super::*;
    use crate::model::node_id;
    #[test]
    fn delayed_prepare_cannot_rewind_a_newer_target() {
        let log_id = log_id(&AgentId::new("agent-attempt"));
        let from = Epoch {
            n: 1,
            claimant: node_id(1),
        };
        let proposed = Epoch {
            n: 2,
            claimant: node_id(2),
        };
        let prepare = Prepare {
            log_id,
            from,
            proposed,
            store_format: STORE_FORMAT,
            runtime_parity: PARITY.into(),
        };
        let id = MoveId {
            log_id,
            proposed,
            attempt: 2,
        };
        let initial = Pos {
            seq: 1,
            hash: EntryHash::from_bytes([1; 32]),
        };
        let later = Pos {
            seq: 2,
            hash: EntryHash::from_bytes([2; 32]),
        };
        let mut targets = BTreeMap::new();
        let accept = |targets: &mut BTreeMap<LogId, TargetMove>, attempt, complete| {
            prepare_target(
                targets,
                prepare.clone(),
                MoveId { attempt, ..id },
                (complete, 10),
            )
        };
        assert_eq!(accept(&mut targets, 2, initial), Ok(initial));
        assert!(accept(&mut targets, 1, later).is_err());
        assert_eq!(accept(&mut targets, 2, later), Ok(initial));
        assert_eq!(targets[&log_id].id, id);
        assert_eq!(accept(&mut targets, 3, later), Ok(later));
        assert_eq!(targets[&log_id].id.attempt, 3);
    }
}
