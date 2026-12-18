//! The read-only move check (placement-v1 A2): the holder asks a member whether it would accept a `prepare` now.
//!
//! Holder side ([`Checks`]): one check in flight per (log, target), results routed here by nonce at the node and never
//! through an actor's move state (A2-5, MV-1), so a late or forged result reaches no move machine. Target side
//! ([`FactsCache`]): the facts a check needs, derived from the replica and cached per (log, canonical tip) (A2-7).

use std::collections::BTreeMap;
use std::sync::{Mutex, PoisonError};
use std::time::Duration;

use core_log::Pos;
use core_placement::pipeline::TargetFacts;
use core_proto::NodeId;
use core_store::LogId;
use tokio::sync::{oneshot, watch};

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
        log_id: LogId,
        target: NodeId,
        nonce: u64,
        publish: &watch::Sender<Outcome>,
        answer: Option<MoveCheckAnswer>,
    ) {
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
