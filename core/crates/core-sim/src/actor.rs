//! Each node's agent actor: what a node does for every agent it replicates, built from the pure
//! state machines of core-log and core-placement.
//!
//! - **Holder:** turns and tool calls append through [`AgentLog::append`] after the F4 gate, the
//!   startup probe and the quorum self-fence; divergences are recorded as
//!   `divergence` entries.
//! - **Failover:** the evaluator of core-placement each tick, the probe dial, and claims.
//!
//! Turns are atomic here (a turn appends all its entries in one transaction), so a move's quiesce
//! completes at once.

use std::collections::BTreeMap;
use std::rc::Rc;

use core_log::driver::Notice;
use core_log::fold::StateFold;
use core_log::hashes::log_id;
use core_log::payload::{Action, ActionState, Checkpoint, kind};
use core_log::{
    AgentLog, DivergenceProjection, EpochOpen, LogError, Payload, Pos, Reason, SignedEntry,
    TouchedConversation,
};
use core_membership::{MemberStatus, MembershipView};
use core_placement::failover::{
    self, FailoverDecision, FailoverInput, Liveness, PeerFacts, StartupProbe,
};
use core_placement::{PlaceMessage, PlacementRecord};
use core_proto::{AgentId, ConversationId, NodeId};
use core_store::{EntryHash, LogId, PayloadState, PlacementState, Store, StoredEntry};

use crate::model::{PARITY, PROBE_INTERVAL_MS, STARTUP_PROBE_MS, STORE_FORMAT, TICK_MS};
use crate::world::{AgentState, Node, World, probe};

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
    let open = takeover_open(node, log, &record, reason, Vec::new());
    claim(world, name, log, &open, record.tip)
        .map(|_| ())
        .map_err(|e| e.to_string())
}

// ----- checkpoints -----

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

fn agent_mut(node: &Node, log: LogId, f: impl FnOnce(&mut AgentState)) {
    f(node.st.borrow_mut().agents.entry(log).or_default());
}

// ----- messages -----

/// A `baken/place/1` message from `peer`: it proves `peer` is alive.
pub(crate) fn on_place(world: &Rc<World>, name: u8, peer: NodeId, _message: PlaceMessage) {
    let node = world.node(name);
    if !node.is_up() {
        return;
    }
    node.st.borrow_mut().heard.insert(peer, world.now_ms());
}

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
        agent_tick(world, name, log, &view, now);
    }
    if node.is_up() {
        let mut st = node.st.borrow_mut();
        st.all_dirty = false;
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
    let probe = match &policy.quorum {
        Some(quorum) => {
            let heard = quorum
                .voters
                .iter()
                .filter(|v| **v == node.id || st.sessions.contains_key(v))
                .count() as u64;
            if settled && heard >= quorum.required {
                StartupProbe::MajorityAnswered
            } else if answered {
                StartupProbe::PeerAnswered
            } else {
                StartupProbe::NoAnswer
            }
        }
        None if answered => StartupProbe::PeerAnswered,
        None => StartupProbe::NoAnswer,
    };
    let timed_out = now.saturating_sub(st.started_ms) >= STARTUP_PROBE_MS;
    if (probe != StartupProbe::NoAnswer || timed_out) && failover::may_resume(policy, probe) {
        st.resumed = true;
    }
}

#[allow(clippy::too_many_lines)]
fn agent_tick(world: &Rc<World>, name: u8, log: LogId, view: &MembershipView, now: u64) {
    let node = world.node(name);
    let Some(record) = record(node, log) else {
        return;
    };
    let policy = view.policy().clone();
    let me = node.id;

    // Holder duties.
    let holding = record.may_append(&me);
    let heard = node.st.borrow().heard.clone();
    let fenced = holding && failover::self_fenced(&policy, &me, &heard, now);
    agent_mut(node, log, |a| a.self_fenced = fenced);
    if holding {
        let ready = {
            let st = node.st.borrow();
            st.resumed
        };
        let dirty = {
            let mut st = node.st.borrow_mut();
            st.all_dirty || st.dirty.remove(&log)
        };
        if ready && dirty {
            record_divergences(world, name, log, view);
        }
        return;
    }

    // Failover.
    let watched = match record.state {
        PlacementState::SealedTo(next) => next.claimant,
        _ => record.epoch.claimant,
    };
    let facts = PeerFacts {
        classes: world.nodes.values().map(|n| (n.id, n.spec.class)).collect(),
        complete_seq: BTreeMap::new(),
    };
    let (last_heard_ms, last_dial_failure_ms, connected) = {
        let st = node.st.borrow();
        (
            st.heard.get(&watched).copied().unwrap_or(st.started_ms),
            st.dial_failures.get(&watched).copied(),
            st.sessions.keys().copied().collect::<Vec<_>>(),
        )
    };
    let peer_heard_ms = connected
        .iter()
        .filter_map(|peer| world.name_of(peer))
        .filter_map(|peer| world.node(peer).st.borrow().heard.get(&watched).copied())
        .max();
    let decision = failover::evaluate(&FailoverInput {
        view,
        placement: &record,
        me,
        facts: &facts,
        liveness: Liveness {
            last_heard_ms,
            last_dial_failure_ms,
            peer_heard_ms,
        },
        runtime_parity_matches: true,
        now_ms: now,
    });
    match decision {
        FailoverDecision::Probe { .. } => {
            let due = node
                .st
                .borrow()
                .last_probe
                .get(&watched)
                .is_none_or(|t| now >= t + PROBE_INTERVAL_MS);
            if due {
                node.st.borrow_mut().last_probe.insert(watched, now);
                probe(world, name, watched);
            }
        }
        FailoverDecision::Claim { .. } => {
            let open = takeover_open(node, log, &record, Reason::Failover, Vec::new());
            if let Err(error) = claim(world, name, log, &open, record.tip) {
                note(world, name, format!("failover claim refused: {error}"));
            }
        }
        FailoverDecision::Wait { .. } | FailoverDecision::Idle(_) => {}
    }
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
    // A divergence another holder already recorded on the line is not recorded twice.
    let recorded: Vec<core_store::DivergenceId> = analysis
        .line
        .iter()
        .filter(|e| e.kind == kind::DIVERGENCE)
        .filter_map(|e| match payload(node, e) {
            Some(Payload::Divergence(d)) => Some(d.divergence_id),
            _ => None,
        })
        .collect();
    for divergence in &analysis.divergences {
        let id = divergence.inputs.id();
        if recorded.contains(&id) {
            continue;
        }
        let tail: Vec<StoredEntry> = divergence
            .tail
            .iter()
            .filter_map(|h| read(node, |txn| Ok(txn.entry(h)?)).flatten())
            .collect();
        let mut conversations: BTreeMap<String, TouchedConversation> = BTreeMap::new();
        for entry in &tail {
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
        let stranded = divergence.inputs.stranded_epoch.claimant;
        let projection = DivergenceProjection {
            conversations: conversations.into_values().collect(),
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
