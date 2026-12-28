//! The read-only move check (placement-v1 A2): the holder asks a member whether it would accept a `prepare` now.
//!
//! Holder side ([`Checks`]): one check in flight per (log, target), results routed here by nonce at the node and never
//! through an actor's move state (A2-5, MV-1), so a late or forged result reaches no move machine. Target side
//! ([`FactsCache`]): the facts a check needs, derived from the replica and cached per (log, canonical tip) (A2-7).

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use core_log::Pos;
use core_membership::Capability;
use core_placement::PlaceMessage;
use core_placement::pipeline::{TargetFacts, check_move};
use core_proto::NodeId;
use core_store::{LogId, Store};
use tokio::sync::{oneshot, watch};

use crate::node::Inner;

/// How long the holder waits for a result (A2-5).
pub const CHECK_TIMEOUT: Duration = Duration::from_secs(2);

/// A member's answer: `reason` is the first P-31 code, or `None` when it would accept a `prepare`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MoveCheckAnswer {
    /// The refusal code, or `None`.
    pub reason: Option<String>,
    /// The refusal's bounded list (A1-10).
    pub detail: Vec<String>,
}

/// A shared check's state: still running, or ended with an answer or none.
#[derive(Clone, Debug, Default)]
pub(crate) enum Outcome {
    /// The check has not ended.
    #[default]
    Pending,
    /// It ended; `None` is no answer in time.
    Done(Option<MoveCheckAnswer>),
}

type Shared = watch::Receiver<Outcome>;

/// The holder's checks in flight.
#[derive(Default)]
pub(crate) struct Checks {
    state: Mutex<ChecksState>,
}

#[derive(Default)]
struct ChecksState {
    next_nonce: u64,
    /// The pending result of each nonce, and the member it was sent to.
    by_nonce: BTreeMap<u64, (NodeId, oneshot::Sender<MoveCheckAnswer>)>,
    /// One check per (log, target); later callers share its answer.
    in_flight: BTreeMap<(LogId, NodeId), Shared>,
}

/// What [`Checks::begin`] hands a caller: start a new check, or wait on the one already running.
pub(crate) enum Begin {
    /// Send the check with this nonce, await `answer`, then [`Checks::finish`] with `publish`.
    Start {
        nonce: u64,
        answer: oneshot::Receiver<MoveCheckAnswer>,
        publish: watch::Sender<Outcome>,
    },
    /// Wait for the check already running for this (log, target).
    Join(Shared),
}

impl Checks {
    fn lock(&self) -> std::sync::MutexGuard<'_, ChecksState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub(crate) fn begin(&self, log_id: LogId, target: NodeId) -> Begin {
        let mut state = self.lock();
        if let Some(shared) = state.in_flight.get(&(log_id, target)) {
            return Begin::Join(shared.clone());
        }
        state.next_nonce = state.next_nonce.wrapping_add(1);
        let nonce = state.next_nonce;
        let (sender, answer) = oneshot::channel();
        state.by_nonce.insert(nonce, (target, sender));
        let (publish, shared) = watch::channel(Outcome::Pending);
        state.in_flight.insert((log_id, target), shared);
        Begin::Start {
            nonce,
            answer,
            publish,
        }
    }

    /// Ends a started check, whatever its outcome, and hands the answer to every caller that joined it.
    pub(crate) fn finish(
        &self,
        check: (LogId, NodeId, u64),
        publish: &watch::Sender<Outcome>,
        answer: Option<MoveCheckAnswer>,
    ) {
        let (log_id, target, nonce) = check;
        let mut state = self.lock();
        state.by_nonce.remove(&nonce);
        state.in_flight.remove(&(log_id, target));
        publish.send_replace(Outcome::Done(answer));
    }

    /// A result from `from`: it counts only for a nonce this node sent to that member and still awaits (A2-5).
    pub(crate) fn on_result(&self, from: NodeId, nonce: u64, answer: MoveCheckAnswer) {
        let mut state = self.lock();
        let matches = state
            .by_nonce
            .get(&nonce)
            .is_some_and(|(to, _)| *to == from);
        if !matches {
            return;
        }
        if let Some((_, sender)) = state.by_nonce.remove(&nonce) {
            let _ = sender.send(answer);
        }
    }
}

/// Waits for a check another caller started; `None` when it ended with no answer.
pub(crate) async fn joined(mut shared: Shared) -> Option<MoveCheckAnswer> {
    let done = shared
        .wait_for(|outcome| matches!(outcome, Outcome::Done(_)))
        .await
        .ok()?;
    match &*done {
        Outcome::Done(answer) => answer.clone(),
        Outcome::Pending => None,
    }
}

/// The target's derived facts, one entry per log, valid for one canonical tip (A2-7).
#[derive(Default)]
pub(crate) struct FactsCache {
    by_log: Mutex<BTreeMap<LogId, (Option<Pos>, TargetFacts)>>,
}

impl FactsCache {
    /// The cached facts of `log_id` at `tip`, if any.
    pub(crate) fn get(&self, log_id: LogId, tip: Option<Pos>) -> Option<TargetFacts> {
        let cache = self.by_log.lock().unwrap_or_else(PoisonError::into_inner);
        cache
            .get(&log_id)
            .filter(|(at, _)| *at == tip)
            .map(|(_, facts)| facts.clone())
    }

    /// Remembers `facts` for `log_id` at `tip`, replacing an older tip's.
    pub(crate) fn put(&self, log_id: LogId, tip: Option<Pos>, facts: TargetFacts) {
        let mut cache = self.by_log.lock().unwrap_or_else(PoisonError::into_inner);
        cache.insert(log_id, (tip, facts));
    }
}

/// A `move_check` as the target receives it.
pub(crate) struct CheckRequest<'a> {
    pub(crate) log_id: LogId,
    pub(crate) store_format: u64,
    pub(crate) runtime_parity: &'a str,
    pub(crate) nonce: u64,
}

impl<S: Store + 'static> Inner<S> {
    /// The target side of a move check (A2-2, A2-3): answers only the holder of record, runs prepare's checks except
    /// `bad_epoch` against facts cached per canonical tip, and changes nothing (MV-2).
    pub(crate) fn answer_move_check(self: &Arc<Self>, from: NodeId, check: &CheckRequest<'_>) {
        let &CheckRequest {
            log_id,
            store_format,
            runtime_parity,
            nonce,
        } = check;
        let Ok(Some(record)) = self.record(log_id) else {
            return;
        };
        if !record.may_append(&from) {
            return;
        }
        if self.member_draining(self.id) {
            self.send_place(
                from,
                &PlaceMessage::MoveCheckResult {
                    nonce,
                    reason: crate::node::drain::MEMBER_DRAINING.into(),
                    detail: Vec::new(),
                },
            );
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
        let refusal = check_move((store_format, runtime_parity), &view, &self.id, &facts).err();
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
    pub(crate) async fn check_target(
        self: &Arc<Self>,
        log_id: LogId,
        target: NodeId,
    ) -> Option<MoveCheckAnswer> {
        if self.member_draining(target) {
            return Some(MoveCheckAnswer {
                reason: Some(crate::node::drain::MEMBER_DRAINING.into()),
                detail: Vec::new(),
            });
        }
        if target == self.id || !self.may_check(&target) {
            return None;
        }
        let (nonce, answer, publish) = match self.checks.begin(log_id, target) {
            Begin::Join(shared) => {
                return joined(shared).await;
            }
            Begin::Start {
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
        let result = tokio::time::timeout(CHECK_TIMEOUT, answer)
            .await
            .ok()
            .and_then(Result::ok);
        self.checks
            .finish((log_id, target, nonce), &publish, result.clone());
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
}
