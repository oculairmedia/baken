//! A local claim and its unfinished backend install share one store commit. An absent
//! marker is never evidence for replaying files over an existing runtime's local edits.

use super::fenced_projection::{self, Failure};
use core_log::{AgentLog, ClaimJudge, EpochOpen, Payload, Pos, Reason};
use core_placement::PlacementRecord;
use core_proto::NodeId;
use core_store::{EntryHash, LogId, Namespace, Store, Txn};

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
    log: &AgentLog<'_, impl ClaimJudge>,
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
    pub(super) open: EntryHash,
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
            if pos.hash != open
                || !matches!(
                    claim.reason,
                    Reason::Move | Reason::Failover | Reason::Takeover
                )
            {
                return Err(NodeError::Refused("unexpected install open".into()));
            }
            Ok(Some(Self { open, line }))
        })
    }

    fn check(
        &self,
        log: &AgentLog<'_, impl ClaimJudge>,
        txn: &dyn Txn,
        me: &NodeId,
    ) -> Result<(), NodeError> {
        if current_open(log, txn, me)? != self.open {
            return Err(NodeError::Refused("install was superseded".into()));
        }
        Ok(())
    }

    /// Hold the store writer from the final authority check through live file
    /// replacement and read-back. The callback must not access the node store.
    pub(super) fn finish(
        &self,
        store: &impl Store,
        log: &AgentLog<'_, impl ClaimJudge>,
        me: &NodeId,
        install: impl FnOnce() -> Result<(), NodeError>,
    ) -> Result<(), NodeError> {
        store.write(|txn| {
            self.check(log, txn, me)?;
            install()?;
            self.check(log, txn, me)?;
            if !txn.kv_delete(PENDING, log.log_id().as_bytes())? {
                return Err(NodeError::Refused("install intent missing".into()));
            }
            Ok(())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_log::{SignedEntry, StructuralJudge};
    use core_proto::{AgentId, Epoch, crypto::NodeKey};
    use core_store::MemoryStore;

    fn open(prior_epoch: Option<Epoch>) -> EpochOpen {
        EpochOpen {
            agent_id: None,
            reason: Reason::Failover,
            prior_epoch,
            votes: vec![],
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: vec![],
        }
    }

    fn position(entry: &SignedEntry) -> Pos {
        Pos {
            seq: entry.header().seq,
            hash: entry.hash(),
        }
    }

    #[test]
    fn only_the_still_current_claim_can_install_and_clear_the_marker() -> Result<(), NodeError> {
        let store = MemoryStore::new();
        let agent = AgentId::new("agent-install");
        let log = AgentLog::for_agent(&agent, &StructuralJudge);
        let source = NodeKey::from_seed(&[1; 32]);
        let target = NodeKey::from_seed(&[2; 32]);
        let genesis = EpochOpen {
            agent_id: Some(agent),
            reason: Reason::Genesis,
            ..open(None)
        };
        let claim = store.write(|txn| {
            let first = log.genesis(txn, &source, genesis, 1)?;
            let next = open(Some(first.header().epoch));
            let (claim, _) = log.claim(txn, &target, &next, position(&first), 2)?;
            txn.kv_put(PENDING, log.log_id().as_bytes(), claim.hash().as_bytes())?;
            Ok::<_, NodeError>(claim)
        })?;
        let intent = PendingInstall {
            open: claim.hash(),
            line: vec![],
        };
        let me = target.node_id();
        let failed = intent.finish(&store, &log, &me, || {
            Err(NodeError::Refused("failed read-back".into()))
        });
        assert!(failed.is_err());
        assert!(pending(&store, log.log_id())?);

        let current = store.backup();
        intent.finish(&current, &log, &me, || Ok(()))?;
        assert!(!pending(&current, log.log_id())?);

        // A signed successor arrived while this node prepared its private stage.
        let successor = open(Some(claim.header().epoch));
        store.write(|txn| log.claim(txn, &source, &successor, position(&claim), 3))?;
        let stale = intent.finish(&store, &log, &me, || {
            panic!("live backend touched after supersession")
        });
        assert!(matches!(stale, Err(NodeError::Refused(_))));
        assert!(pending(&store, log.log_id())?);
        Ok(())
    }
}
