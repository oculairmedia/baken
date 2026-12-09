//! The node's membership: the signed op log it holds, the view evaluated from it, the claim judge
//! over the current view, and the access query the carrier's hook asks.

use std::sync::{Arc, Mutex, PoisonError};
use std::time::{SystemTime, UNIX_EPOCH};

use async_trait::async_trait;
use core_carrier::MembershipQuery;
use core_log::{ClaimContext, ClaimJudge};
use core_membership::store::{PersistError, load, write_stored};
use core_membership::{Inserted, MembershipLog, MembershipView, OpId, SignedOp};
use core_placement::MembershipJudge;
use core_proto::{AgentId, NodeId};
use core_store::Store;
use tokio::sync::watch;

/// Writes the ops one insert stored; on failure it puts the log back as it was before the insert.
type Persist = Box<dyn Fn(&mut MembershipLog, &[OpId]) -> Result<(), PersistError> + Send + Sync>;

/// The membership state of one node.
pub struct Membership {
    log: Mutex<MembershipLog>,
    view: watch::Sender<Arc<MembershipView>>,
    persist: Option<Persist>,
}

impl std::fmt::Debug for Membership {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Membership")
            .field("log", &self.log)
            .field("view", &self.view)
            .field("persistent", &self.persist.is_some())
            .finish()
    }
}

impl Membership {
    /// Membership of `constellation` from the ops the node holds, kept in memory only.
    #[must_use]
    pub fn new(constellation: OpId, ops: impl IntoIterator<Item = SignedOp>) -> Self {
        Self::from_log(MembershipLog::new(constellation), ops, None)
    }

    /// Membership of `constellation` kept in `store`: the ops stored earlier (re-verified), then
    /// `ops`. Every op that joins the DAG from then on, `ops` included, is written to the store, so
    /// ops learned from peers survive a restart.
    ///
    /// # Errors
    ///
    /// [`PersistError`] when the store fails or a stored op is invalid or belongs elsewhere.
    pub fn open<S: Store + 'static>(
        constellation: OpId,
        ops: impl IntoIterator<Item = SignedOp>,
        store: Arc<S>,
    ) -> Result<Self, PersistError> {
        let log = load(constellation, store.as_ref())?;
        let persist: Persist =
            Box::new(move |log, stored| write_stored(store.as_ref(), log, stored, wall_ms()));
        Ok(Self::from_log(log, ops, Some(persist)))
    }

    fn from_log(
        mut log: MembershipLog,
        ops: impl IntoIterator<Item = SignedOp>,
        persist: Option<Persist>,
    ) -> Self {
        for op in ops {
            let _ = insert_one(&mut log, op, persist.as_ref());
        }
        let view = Arc::new(log.evaluate().view);
        Self {
            log: Mutex::new(log),
            view: watch::Sender::new(view),
            persist,
        }
    }

    fn log(&self) -> std::sync::MutexGuard<'_, MembershipLog> {
        self.log.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// The current view.
    #[must_use]
    pub fn view(&self) -> Arc<MembershipView> {
        Arc::clone(&self.view.borrow())
    }

    /// Changes of the view.
    #[must_use]
    pub fn subscribe(&self) -> watch::Receiver<Arc<MembershipView>> {
        self.view.subscribe()
    }

    /// The constellation id.
    #[must_use]
    pub fn constellation(&self) -> OpId {
        self.view().constellation()
    }

    /// The heads of the op DAG.
    #[must_use]
    pub fn heads(&self) -> Vec<OpId> {
        self.log().heads().into_iter().collect()
    }

    /// Every op held.
    #[must_use]
    pub fn ops(&self) -> Vec<SignedOp> {
        self.log().ops().cloned().collect()
    }

    /// Whether the node lacks some of `heads` (or their past).
    #[must_use]
    pub fn lacks_any(&self, heads: &[OpId]) -> bool {
        let log = self.log();
        heads.iter().any(|head| !log.contains(head))
    }

    /// Whether `heads` (a peer's) miss one of this node's heads.
    #[must_use]
    pub fn peer_lacks(&self, heads: &[OpId]) -> bool {
        let log = self.log();
        let mut known = std::collections::BTreeSet::new();
        for head in heads {
            if log.contains(head) {
                known.insert(*head);
                known.extend(log.causal_past(head));
            }
        }
        log.heads().iter().any(|head| !known.contains(head))
    }

    /// Inserts ops; returns whether any was new (the view is then re-evaluated and published).
    /// With a store, an op whose write fails is left out, as if never received; a peer sends it
    /// again.
    pub fn insert(&self, ops: impl IntoIterator<Item = SignedOp>) -> bool {
        let mut log = self.log();
        let mut fresh = false;
        for op in ops {
            fresh |= insert_one(&mut log, op, self.persist.as_ref());
        }
        if fresh {
            let view = Arc::new(log.evaluate().view);
            drop(log);
            self.view.send_replace(view);
        }
        fresh
    }
}

/// Inserts one op and writes what it stored; whether the DAG gained an op.
fn insert_one(log: &mut MembershipLog, op: SignedOp, persist: Option<&Persist>) -> bool {
    let Ok(Inserted::Stored(stored)) = log.insert(op) else {
        return false;
    };
    persist.is_none_or(|persist| persist(log, &stored).is_ok())
}

fn wall_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |elapsed| {
            u64::try_from(elapsed.as_millis()).unwrap_or(u64::MAX)
        })
}

/// core-log's claim judge over the node's current view (placement's [`MembershipJudge`]).
#[derive(Clone, Debug)]
pub struct LiveJudge {
    view: watch::Receiver<Arc<MembershipView>>,
    agent: Option<AgentId>,
}

impl LiveJudge {
    /// A judge for any log (constellation-wide policy), or for `agent`'s log (per-agent overrides).
    #[must_use]
    pub fn new(membership: &Membership, agent: Option<AgentId>) -> Self {
        Self {
            view: membership.subscribe(),
            agent,
        }
    }
}

impl ClaimJudge for LiveJudge {
    fn claim_valid(&self, claim: &ClaimContext<'_>) -> bool {
        let view = Arc::clone(&self.view.borrow());
        MembershipJudge::new(&view, self.agent.as_ref()).claim_valid(claim)
    }
}

/// The carrier's membership query over the node's current view.
#[derive(Clone, Debug)]
pub struct MemberQuery(pub watch::Receiver<Arc<MembershipView>>);

#[async_trait]
impl MembershipQuery for MemberQuery {
    async fn is_member(&self, node: &NodeId) -> bool {
        self.0.borrow().is_member(node)
    }
}

#[cfg(test)]
mod tests {
    use std::collections::{BTreeMap, BTreeSet};

    use core_membership::{CatalogRoot, Op, OpHeader, OpPayload, Preset};
    use core_proto::crypto::NodeKey;
    use core_store::MemoryStore;

    use super::*;

    fn key(n: u8) -> NodeKey {
        NodeKey::from_seed(&[n; 32])
    }

    fn op(payload: OpPayload, parents: BTreeSet<OpId>, constellation: Option<OpId>) -> SignedOp {
        SignedOp::sign(
            &Op {
                header: OpHeader {
                    constellation,
                    issuer: key(1).node_id(),
                    parents,
                    ts_ms: 1,
                },
                payload,
                extensions: BTreeMap::new(),
            },
            &key(1),
        )
        .expect("op")
    }

    /// Node 1's genesis and the op that adds node 2.
    fn genesis_and_add() -> (SignedOp, SignedOp) {
        let genesis = op(
            OpPayload::Genesis {
                caps: Preset::FirstDevice.capabilities(),
                name: None,
                label: None,
                catalog_root: CatalogRoot([0; 16]),
            },
            BTreeSet::new(),
            None,
        );
        let add = op(
            OpPayload::Add {
                subject: key(2).node_id(),
                caps: Preset::DesktopNode.capabilities(),
                name: None,
            },
            BTreeSet::from([genesis.id()]),
            Some(genesis.id()),
        );
        (genesis, add)
    }

    #[test]
    fn an_op_learned_after_start_survives_a_reopen() {
        let (genesis, add) = genesis_and_add();
        let store = Arc::new(MemoryStore::default());
        let first =
            Membership::open(genesis.id(), [genesis.clone()], Arc::clone(&store)).expect("open");
        assert!(!first.view().is_member(&key(2).node_id()));
        assert!(first.insert([add.clone()]));
        drop(first);

        let reopened =
            Membership::open(genesis.id(), [genesis.clone()], Arc::clone(&store)).expect("reopen");
        assert!(reopened.view().is_member(&key(2).node_id()));
        let mut ids: Vec<OpId> = reopened.ops().iter().map(SignedOp::id).collect();
        ids.sort();
        let mut expected = vec![genesis.id(), add.id()];
        expected.sort();
        assert_eq!(ids, expected);
    }

    #[test]
    fn the_configured_ops_are_stored_too() {
        let (genesis, add) = genesis_and_add();
        let store = Arc::new(MemoryStore::default());
        drop(
            Membership::open(genesis.id(), [genesis.clone(), add], Arc::clone(&store))
                .expect("open"),
        );

        let reopened = Membership::open(genesis.id(), [], store).expect("reopen");
        assert!(reopened.view().is_member(&key(1).node_id()));
        assert!(reopened.view().is_member(&key(2).node_id()));
    }

    #[test]
    fn in_memory_membership_keeps_nothing() {
        let (genesis, add) = genesis_and_add();
        let membership = Membership::new(genesis.id(), [genesis.clone()]);
        assert!(membership.insert([add.clone()]));
        assert!(!membership.insert([add]));
        assert!(membership.view().is_member(&key(2).node_id()));
    }
}
