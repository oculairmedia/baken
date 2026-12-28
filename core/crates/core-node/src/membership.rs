//! The node's membership: the signed op log it holds, the view evaluated from it, the claim judge
//! over the current view, and the access query the carrier's hook asks.

use std::sync::{Arc, Mutex, PoisonError, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use async_trait::async_trait;
use core_carrier::MembershipQuery;
use core_log::{ClaimContext, ClaimJudge};
use core_membership::proof::ProofError;
use core_membership::store::{PersistError, load, write_stored};
use core_membership::{
    Inserted, MembershipLog, MembershipView, OpId, PushLimits, PushRefusal, SignedOp, proof_bundle,
    verify_push,
};
use core_placement::MembershipJudge;
use core_proto::{AgentId, NodeId};
use core_store::Store;
use tokio::sync::watch;

use crate::wire::MemberPush;

/// Writes the ops one insert stored; on failure it puts the log back as it was before the insert.
type Persist = Box<dyn Fn(&mut MembershipLog, &[OpId]) -> Result<(), PersistError> + Send + Sync>;

/// An insert that stopped at a failed store write. The op whose write failed, and the ops after it
/// in the same call, were left out, as if never received.
#[derive(Debug)]
pub struct WriteFailed {
    /// Whether ops before the failed one joined the DAG (the view was then re-evaluated and
    /// published).
    pub fresh: bool,
    /// Why the write failed.
    pub error: PersistError,
}

/// What [`Membership::insert_at_head`] did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HeadInsert {
    /// The op joined the DAG and is its single head.
    Applied,
    /// The op already is the single head, for example after a retry.
    AlreadyApplied,
    /// The held heads or the op's parents are not exactly the expected head, or the op does not
    /// belong to this constellation. Nothing changed.
    Conflict,
}

/// How to answer a peer's membership push.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PushReply {
    /// The peer holds everything this node holds; no answer.
    None,
    /// The peer lacks some of this node's ops; push them now.
    Now,
    /// A store write failed, so this node still lacks some of the peer's ops. Push after a delay:
    /// the peer then resends, which retries the write without a tight exchange loop.
    Later,
}

/// What receiving a peer's push did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Received {
    /// Whether an op joined the DAG (the view was re-evaluated and published).
    pub changed: bool,
    /// How to answer the peer.
    pub reply: PushReply,
}

/// The membership state of one node.
pub struct Membership {
    // Order local writer transactions with the whole insert, from persistence
    // through watch publication. Neither side takes this lock inside the store.
    updates: RwLock<()>,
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
            .finish_non_exhaustive()
    }
}

impl Membership {
    /// Membership of `constellation` from the ops the node holds, kept in memory only.
    #[must_use]
    pub fn new(constellation: OpId, ops: impl IntoIterator<Item = SignedOp>) -> Self {
        let mut log = MembershipLog::new(constellation);
        for op in ops {
            // Nothing to write without a store; an op the log refuses is left out, as before.
            let _ = log.insert(op);
        }
        Self::with_log(log, None)
    }

    /// Membership of `constellation` kept in `store`: the ops stored earlier (re-verified), then
    /// `ops`. Every op that joins the DAG from then on, `ops` included, is written to the store, so
    /// ops learned from peers survive a restart.
    ///
    /// # Errors
    ///
    /// [`PersistError::Store`] when the store fails, including the write of one of `ops`: those
    /// ops have no other source, so the open fails rather than drop them. Another [`PersistError`]
    /// when a stored op is invalid or belongs to another constellation.
    pub fn open<S: Store + 'static>(
        constellation: OpId,
        ops: impl IntoIterator<Item = SignedOp>,
        store: Arc<S>,
    ) -> Result<Self, PersistError> {
        let mut log = load(constellation, store.as_ref())?;
        let persist: Persist =
            Box::new(move |log, stored| write_stored(store.as_ref(), log, stored, wall_ms()));
        for op in ops {
            insert_one(&mut log, op, Some(&persist))?;
        }
        Ok(Self::with_log(log, Some(persist)))
    }

    fn with_log(log: MembershipLog, persist: Option<Persist>) -> Self {
        let view = Arc::new(log.evaluate().view);
        Self {
            updates: RwLock::new(()),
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

    /// Keep the published view current for one synchronous local writer transaction.
    pub(crate) fn while_current<T>(&self, action: impl FnOnce(&MembershipView) -> T) -> T {
        let _read = self.updates.read().unwrap_or_else(PoisonError::into_inner);
        action(&self.view())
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
    ///
    /// # Errors
    ///
    /// [`WriteFailed`] when a store write fails. That op and the ops after it are left out, as if
    /// never received, so inserting them again retries the write. The caller decides how to
    /// retry: an op signed on this node has no other source.
    pub fn insert(&self, ops: impl IntoIterator<Item = SignedOp>) -> Result<bool, WriteFailed> {
        let _update = self.updates.write().unwrap_or_else(PoisonError::into_inner);
        let mut log = self.log();
        let mut fresh = false;
        let mut failed = None;
        for op in ops {
            match insert_one(&mut log, op, self.persist.as_ref()) {
                Ok(added) => fresh |= added,
                Err(error) => {
                    failed = Some(error);
                    break;
                }
            }
        }
        if fresh {
            let view = Arc::new(log.evaluate().view);
            drop(log);
            self.view.send_replace(view);
        }
        failed.map_or(Ok(fresh), |error| Err(WriteFailed { fresh, error }))
    }

    /// Inserts `op` only while `expected` is the single head and the single parent of `op`. The
    /// check and the write are one step for every writer of this node. Another member can still
    /// write a concurrent op on its own node; it shows as a second head once it arrives.
    ///
    /// # Errors
    ///
    /// The store's [`PersistError`] when the write fails; nothing changed then.
    pub fn insert_at_head(&self, expected: OpId, op: SignedOp) -> Result<HeadInsert, PersistError> {
        let _update = self.updates.write().unwrap_or_else(PoisonError::into_inner);
        let mut log = self.log();
        let single = |id: OpId| log.heads().into_iter().eq([id]);
        if single(op.id()) {
            return Ok(HeadInsert::AlreadyApplied);
        }
        if !single(expected) || !op.op().header.parents.iter().eq([&expected]) {
            return Ok(HeadInsert::Conflict);
        }
        if !insert_one(&mut log, op, self.persist.as_ref())? {
            return Ok(HeadInsert::Conflict);
        }
        let view = Arc::new(log.evaluate().view);
        drop(log);
        self.view.send_replace(view);
        Ok(HeadInsert::Applied)
    }

    /// Takes a peer's push (`ops`, and the peer's `heads`) and says how to answer it. A failed
    /// write is answered [`PushReply::Later`], never [`PushReply::Now`]: the peer would resend at
    /// once, and with the store still failing the two nodes would loop.
    pub fn receive(&self, ops: impl IntoIterator<Item = SignedOp>, heads: &[OpId]) -> Received {
        match self.insert(ops) {
            Ok(changed) => Received {
                changed,
                reply: if self.peer_lacks(heads) {
                    PushReply::Now
                } else {
                    PushReply::None
                },
            },
            Err(failed) => Received {
                changed: failed.fresh,
                reply: PushReply::Later,
            },
        }
    }

    /// Takes `push` from `pusher`, which this node does not hold as an active member
    /// (membership-v1 7.4): its envelopes are checked on a copy of the log under the default push
    /// limits, and the ops they add are inserted only when they make the pusher active. The answer
    /// is then as for a member's push.
    ///
    /// # Errors
    ///
    /// [`PushRefusal`] when the push does not admit its pusher; nothing it carried is kept.
    pub fn receive_proof(
        &self,
        pusher: NodeId,
        push: &MemberPush,
    ) -> Result<Received, PushRefusal> {
        let envelopes = push.envelopes.iter().map(Vec::as_slice);
        let ops = verify_push(&self.log(), pusher, envelopes, PushLimits::default())?;
        Ok(self.receive(ops, &push.heads))
    }

    /// The envelopes that prove `node`'s membership to a peer that lacks its admission, parents
    /// first, within `limits` (membership-v1 7.4).
    ///
    /// # Errors
    ///
    /// [`ProofError::NotMember`] when `node` is not active here, [`ProofError::TooLarge`] when the
    /// proof exceeds `limits`.
    pub fn proof_of(&self, node: &NodeId, limits: PushLimits) -> Result<Vec<Vec<u8>>, ProofError> {
        proof_bundle(&self.log(), node, limits)
    }
}

/// Inserts one op and writes what it stored; whether the DAG gained an op. An op the log refuses
/// or holds already is not an error.
///
/// # Errors
///
/// The store's [`PersistError`] when the write fails; the log is then as it was before.
fn insert_one(
    log: &mut MembershipLog,
    op: SignedOp,
    persist: Option<&Persist>,
) -> Result<bool, PersistError> {
    let Ok(Inserted::Stored(stored)) = log.insert(op) else {
        return Ok(false);
    };
    persist.map_or(Ok(()), |persist| persist(log, &stored))?;
    Ok(true)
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
    use std::sync::atomic::{AtomicBool, Ordering};

    use core_membership::{CatalogRoot, Op, OpHeader, OpPayload, Preset};
    use core_proto::crypto::NodeKey;
    use core_store::{BindingsStore, MemoryStore, StoreError, Txn};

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
        assert!(matches!(first.insert([add.clone()]), Ok(true)));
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
    fn a_writer_waiting_on_a_persisted_revoke_observes_its_published_view() {
        use std::sync::mpsc::channel;
        use std::time::Duration;

        let (genesis, add) = genesis_and_add();
        let subject = key(2).node_id();
        let revoke = op(
            OpPayload::Revoke {
                subject,
                reason: None,
            },
            BTreeSet::from([add.id()]),
            Some(genesis.id()),
        );
        let store = Arc::new(MemoryStore::default());
        let members = Membership::open(genesis.id(), [genesis, add], store).expect("open");
        // Pause the insert after the first op is persisted, before publishing
        // the batch. The previous view must no longer admit a new write.
        let (persisted, saved) = channel();
        let (resume, paused) = channel();
        let tail = std::iter::from_fn(move || {
            persisted.send(()).expect("announce write");
            paused.recv_timeout(Duration::from_secs(5)).expect("resume");
            None
        });
        std::thread::scope(|scope| {
            let update = scope.spawn(|| members.insert(std::iter::once(revoke).chain(tail)));
            saved.recv_timeout(Duration::from_secs(5)).expect("persist");
            assert!(members.view().is_member(&subject));
            assert!(members.updates.try_read().is_err());
            let writer = scope.spawn(|| members.while_current(|view| view.is_member(&subject)));
            resume.send(()).expect("publish");
            assert!(update.join().expect("insert").expect("revoke"));
            assert!(!writer.join().expect("writer"));
        });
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
    fn in_memory_membership_tells_a_new_op_from_a_held_one() {
        let (genesis, add) = genesis_and_add();
        let membership = Membership::new(genesis.id(), [genesis.clone()]);
        assert!(matches!(membership.insert([add.clone()]), Ok(true)));
        assert!(matches!(membership.insert([add]), Ok(false)));
        assert!(membership.view().is_member(&key(2).node_id()));
    }

    #[test]
    fn a_failed_write_at_open_fails_the_open() {
        let (genesis, _) = genesis_and_add();
        let store = Arc::new(FlakyStore::default());
        store.failing.store(true, Ordering::SeqCst);
        let opened = Membership::open(genesis.id(), [genesis.clone()], store);
        assert!(matches!(opened, Err(PersistError::Store(_))));
    }

    #[test]
    fn a_failed_write_is_told_apart_from_a_held_op() {
        let (genesis, add) = genesis_and_add();
        let store = Arc::new(FlakyStore::default());
        let membership =
            Membership::open(genesis.id(), [genesis.clone()], Arc::clone(&store)).expect("open");
        store.failing.store(true, Ordering::SeqCst);
        let failed = membership.insert([add.clone()]).expect_err("write fails");
        assert!(!failed.fresh);
        assert!(matches!(failed.error, PersistError::Store(_)));
        assert!(!membership.view().is_member(&key(2).node_id()));

        store.failing.store(false, Ordering::SeqCst);
        assert!(matches!(membership.insert([add.clone()]), Ok(true)));
        assert!(matches!(membership.insert([add]), Ok(false)));
    }

    /// An op of node 1 that adds node `n` after `parents`.
    fn add_after(genesis: &SignedOp, n: u8, parents: &[&SignedOp]) -> SignedOp {
        op(
            OpPayload::Add {
                subject: key(n).node_id(),
                caps: Preset::DesktopNode.capabilities(),
                name: None,
            },
            parents.iter().map(|op| op.id()).collect(),
            Some(genesis.id()),
        )
    }

    #[test]
    fn an_op_at_the_expected_head_applies_once() {
        let (genesis, add) = genesis_and_add();
        let store = Arc::new(MemoryStore::default());
        let membership =
            Membership::open(genesis.id(), [genesis.clone()], Arc::clone(&store)).expect("open");
        let insert = || membership.insert_at_head(genesis.id(), add.clone());
        assert_eq!(insert().expect("write"), HeadInsert::Applied);
        assert!(membership.view().is_member(&key(2).node_id()));
        assert_eq!(insert().expect("retry"), HeadInsert::AlreadyApplied);
        let reopened = Membership::open(genesis.id(), [], store).expect("reopen");
        assert_eq!(reopened.heads(), [add.id()]);
    }

    #[test]
    fn a_different_head_or_parent_changes_nothing() {
        let (genesis, add) = genesis_and_add();
        let membership = Membership::new(genesis.id(), [genesis.clone(), add.clone()]);
        let conflict = |membership: &Membership, expected: &SignedOp, op: SignedOp| {
            let held = membership.heads();
            assert_eq!(
                membership
                    .insert_at_head(expected.id(), op)
                    .expect("no write"),
                HeadInsert::Conflict
            );
            assert_eq!(membership.heads(), held);
        };
        // The head moved on, the expected head is wrong, or the op names other parents.
        conflict(&membership, &genesis, add_after(&genesis, 3, &[&genesis]));
        conflict(&membership, &genesis, add_after(&genesis, 3, &[&add]));
        conflict(&membership, &add, add_after(&genesis, 3, &[&genesis]));
        conflict(&membership, &add, add_after(&genesis, 3, &[&genesis, &add]));
        // Two heads never match, not even for one of them.
        let other = add_after(&genesis, 4, &[&genesis]);
        assert!(matches!(membership.insert([other.clone()]), Ok(true)));
        conflict(&membership, &add, add_after(&genesis, 3, &[&add]));
        conflict(&membership, &genesis, other);
    }

    #[test]
    fn a_failed_write_at_the_head_leaves_nothing() {
        let (genesis, add) = genesis_and_add();
        let store = Arc::new(FlakyStore::default());
        let membership =
            Membership::open(genesis.id(), [genesis.clone()], Arc::clone(&store)).expect("open");
        store.failing.store(true, Ordering::SeqCst);
        let failed = membership.insert_at_head(genesis.id(), add.clone());
        assert!(matches!(failed, Err(PersistError::Store(_))));
        assert_eq!(membership.heads(), [genesis.id()]);
        store.failing.store(false, Ordering::SeqCst);
        assert_eq!(
            membership
                .insert_at_head(genesis.id(), add)
                .expect("written"),
            HeadInsert::Applied
        );
    }

    #[test]
    fn one_of_many_competing_ops_applies() {
        let (genesis, _) = genesis_and_add();
        for _ in 0..20 {
            let membership = Membership::new(genesis.id(), [genesis.clone()]);
            let start = std::sync::Barrier::new(16);
            let applied = std::thread::scope(|scope| {
                let racers: Vec<_> = (2..18)
                    .map(|n| {
                        let op = add_after(&genesis, n, &[&genesis]);
                        let (membership, start, expected) = (&membership, &start, genesis.id());
                        scope.spawn(move || {
                            start.wait();
                            membership.insert_at_head(expected, op).expect("no store")
                        })
                    })
                    .collect();
                racers
                    .into_iter()
                    .map(|racer| racer.join().expect("racer"))
                    .filter(|outcome| *outcome == HeadInsert::Applied)
                    .count()
            });
            assert_eq!(applied, 1);
            assert_eq!(membership.heads().len(), 1);
            assert_eq!(membership.ops().len(), 2);
        }
    }

    #[test]
    fn a_push_whose_write_fails_is_answered_later_not_now() {
        let (genesis, add) = genesis_and_add();
        let store = Arc::new(FlakyStore::default());
        let membership =
            Membership::open(genesis.id(), [genesis.clone()], Arc::clone(&store)).expect("open");
        store.failing.store(true, Ordering::SeqCst);
        let received = membership.receive([genesis.clone(), add.clone()], &[add.id()]);
        assert_eq!(
            received,
            Received {
                changed: false,
                reply: PushReply::Later
            }
        );

        store.failing.store(false, Ordering::SeqCst);
        let received = membership.receive([genesis.clone(), add.clone()], &[add.id()]);
        assert_eq!(
            received,
            Received {
                changed: true,
                reply: PushReply::None
            }
        );
    }

    #[test]
    fn a_push_from_a_peer_that_lacks_ops_is_answered_now() {
        let (genesis, add) = genesis_and_add();
        let membership = Membership::new(genesis.id(), [genesis.clone(), add]);
        let received = membership.receive([genesis.clone()], &[genesis.id()]);
        assert_eq!(
            received,
            Received {
                changed: false,
                reply: PushReply::Now
            }
        );
    }

    /// A [`MemoryStore`] whose writes fail while `failing` is set.
    #[derive(Default)]
    struct FlakyStore {
        inner: MemoryStore,
        failing: AtomicBool,
    }

    impl Store for FlakyStore {
        fn read<T, E: From<StoreError>>(
            &self,
            f: impl FnOnce(&dyn Txn) -> Result<T, E>,
        ) -> Result<T, E> {
            self.inner.read(f)
        }

        fn write<T, E: From<StoreError>>(
            &self,
            f: impl FnOnce(&mut dyn Txn) -> Result<T, E>,
        ) -> Result<T, E> {
            if self.failing.load(Ordering::SeqCst) {
                return Err(StoreError::Invalid("injected write failure".into()).into());
            }
            self.inner.write(f)
        }

        fn bindings(&self) -> &dyn BindingsStore {
            self.inner.bindings()
        }

        fn schema_version(&self) -> u32 {
            self.inner.schema_version()
        }
    }
}
