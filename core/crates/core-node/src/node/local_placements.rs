//! Catalog-independent placement snapshots and their coalescing change stream.

use std::sync::{Arc, Weak};

use tokio::sync::watch;

use super::{
    AgentLog, Gate, Inner, LogId, MembershipJudge, Node, NodeError, PlacementRecord, Store, lock,
};

/// One stored agent log, including logs that do not currently have a valid placement.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct LocalPlacement {
    /// The stored log identity, available even before a valid genesis is known.
    pub log_id: LogId,
    /// The canonical record, with the agent id taken from its verified genesis.
    pub record: Option<PlacementRecord>,
    /// The admission gate, absent when there is no valid placement.
    pub gate: Option<Gate>,
    /// Whether this node is participating in a move of the log.
    pub move_in_progress: bool,
    /// Whether the actor is still reconciling startup or installing a claim.
    pub recovering: bool,
}

/// A coalescing stream of local placement snapshots, ending when the node stops.
pub struct LocalPlacementSubscription<S: Store + 'static> {
    node: Weak<Inner<S>>,
    wakes: watch::Receiver<u64>,
    last: Option<Vec<LocalPlacement>>,
    wait_after_error: bool,
}

impl<S: Store + 'static> LocalPlacementSubscription<S> {
    /// The current snapshot first, then the next distinct snapshot. `None` means closed.
    /// Intermediate states can coalesce while the caller is not reading.
    pub async fn next(&mut self) -> Option<Result<Vec<LocalPlacement>, NodeError>> {
        if self.wait_after_error {
            self.wakes.changed().await.ok()?;
            self.wait_after_error = false;
        }
        loop {
            self.wakes.has_changed().ok()?;
            self.wakes.mark_unchanged();
            let snapshot = self.node.upgrade()?.read_local_placements();
            match snapshot {
                Ok(rows) if self.last.as_ref() == Some(&rows) => (),
                Ok(rows) => {
                    self.last = Some(rows.clone());
                    return Some(Ok(rows));
                }
                Err(err) => {
                    self.wait_after_error = true;
                    return Some(Err(err));
                }
            }
            self.wakes.changed().await.ok()?;
        }
    }
}

impl<S: Store + 'static> Inner<S> {
    pub(crate) fn set_install_wait(&self, log_id: LogId, waiting: bool) {
        let mut waits = lock(&self.install_waits);
        let changed = if waiting {
            waits.insert(log_id)
        } else {
            waits.remove(&log_id)
        };
        drop(waits);
        if changed {
            self.replication.touch(log_id);
        }
    }

    pub(super) fn read_local_placements(&self) -> Result<Vec<LocalPlacement>, NodeError> {
        self.membership.while_current(|view| {
            let judge = MembershipJudge::new(view, None);
            self.store.read(|txn| {
                let mut records = txn
                    .logs()?
                    .into_iter()
                    .map(|log_id| {
                        let log = AgentLog::new(log_id, &judge);
                        Ok((log_id, PlacementRecord::derive(&log, txn)?))
                    })
                    .collect::<Result<Vec<_>, NodeError>>()?;
                records.sort_unstable_by_key(|(log_id, _)| *log_id);
                // Membership and the store come first. Runtime writers release their guards
                // before notifying subscribers, and never enter the store under these guards.
                let moving = lock(&self.moving);
                let serving = lock(&self.serving);
                let moves = lock(&self.local_moves);
                let installs = lock(&self.install_waits);
                Ok(self.startup.with_pending(|pending| {
                    records
                        .into_iter()
                        .map(|(log_id, record)| {
                            let quiescing = moving.contains(&log_id);
                            let gate = record.as_ref().map(|record| {
                                let started = serving.get(&log_id) == Some(&record.epoch);
                                record.gate(&self.id, quiescing || !started)
                            });
                            LocalPlacement {
                                log_id,
                                record,
                                gate,
                                move_in_progress: quiescing
                                    || moves.iter().any(|(log, _, _)| *log == log_id),
                                recovering: pending(&log_id) || installs.contains(&log_id),
                            }
                        })
                        .collect()
                }))
            })
        })
    }
}

impl<S: Store + 'static> Node<S> {
    /// Reads every local log against one store snapshot and one membership view.
    ///
    /// # Errors
    /// A store or log error while deriving placement.
    pub fn local_placements(&self) -> Result<Vec<LocalPlacement>, NodeError> {
        self.inner.read_local_placements()
    }

    /// Registers for changes before reading the first snapshot. `None` when already stopped.
    pub fn subscribe_local_placements(&self) -> Option<LocalPlacementSubscription<S>> {
        Some(LocalPlacementSubscription {
            node: Arc::downgrade(&self.inner),
            wakes: self.inner.replication.subscribe_local()?,
            last: None,
            wait_after_error: false,
        })
    }
}
