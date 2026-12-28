//! Apply handoff actions in order. A crash interrupts the queue before any
//! subsequent event or local state update, just as it interrupts the actor.
use super::{
    TargetMove, agent_mut, append, checkpoint_payload, claim, crash_point, move_open, note,
    publish, send_commit, verify,
};
use crate::world::{MovePoint, World, send_place};
use core_log::{AgentLog, Pos};
use core_placement::pipeline::{
    SourceAction, SourceEvent, SourcePhase, TargetAction, TargetEvent, TargetPhase,
};
use core_placement::{MoveSource, PlaceMessage};
use core_proto::{Epoch, NodeId};
use core_store::{LogId, Store};
use std::collections::VecDeque;
use std::rc::Rc;

pub(super) struct Handoff<'a> {
    world: &'a World,
    name: u8,
    log: LogId,
    peer: NodeId,
}

impl<'a> Handoff<'a> {
    pub(super) fn new(world: &'a World, name: u8, log: LogId, peer: NodeId) -> Self {
        Self {
            world,
            name,
            log,
            peer,
        }
    }

    pub(super) fn source(
        &self,
        mut source: MoveSource,
        mut actions: Vec<SourceAction>,
        mut events: VecDeque<SourceEvent>,
    ) {
        loop {
            for action in std::mem::take(&mut actions) {
                if self.source_action(action, &mut events).is_none() {
                    return;
                }
            }
            let Some(event) = events.pop_front() else {
                break;
            };
            actions = source.handle(&event, self.world.now_ms());
        }
        self.save_source(source);
    }

    fn source_action(
        &self,
        action: SourceAction,
        events: &mut VecDeque<SourceEvent>,
    ) -> Option<()> {
        let Self {
            world,
            name,
            log,
            peer: target,
        } = *self;
        let node = world.node(name);
        let id = node.st.borrow().agents.get(&log)?.transfer?;
        match action {
            SourceAction::SendPrepare(p) => {
                send_place(
                    world,
                    name,
                    target,
                    &PlaceMessage::Prepare {
                        probe: false,
                        attempt: id.attempt,
                        log_id: p.log_id,
                        from: p.from,
                        proposed: p.proposed,
                        store_format: p.store_format,
                        runtime_parity: p.runtime_parity,
                    },
                );
                if crash_point(world, name, MovePoint::SourceAfterPrepare) {
                    return None;
                }
            }
            SourceAction::GateMoving => {
                agent_mut(node, log, |a| a.moving = true);
                if crash_point(world, name, MovePoint::SourceAfterQuiesce) {
                    return None;
                }
                events.push_back(SourceEvent::TurnIdle);
            }
            SourceAction::GateReopen => agent_mut(node, log, |a| a.moving = false),
            SourceAction::StopTurn => events.push_back(SourceEvent::TurnIdle),
            SourceAction::WriteCheckpoint => self.checkpoint(events)?,
            SourceAction::TopUp => {}
            SourceAction::WriteSeal {
                next_epoch,
                checkpoint,
            } => {
                self.seal(next_epoch, checkpoint, events)?;
            }
            SourceAction::SendCommit { seal } => {
                send_commit(world, name, log, target, seal);
                if crash_point(world, name, MovePoint::SourceAfterCommit) {
                    return None;
                }
            }
            SourceAction::SendAbort(reason) => {
                self.send_source_abort(id, reason.code());
            }
        }
        Some(())
    }

    fn send_source_abort(&self, id: core_placement::wire::MoveId, reason: &str) {
        let Self {
            world,
            name,
            peer: target,
            ..
        } = *self;
        note(world, name, format!("move aborted: {reason}"));
        send_place(
            world,
            name,
            target,
            &PlaceMessage::Abort {
                id,
                reason: reason.into(),
            },
        );
    }

    fn checkpoint(&self, events: &mut VecDeque<SourceEvent>) -> Option<()> {
        let Self {
            world, name, log, ..
        } = *self;
        let node = world.node(name);
        // The holder writes through the log directly: its own gate is `moving`.
        match append(world, node, log, &[checkpoint_payload(node, log)]) {
            Ok(pos) => {
                if crash_point(world, name, MovePoint::SourceAfterCheckpoint) {
                    return None;
                }
                events.push_back(SourceEvent::CheckpointWritten(pos));
            }
            Err(_) => events.push_back(SourceEvent::HigherEpochSeen),
        }
        Some(())
    }

    fn seal(
        &self,
        next_epoch: Epoch,
        checkpoint: Pos,
        events: &mut VecDeque<SourceEvent>,
    ) -> Option<()> {
        let Self {
            world, name, log, ..
        } = *self;
        let node = world.node(name);
        let judge = Rc::clone(&node.judge);
        let now = world.now_ms();
        let sealed = node.store().write(|txn| {
            AgentLog::new(log, &*judge).seal(txn, &node.key, Some(next_epoch), checkpoint, now)
        });
        match sealed {
            Ok(entry) => {
                publish(node, log, vec![entry.hash()]);
                note(world, name, format!("sealed to {next_epoch:?} at {now}"));
                if crash_point(world, name, MovePoint::SourceAfterSeal) {
                    return None;
                }
                events.push_back(SourceEvent::SealWritten(Pos {
                    seq: entry.header().seq,
                    hash: entry.hash(),
                }));
            }
            Err(_) => events.push_back(SourceEvent::HigherEpochSeen),
        }
        Some(())
    }

    fn save_source(&self, source: MoveSource) {
        let Self {
            world,
            name,
            log,
            peer: target,
        } = *self;
        let node = world.node(name);
        let finished = matches!(source.phase(), SourcePhase::Done | SourcePhase::Aborted(_));
        if !node.is_up() {
            return;
        }
        if finished {
            note(
                world,
                name,
                format!("move source finished: {:?}", source.phase()),
            );
        }
        agent_mut(node, log, |a| {
            if finished {
                a.source = None;
                a.moving = false;
            } else {
                a.source = Some((target, source));
            }
        });
    }

    pub(super) fn target(&self, mut mv: TargetMove, first: Vec<TargetEvent>) {
        let Self {
            world, name, log, ..
        } = *self;
        let node = world.node(name);
        let mut events: VecDeque<TargetEvent> = first.into();
        while let Some(event) = events.pop_front() {
            for action in mv.machine.handle(&event, world.now_ms()) {
                if self.target_action(action, &mut events, mv.id).is_none() {
                    return;
                }
            }
        }
        if !node.is_up() {
            return;
        }
        let finished = matches!(
            mv.machine.phase(),
            TargetPhase::Opened | TargetPhase::Aborted(_)
        );
        let mut st = node.st.borrow_mut();
        let agent = st.agents.entry(log).or_default();
        if finished {
            agent.pending_commit = None;
        } else {
            st.targets.insert(log, mv);
        }
    }

    fn target_action(
        &self,
        action: TargetAction,
        events: &mut VecDeque<TargetEvent>,
        id: core_placement::wire::MoveId,
    ) -> Option<()> {
        let Self {
            world,
            name,
            log,
            peer,
        } = *self;
        let node = world.node(name);
        match action {
            TargetAction::Materialize { checkpoint } => {
                events.push_back(TargetEvent::Materialized {
                    matches: verify(node, log, checkpoint),
                });
            }
            TargetAction::SendVerified(checkpoint) => {
                send_place(
                    world,
                    name,
                    peer,
                    &PlaceMessage::Verified { id, checkpoint },
                );
                if crash_point(world, name, MovePoint::TargetAfterVerified) {
                    return None;
                }
            }
            TargetAction::SendVerifyFailed => {
                note(world, name, "verify failed".into());
                send_place(
                    world,
                    name,
                    peer,
                    &PlaceMessage::VerifyFailed {
                        id,
                        diffs: Vec::new(),
                        refs_mismatch: false,
                    },
                );
            }
            TargetAction::WriteOpen { prior_epoch, seal } => {
                self.open(prior_epoch, seal, events)?;
            }
            TargetAction::SendAbort(reason) => send_place(
                world,
                name,
                peer,
                &PlaceMessage::Abort {
                    id,
                    reason: reason.code().into(),
                },
            ),
            TargetAction::TakeOver | TargetAction::DiscardStaging => {}
        }
        Some(())
    }

    fn open(
        &self,
        prior_epoch: Epoch,
        seal: Pos,
        events: &mut VecDeque<TargetEvent>,
    ) -> Option<()> {
        let Self {
            world, name, log, ..
        } = *self;
        if crash_point(world, name, MovePoint::TargetAfterCommit) {
            return None;
        }
        if claim(world, name, log, &move_open(prior_epoch), seal).is_ok() {
            if crash_point(world, name, MovePoint::TargetAfterOpen) {
                return None;
            }
            events.push_back(TargetEvent::OpenWritten);
        }
        Some(())
    }
}
