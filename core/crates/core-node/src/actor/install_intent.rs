//! A local claim and its unfinished backend install share one store commit. An absent
//! marker is never evidence for replaying files over an existing runtime's local edits.

use super::fenced_projection::{self, Failure};
use core_log::{AgentLog, EpochOpen, Payload, Pos, Reason};
use core_placement::PlacementRecord;
use core_proto::NodeId;
use core_store::{EntryHash, LogId, Namespace, Store, Txn};

use crate::membership::LiveJudge;
use crate::node::{Inner, NodeError};

// Only this node's actor writes this namespace. Neither the marker nor any path goes on the wire.
const PENDING: Namespace = Namespace::new("node.pending-install.v1");

pub(super) fn claim<S: Store + 'static>(
    inner: &Inner<S>,
    log_id: LogId,
    open: &EpochOpen,
    parent: Pos,
) -> Result<(), NodeError> {
    let judge = inner.judge();
    let log = AgentLog::new(log_id, &judge);
    let ts = inner.clock.wall_ms();
    // The marker commits with the claim, inside the execute-checked transaction.
    let entry = inner.write_as_executor(|txn| {
        let (entry, _) = log.claim(txn, &inner.key, open, parent, ts)?;
        txn.kv_put(PENDING, log_id.as_bytes(), entry.hash().as_bytes())?;
        Ok::<_, NodeError>(entry)
    })?;
    inner.publish(log_id, &[entry]);
    Ok(())
}

pub(super) fn pending(store: &impl Store, log_id: LogId) -> Result<bool, NodeError> {
    Ok(store
        .read(|txn| txn.kv_get(PENDING, log_id.as_bytes()))?
        .is_some())
}

/// Until installation completes no local writes may follow the claimed open.
fn current_open(
    log: &AgentLog<'_, LiveJudge>,
    txn: &dyn Txn,
    me: &NodeId,
) -> Result<EntryHash, NodeError> {
    let record = PlacementRecord::derive(log, txn)?
        .filter(|record| record.may_append(me))
        .ok_or_else(|| NodeError::Refused("install no longer owns placement".into()))?;
    let marker = txn.kv_get(PENDING, log.log_id().as_bytes())?;
    if marker.as_deref() != Some(record.tip.hash.as_bytes().as_slice()) {
        return Err(NodeError::Refused(
            "install intent does not match the open".into(),
        ));
    }
    Ok(record.tip.hash)
}

pub(super) struct PendingInstall {
    open: EntryHash,
    pub(super) line: Vec<(Pos, Payload)>,
}

impl PendingInstall {
    pub(super) fn read<S: Store + 'static>(
        inner: &Inner<S>,
        log_id: LogId,
    ) -> Result<Option<Self>, NodeError> {
        let judge = inner.judge();
        let log = AgentLog::new(log_id, &judge);
        inner.store.read(|txn| {
            let open = current_open(&log, txn, &inner.id)?;
            let mut line = Vec::new();
            for entry in log.canonical_line(txn)? {
                let value = match fenced_projection::payload(txn, &entry) {
                    Ok(Some(value)) => value,
                    Ok(None) => continue,
                    Err(Failure::Missing(_)) => return Ok(None),
                    Err(Failure::Invalid) => {
                        return Err(NodeError::Refused("invalid install payload".into()));
                    }
                    Err(Failure::Store(error)) => return Err(error.into()),
                    Err(Failure::Log(error)) => return Err(error.into()),
                };
                let pos = Pos {
                    seq: entry.seq,
                    hash: entry.entry_hash,
                };
                line.push((pos, value));
            }
            let Some((pos, Payload::EpochOpen(claim))) = line.last() else {
                return Err(NodeError::Refused("install open missing".into()));
            };
            if pos.hash != open || !matches!(claim.reason, Reason::Move | Reason::Failover) {
                return Err(NodeError::Refused("unexpected install open".into()));
            }
            Ok(Some(Self { open, line }))
        })
    }

    fn check(
        &self,
        log: &AgentLog<'_, LiveJudge>,
        txn: &dyn Txn,
        me: &NodeId,
    ) -> Result<(), NodeError> {
        if current_open(log, txn, me)? != self.open {
            return Err(NodeError::Refused("install was superseded".into()));
        }
        Ok(())
    }

    pub(super) fn before_install<S: Store + 'static>(
        &self,
        inner: &Inner<S>,
        log_id: LogId,
    ) -> Result<(), NodeError> {
        let judge = inner.judge();
        let log = AgentLog::new(log_id, &judge);
        inner.store.read(|txn| self.check(&log, txn, &inner.id))
    }

    pub(super) fn finish<S: Store + 'static>(
        &self,
        inner: &Inner<S>,
        log_id: LogId,
    ) -> Result<(), NodeError> {
        let judge = inner.judge();
        let log = AgentLog::new(log_id, &judge);
        inner.store.write(|txn| {
            self.check(&log, txn, &inner.id)?;
            if !txn.kv_delete(PENDING, log_id.as_bytes())? {
                return Err(NodeError::Refused("install intent missing".into()));
            }
            Ok(())
        })
    }
}
