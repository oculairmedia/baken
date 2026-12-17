//! Guard the source's commit point and distinguish it from proof of arrival.
use core_log::payload::kind;
use core_log::{AgentLog, ClaimJudge, LogError, Payload, Pos, Reason, SignedEntry};
use core_placement::PlacementRecord;
use core_placement::pipeline::{Prepare, SourceEvent};
use core_proto::Epoch;
use core_proto::crypto::NodeKey;
use core_store::{PlacementState, StoreError, Txn};

use super::fenced_projection;
use crate::node::NodeError;

#[derive(Clone, Copy)]
pub(super) struct SealRequest<'a> {
    pub(super) key: &'a NodeKey,
    pub(super) prepare: &'a Prepare,
    pub(super) checkpoint: Pos,
    pub(super) ts: u64,
}

/// The watcher can export a late write while the target is verifying. Only seal
/// the exact verified tip, in the same transaction that checks it.
pub(super) fn append<J: ClaimJudge>(
    txn: &mut dyn Txn,
    log: &AgentLog<'_, J>,
    request: SealRequest<'_>,
    still_eligible: impl FnOnce(&PlacementRecord) -> bool,
) -> Result<Option<SignedEntry>, LogError> {
    let SealRequest {
        key,
        prepare,
        checkpoint,
        ts,
    } = request;
    let record = PlacementRecord::derive(log, txn)?
        .filter(|record| record.epoch == prepare.from && record.may_append(&key.node_id()))
        .ok_or_else(|| LogError::NotHolder("source superseded before seal".into()))?;
    if record.tip != checkpoint || !still_eligible(&record) {
        return Ok(None);
    }
    log.seal(txn, key, Some(prepare.proposed), checkpoint, ts)
        .map(Some)
}

/// A fresh local record distinguishes a rollback from a durable handoff. An
/// unreadable or inconsistent record is never permission to reopen the gate.
pub(super) fn reconcile<J: ClaimJudge>(
    txn: &dyn Txn,
    log: &AgentLog<'_, J>,
    prepare: &Prepare,
    checkpoint: Pos,
) -> Result<Option<SourceEvent>, LogError> {
    let analysis = log.analyze(txn)?;
    let max_n = txn.max_n_seen(&prepare.log_id)?.unwrap_or(0);
    let Some(record) = PlacementRecord::from_analysis(prepare.log_id, &analysis, max_n) else {
        return Ok(None);
    };
    if record.epoch > prepare.from || max_n > prepare.from.n {
        return Ok(Some(SourceEvent::HigherEpochSeen));
    }
    let Some(index) = analysis.line.iter().position(|entry| {
        (entry.epoch, entry.kind, entry.seq, entry.entry_hash)
            == (
                prepare.from,
                kind::CHECKPOINT,
                checkpoint.seq,
                checkpoint.hash,
            )
    }) else {
        return Ok(None);
    };
    let after = &analysis.line[index + 1..];
    if record.state == PlacementState::SealedTo(prepare.proposed)
        && follows_checkpoint(txn, after, checkpoint)
    {
        return Ok(Some(SourceEvent::SealWritten(record.tip)));
    }
    // The watcher may have exported another change while the store recovered.
    let unsealed = record.may_append(&prepare.from.claimant)
        && after.iter().all(|entry| entry.kind != kind::EPOCH_SEAL);
    Ok(unsealed.then_some(SourceEvent::CheckpointFailed))
}

fn follows_checkpoint(txn: &dyn Txn, after: &[core_store::StoredEntry], checkpoint: Pos) -> bool {
    let [entry] = after else { return false };
    entry.prev == checkpoint.hash
        && matches!(fenced_projection::payload(txn, entry),
            Ok(Some(Payload::EpochSeal(seal))) if seal.checkpoint == checkpoint)
}

/// A higher epoch can descend from the target's move, bypass it, or even
/// name the same claimant in a competing failover. Check the signed ancestry.
pub(super) fn completion<J: ClaimJudge>(
    txn: &dyn Txn,
    log: &AgentLog<'_, J>,
    prepare: &Prepare,
    seal: Pos,
) -> Result<SourceEvent, LogError> {
    let line = log.canonical_line(txn)?;
    let Some(entry) = line.iter().find(|entry| {
        entry.epoch == prepare.proposed
            && entry.kind == kind::EPOCH_OPEN
            && entry.prev == seal.hash
            && seal.seq.checked_add(1) == Some(entry.seq)
    }) else {
        return Ok(SourceEvent::HigherEpochSeen);
    };
    classify_open(prepare.from, fenced_projection::payload(txn, entry))
}

// Only a verified open can establish what happened. A read failure leaves
// the source committed for the next reconciliation attempt.
fn classify_open(
    from: Epoch,
    payload: Result<Option<Payload>, fenced_projection::Failure>,
) -> Result<SourceEvent, LogError> {
    use fenced_projection::Failure;

    match payload {
        Ok(Some(Payload::EpochOpen(open))) => {
            if open.reason == Reason::Move && open.prior_epoch == Some(from) {
                Ok(SourceEvent::TargetOpened)
            } else {
                Ok(SourceEvent::HigherEpochSeen)
            }
        }
        Err(Failure::Store(error)) => Err(error.into()),
        Err(Failure::Log(error)) => Err(error),
        Err(Failure::Missing(_)) => Err(StoreError::NotFound("move open payload".into()).into()),
        Err(Failure::Invalid) | Ok(_) => Err(LogError::PayloadMismatch),
    }
}

/// Both completion events stop the source. Supersession after a durable seal
/// is a loss of ownership, never an abort that could authorize another write.
pub(super) fn outcome(event: &SourceEvent, proposed: Epoch) -> Result<Epoch, NodeError> {
    if *event == SourceEvent::TargetOpened {
        Ok(proposed)
    } else {
        Err(NodeError::Refused("not_holder".into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_log::{EpochOpen, StructuralJudge, payload::Checkpoint};
    use core_proto::AgentId;
    use core_store::{EntryHash, MemoryStore, Store};

    fn pos(entry: &SignedEntry) -> Pos {
        Pos {
            seq: entry.header().seq,
            hash: entry.hash(),
        }
    }

    fn open(reason: Reason, prior_epoch: Option<Epoch>) -> EpochOpen {
        EpochOpen {
            agent_id: None,
            reason,
            prior_epoch,
            votes: Vec::new(),
            store_format: 1,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: Vec::new(),
        }
    }

    struct Transfer {
        store: MemoryStore,
        log: AgentLog<'static, StructuralJudge>,
        source: NodeKey,
        target: NodeKey,
        prepare: Prepare,
        checkpoint: Pos,
    }

    impl Transfer {
        fn new() -> Result<Self, LogError> {
            let agent = AgentId::new("agent-seal");
            let log = AgentLog::for_agent(&agent, &StructuralJudge);
            let store = MemoryStore::new();
            let source = NodeKey::from_seed(&[1; 32]);
            let target = NodeKey::from_seed(&[2; 32]);
            let store_format = 1;
            let runtime_parity = String::from("test");
            let genesis = EpochOpen {
                agent_id: Some(agent),
                ..open(Reason::Genesis, None)
            };
            let checkpoint = store.write(|txn| {
                log.genesis(txn, &source, genesis, 1)?;
                let payload = Payload::Checkpoint(Checkpoint {
                    manifest: vec![],
                    refs: vec![],
                    feed_heads: vec![],
                    store_format,
                    runtime_parity: runtime_parity.clone(),
                    h1_violations: vec![],
                });
                log.append(txn, &source, &payload, 2)
            })?;
            let prepare = Prepare {
                log_id: log.log_id(),
                from: checkpoint.header().epoch,
                proposed: checkpoint.header().epoch.next(target.node_id()),
                store_format,
                runtime_parity,
            };
            Ok(Self {
                store,
                log,
                source,
                target,
                prepare,
                checkpoint: pos(&checkpoint),
            })
        }

        fn try_seal(&self, verified: Pos) -> Result<Option<SignedEntry>, LogError> {
            self.store.write(|txn| {
                append(
                    txn,
                    &self.log,
                    SealRequest {
                        key: &self.source,
                        prepare: &self.prepare,
                        checkpoint: verified,
                        ts: 4,
                    },
                    |record| record.may_append(&self.source.node_id()),
                )
            })
        }

        fn seal(&self) -> Result<Pos, LogError> {
            Ok(pos(&self
                .try_seal(self.checkpoint)?
                .expect("seal at verified tip")))
        }

        fn record(&self) -> Result<PlacementRecord, LogError> {
            Ok(self
                .store
                .read(|txn| PlacementRecord::derive(&self.log, txn))?
                .expect("placement"))
        }

        fn result(&self, seal: Pos) -> Result<Epoch, NodeError> {
            let event = self
                .store
                .read(|txn| completion(txn, &self.log, &self.prepare, seal))?;
            outcome(&event, self.prepare.proposed)
        }
    }

    #[test]
    fn a_late_export_cannot_be_sealed_under_a_verified_older_checkpoint() -> Result<(), LogError> {
        let transfer = Transfer::new()?;
        let wrong = Pos {
            hash: EntryHash::ZERO,
            ..transfer.checkpoint
        };
        assert!(transfer.try_seal(wrong)?.is_none());
        let late = transfer.store.write(|txn| {
            let payload = Payload::file_put("agents/a.json", b"{}".to_vec(), false);
            transfer.log.append(txn, &transfer.source, &payload, 3)
        })?;
        assert!(transfer.try_seal(transfer.checkpoint)?.is_none());
        let current = transfer.record()?;
        assert_eq!(current.tip, pos(&late));
        assert!(current.may_append(&transfer.source.node_id()));
        let recovered = transfer
            .store
            .read(|txn| reconcile(txn, &transfer.log, &transfer.prepare, transfer.checkpoint))?;
        assert_eq!(recovered, Some(SourceEvent::CheckpointFailed));
        Ok(())
    }

    #[test]
    fn only_confirmed_rollback_can_reopen_after_an_uncertain_write() -> Result<(), LogError> {
        let transfer = Transfer::new()?;
        let check = |checkpoint| {
            transfer
                .store
                .read(|txn| reconcile(txn, &transfer.log, &transfer.prepare, checkpoint))
        };
        assert_eq!(
            check(transfer.checkpoint)?,
            Some(SourceEvent::CheckpointFailed)
        );
        let wrong = Pos {
            hash: EntryHash::ZERO,
            ..transfer.checkpoint
        };
        assert_eq!(check(wrong)?, None);
        let seal = transfer.seal()?;
        assert_eq!(
            check(transfer.checkpoint)?,
            Some(SourceEvent::SealWritten(seal))
        );
        assert_eq!(check(wrong)?, None);
        Ok(())
    }

    #[test]
    fn failover_over_a_seal_does_not_prove_the_target_opened() -> Result<(), LogError> {
        let transfer = Transfer::new()?;
        let seal = transfer.seal()?;
        let other = NodeKey::from_seed(&[3; 32]);
        let claim = open(Reason::Failover, Some(transfer.prepare.from));
        transfer
            .store
            .write(|txn| transfer.log.claim(txn, &other, &claim, seal, 5))?;
        assert!(transfer.record()?.epoch.n > transfer.prepare.proposed.n);
        assert!(matches!(transfer.result(seal), Err(NodeError::Refused(_))));
        Ok(())
    }

    #[test]
    fn the_proposed_epoch_claimed_by_failover_is_not_a_move() -> Result<(), LogError> {
        let transfer = Transfer::new()?;
        let seal = transfer.seal()?;
        let claim = open(Reason::Failover, Some(transfer.prepare.from));
        transfer.store.write(|txn| {
            transfer
                .log
                .claim(txn, &transfer.target, &claim, transfer.checkpoint, 5)
        })?;
        assert_eq!(transfer.record()?.epoch, transfer.prepare.proposed);
        assert!(matches!(transfer.result(seal), Err(NodeError::Refused(_))));
        Ok(())
    }

    #[test]
    fn a_failed_open_read_does_not_complete_the_move_as_superseded() -> Result<(), NodeError> {
        let transfer = Transfer::new()?;
        let seal = transfer.seal()?;
        let from = transfer.prepare.from;
        let failure = StoreError::Backend("interrupted read".into());
        assert_eq!(
            classify_open(
                from,
                Err(fenced_projection::Failure::Store(failure.clone()))
            ),
            Err(LogError::Store(failure))
        );

        // A later valid claim ratifies the open even while its payload is unavailable.
        let claim = open(Reason::Move, Some(from));
        let (opened, _) = transfer
            .store
            .write(|txn| transfer.log.claim(txn, &transfer.target, &claim, seal, 5))?;
        let next = open(Reason::Failover, Some(transfer.prepare.proposed));
        let other = NodeKey::from_seed(&[3; 32]);
        transfer
            .store
            .write(|txn| transfer.log.claim(txn, &other, &next, pos(&opened), 6))?;
        let hash = opened.header().payload_hash;
        let bytes = transfer.store.write(|txn| {
            let bytes = txn.blob(&hash)?.expect("signed open payload");
            assert!(txn.delete_blob(&hash)?);
            Ok::<_, StoreError>(bytes)
        })?;
        assert!(matches!(
            transfer.result(seal),
            Err(NodeError::Log(LogError::Store(StoreError::NotFound(_))))
        ));
        transfer.store.write(|txn| txn.put_blob(&hash, &bytes))?;
        assert_eq!(transfer.result(seal)?, transfer.prepare.proposed);
        Ok(())
    }

    #[test]
    fn a_proven_move_still_returns_its_epoch_after_later_failover() -> Result<(), NodeError> {
        let transfer = Transfer::new()?;
        let seal = transfer.seal()?;
        let claim = open(Reason::Move, Some(transfer.prepare.from));
        let (opened, _) = transfer
            .store
            .write(|txn| transfer.log.claim(txn, &transfer.target, &claim, seal, 5))?;
        assert_eq!(transfer.result(seal)?, transfer.prepare.proposed);
        let next = open(Reason::Failover, Some(transfer.prepare.proposed));
        let other = NodeKey::from_seed(&[3; 32]);
        transfer
            .store
            .write(|txn| transfer.log.claim(txn, &other, &next, pos(&opened), 6))?;
        assert_eq!(transfer.result(seal)?, transfer.prepare.proposed);
        Ok(())
    }
}
