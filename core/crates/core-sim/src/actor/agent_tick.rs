//! One agent step, using the placement snapshot taken before either move machine runs.

use super::{
    Handoff, agent_mut, agent_take_source, claim, note, record_divergences, send_commit,
    start_quorum_claim, takeover_open, target_tick,
};
use crate::model::PROBE_INTERVAL_MS;
use crate::world::{World, probe};
use core_log::Reason;
use core_membership::MembershipView;
use core_placement::PlacementRecord;
use core_placement::failover::{self, FailoverDecision, FailoverInput, Liveness, PeerFacts};
use core_placement::pipeline::SourceEvent;
use core_store::{LogId, PlacementState};
use std::collections::{BTreeMap, VecDeque};
use std::rc::Rc;

pub(super) struct Tick<'a> {
    pub(super) world: &'a Rc<World>,
    pub(super) name: u8,
    pub(super) view: &'a MembershipView,
    pub(super) now: u64,
}

impl Tick<'_> {
    pub(super) fn run(&self, log: LogId) {
        let Some(ref record) = super::record(self.world.node(self.name), log) else {
            return;
        };
        if !self.source_tick(log, record) {
            return;
        }
        self.resend_commit(log, record);
        target_tick(self.world, self.name, log);
        if !self.world.node(self.name).is_up() {
            return;
        }
        if !self.holder_tick(log, record) && self.ready_to_claim(log) {
            self.failover(log, record);
        }
    }

    fn source_tick(&self, log: LogId, record: &PlacementRecord) -> bool {
        let Self { world, name, .. } = *self;
        let node = world.node(name);
        // The move source.
        if let Some((target, source)) = agent_take_source(node, log) {
            let mut events = VecDeque::new();
            let proposed = source.prepare().proposed;
            if source.committed() {
                if record.max_n_seen >= proposed.n {
                    events.push_back(SourceEvent::TargetOpened);
                }
            } else if record.epoch != source.prepare().from || record.max_n_seen > record.epoch.n {
                events.push_back(SourceEvent::HigherEpochSeen);
            }
            events.push_back(SourceEvent::Tick);
            Handoff::new(world, name, log, target).source(source, Vec::new(), events);
            if !node.is_up() {
                return false;
            }
        }

        true
    }

    fn resend_commit(&self, log: LogId, record: &PlacementRecord) {
        let Self {
            world, name, now, ..
        } = *self;
        let node = world.node(name);
        // A sealed source keeps sending `commit` until the target opens (also after a restart).
        if let PlacementState::SealedTo(next) = record.state
            && record.epoch.claimant == node.id
        {
            if record.max_n_seen >= next.n {
                return;
            }
            let last = node
                .st
                .borrow()
                .agents
                .get(&log)
                .and_then(|a| a.last_commit_ms);
            if last.is_none_or(|t| now >= t + core_placement::pipeline::COMMIT_RESEND_MS) {
                send_commit(world, name, log, next.claimant, record.tip);
            }
        }
    }

    fn holder_tick(&self, log: LogId, record: &PlacementRecord) -> bool {
        let Self {
            world,
            name,
            view,
            now,
        } = *self;
        let node = world.node(name);
        let me = node.id;
        let policy = view.policy();
        // Holder duties.
        let holding = record.may_append(&me);
        let heard = node.st.borrow().heard.clone();
        let fenced = holding && failover::self_fenced(policy, &me, &heard, now);
        agent_mut(node, log, |a| a.self_fenced = fenced);
        if holding {
            self.record_if_dirty(log);
        }

        holding
    }

    fn record_if_dirty(&self, log: LogId) {
        let Self {
            world, name, view, ..
        } = *self;
        let node = world.node(name);
        let ready = {
            let st = node.st.borrow();
            st.resumed && !st.agents.get(&log).is_some_and(|a| a.moving)
        };
        let dirty = {
            let mut st = node.st.borrow_mut();
            st.all_dirty || st.dirty.remove(&log)
        };
        if ready && dirty {
            record_divergences(world, name, log, view);
        }
    }

    fn ready_to_claim(&self, log: LogId) -> bool {
        let node = self.world.node(self.name);
        let now = self.now;
        // Quorum claims in flight.
        let pending_deadline = node
            .st
            .borrow()
            .agents
            .get(&log)
            .and_then(|a| a.claim.as_ref().map(|c| c.deadline_ms));
        if let Some(deadline) = pending_deadline {
            if now >= deadline {
                self.retry_claim(log);
            }
            return false;
        }
        let busy = node
            .st
            .borrow()
            .agents
            .get(&log)
            .is_some_and(|a| a.source.is_some() || now < a.claim_retry_at)
            || node.st.borrow().targets.contains_key(&log);
        !busy
    }

    fn retry_claim(&self, log: LogId) {
        let node = self.world.node(self.name);
        let policy = self.view.policy();
        let now = self.now;
        agent_mut(node, log, |a| {
            a.claim = None;
            a.claim_attempt += 1;
            a.claim_retry_at = failover::claim_retry_at(policy, a.claim_attempt, now)
                .unwrap_or(now + policy.after_ms);
        });
    }

    fn liveness(&self, watched: core_proto::NodeId) -> Liveness {
        let world = self.world;
        let node = world.node(self.name);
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
        Liveness {
            last_heard_ms,
            last_dial_failure_ms,
            peer_heard_ms,
        }
    }

    fn failover(&self, log: LogId, record: &PlacementRecord) {
        let Self {
            world,
            name,
            view,
            now,
        } = *self;
        let node = world.node(name);
        let me = node.id;
        let watched = match record.state {
            PlacementState::SealedTo(next) => next.claimant,
            _ => record.epoch.claimant,
        };
        let facts = PeerFacts {
            classes: world.nodes.values().map(|n| (n.id, n.spec.class)).collect(),
            complete_seq: BTreeMap::new(),
        };
        let decision = failover::evaluate(&FailoverInput {
            view,
            placement: record,
            me,
            facts: &facts,
            liveness: self.liveness(watched),
            runtime_parity_matches: true,
            now_ms: now,
        });
        match decision {
            FailoverDecision::Probe { .. } => self.probe_if_due(watched),
            FailoverDecision::Claim { .. } => self.claim(log, record),
            FailoverDecision::Wait { .. } | FailoverDecision::Idle(_) => {}
        }
    }

    fn probe_if_due(&self, watched: core_proto::NodeId) {
        let Self {
            world, name, now, ..
        } = *self;
        let node = world.node(name);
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

    fn claim(&self, log: LogId, record: &PlacementRecord) {
        let Self {
            world, name, view, ..
        } = *self;
        let node = world.node(name);
        let policy = view.policy();
        if policy.quorum.is_some() {
            start_quorum_claim(world, name, log, record, Reason::Failover, policy);
        } else {
            let open = takeover_open(node, log, record, Reason::Failover, Vec::new());
            if let Err(error) = claim(world, name, log, &open, record.tip) {
                note(world, name, format!("failover claim refused: {error}"));
            }
        }
    }
}
