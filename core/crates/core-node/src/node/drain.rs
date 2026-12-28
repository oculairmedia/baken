mod removal;
pub use removal::{DrainRemoval, DrainRemovalRequest};

use std::fs::{self, File};
use std::io;

use core_membership::{Capability, OpId};
use tokio::time::{Instant, timeout_at};

use super::{Inner, LogId, Node, NodeError, NodeId, PlaceMessage, Store, lock, wire};

pub(crate) const MEMBER_DRAINING: &str = "member_draining";

/// Result of a local drain check, not a constellation-wide retirement proof.
#[derive(Debug, PartialEq, Eq)]
pub enum DrainStatus {
    /// The authenticated member attested that it has no obligations at this head.
    Drained {
        /// Remote gate generation.
        gate_epoch: u64,
        /// Shared membership head.
        head: OpId,
    },
    /// A locally observed obligation prevents removal.
    Blocked {
        /// Known placements naming the member.
        held: u64,
        /// Locally registered transfers involving the member.
        open: u64,
        /// Placements whose obligations are unknown.
        unresolved: u64,
    },
    /// No proof of emptiness is available.
    Unknown,
}

#[derive(Clone, Copy, Default)]
struct GateState {
    closed: bool,
    epoch: u64,
    owner: Option<NodeId>,
}

impl GateState {
    fn decode(bytes: &[u8]) -> io::Result<Self> {
        if bytes.is_empty() {
            return Ok(Self {
                closed: true,
                epoch: 1,
                owner: None,
            });
        }
        let [closed @ (0 | 1), epoch @ ..] = bytes else {
            return Err(io::Error::other("invalid drain state"));
        };
        let (epoch, owner) = epoch
            .split_at_checked(8)
            .ok_or_else(|| io::Error::other("missing gate epoch"))?;
        let epoch = u64::from_be_bytes(epoch.try_into().map_err(io::Error::other)?);
        let owner = if owner.is_empty() {
            None
        } else {
            Some(NodeId::from_bytes(
                owner.try_into().map_err(io::Error::other)?,
            ))
        };
        Ok(Self {
            closed: *closed == 1,
            epoch,
            owner,
        })
    }

    fn permits(self, peer: NodeId, set: bool, owner_active: bool) -> bool {
        !self.closed || self.owner == Some(peer) || (set && !owner_active)
    }
}

fn active_admin(view: &core_membership::MembershipView, member: NodeId) -> bool {
    view.is_member(&member) && view.has_capability(&member, Capability::ADMIN_FULL)
}

#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub(crate) enum MoveRole {
    Source,
    Target,
}

impl<S: Store + 'static> Node<S> {
    /// Durably block new local transfers to `member`, or lift that block.
    /// Existing transfers are not cancelled.
    ///
    /// # Errors
    /// The local drain marker could not be persisted.
    pub fn set_member_draining(&self, member: NodeId, draining: bool) -> Result<(), NodeError> {
        let _gate = lock(&self.inner.drain_gate);
        self.inner
            .persist_local_drain(member, draining)
            .map(|_| ())
            .map_err(|error| NodeError::Membership(format!("drain marker: {error}")))
    }

    /// Check local obligations under the drain gate. An empty replica is never a proof that
    /// the member cannot hold an unreplicated log or participate in a move elsewhere.
    ///
    /// # Errors
    /// The local store could not produce its placement snapshot.
    pub fn member_drain_status(&self, member: NodeId) -> Result<DrainStatus, NodeError> {
        let _gate = lock(&self.inner.drain_gate);
        if !self.inner.member_draining(member) {
            return Ok(DrainStatus::Unknown);
        }
        Ok(self
            .inner
            .drain_counts(member)?
            .blocked()
            .unwrap_or(DrainStatus::Unknown))
    }
}

impl<S: Store + 'static> Inner<S> {
    fn drain_marker(&self, member: NodeId) -> std::path::PathBuf {
        self.config
            .data_dir
            .join(format!("drain-{}", member.to_hex()))
    }

    fn drain_state(&self, member: NodeId) -> io::Result<GateState> {
        match fs::read(self.drain_marker(member)) {
            Ok(bytes) => GateState::decode(&bytes),
            Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(GateState::default()),
            Err(error) => Err(error),
        }
    }

    fn persist_local_drain(&self, member: NodeId, draining: bool) -> io::Result<u64> {
        let state = self.drain_state(member)?;
        if member == self.id && state.owner.is_some() {
            return Err(io::Error::other("remote-owned self drain"));
        }
        self.persist_drain(member, draining, None)
    }

    fn persist_drain(
        &self,
        member: NodeId,
        draining: bool,
        owner: Option<NodeId>,
    ) -> io::Result<u64> {
        persist_gate(
            &self.config.data_dir,
            &self.drain_marker(member),
            draining,
            owner,
            core_projection::materialize::sync_directory,
        )
    }

    pub(crate) fn member_draining(&self, member: NodeId) -> bool {
        self.drain_state(member).map_or(true, |state| state.closed)
    }

    pub(crate) fn admit_new_incoming_move(
        &self,
        new: bool,
        source: NodeId,
        log: LogId,
    ) -> Result<(), core_placement::pipeline::PrepareRefusal> {
        if new && !self.admit_move(self.id, source, log, MoveRole::Target) {
            return Err(core_placement::pipeline::PrepareRefusal::MemberDraining);
        }
        Ok(())
    }

    pub(crate) fn admit_move(
        &self,
        target: NodeId,
        peer: NodeId,
        log_id: LogId,
        role: MoveRole,
    ) -> bool {
        let gate = lock(&self.drain_gate);
        if self.member_draining(target) {
            return false;
        }
        lock(&self.local_moves).insert((log_id, peer, role));
        drop(gate);
        self.replication.touch(log_id);
        true
    }
}

impl<S: Store + 'static> Inner<S> {
    /// Serialize writes that can establish a new local holder with self-drain.
    pub(crate) fn while_accepting_holdings<T>(
        &self,
        write: impl FnOnce() -> Result<T, NodeError>,
    ) -> Result<T, NodeError> {
        let _gate = lock(&self.drain_gate);
        if self.member_draining(self.id) {
            return Err(NodeError::Refused(MEMBER_DRAINING.into()));
        }
        write()
    }
}

#[derive(Default)]
struct Counts {
    held: u64,
    open: u64,
    unresolved: u64,
}

impl Counts {
    fn blocked(&self) -> Option<DrainStatus> {
        (self.held != 0 || self.open != 0 || self.unresolved != 0).then_some(DrainStatus::Blocked {
            held: self.held,
            open: self.open,
            unresolved: self.unresolved,
        })
    }
}

impl<S: Store + 'static> Inner<S> {
    fn drain_head(&self) -> Option<OpId> {
        match self.membership.heads().as_slice() {
            [head] => Some(*head),
            _ => None,
        }
    }

    fn drain_counts(&self, member: NodeId) -> Result<Counts, NodeError> {
        // Sample transfers first: a finishing inbound move must appear here or in the later store snapshot.
        let open = u64::try_from(
            lock(&self.local_moves)
                .iter()
                .filter(|(_, peer, _)| member == self.id || *peer == member)
                .count(),
        )
        .unwrap_or(u64::MAX);
        let mut counts = Counts {
            open,
            ..Counts::default()
        };
        for placement in self.read_local_placements()? {
            let holder = placement
                .record
                .as_ref()
                .and_then(core_placement::PlacementRecord::holder);
            counts.held += u64::from(holder == Some(member));
            counts.unresolved += u64::from(holder.is_none() || placement.recovering);
        }
        Ok(counts)
    }

    pub(crate) fn answer_drain(&self, peer: NodeId, nonce: u64, set: bool) -> Option<PlaceMessage> {
        let _gate = lock(&self.drain_gate);
        let head = self.drain_head()?;
        let view = self.membership.view();
        if !view.is_member(&self.id) || peer == self.id {
            return None;
        }
        if !active_admin(&view, peer) {
            return None;
        }
        let state = self.drain_state(self.id).ok()?;
        let owner_active = state.owner.is_some_and(|owner| active_admin(&view, owner));
        if !state.permits(peer, set, owner_active) {
            return None;
        }
        let gate_epoch = match self.persist_drain(self.id, set, Some(peer)) {
            Ok(epoch) => epoch,
            Err(error) => {
                eprintln!("drain state write failed: {error}");
                return None;
            }
        };
        let Counts {
            held,
            open,
            unresolved,
        } = self.drain_counts(self.id).ok()?;
        (self.drain_head() == Some(head)).then_some(PlaceMessage::DrainStatement {
            nonce,
            held,
            open,
            unresolved,
            membership_head: *head.as_bytes(),
            gate_epoch,
        })
    }

    fn drain_lock(&self, member: NodeId) -> std::sync::Arc<tokio::sync::Mutex<()>> {
        let mut locks = lock(&self.drain_rpc);
        locks.retain(|_, lock| lock.strong_count() > 0);
        if let Some(lock) = locks.get(&member).and_then(std::sync::Weak::upgrade) {
            return lock;
        }
        let lock = std::sync::Arc::new(tokio::sync::Mutex::new(()));
        locks.insert(member, std::sync::Arc::downgrade(&lock));
        lock
    }

    async fn exchange_drain(
        &self,
        member: NodeId,
        set: bool,
        deadline: Instant,
    ) -> Option<PlaceMessage> {
        let mut bytes = [0; 8];
        getrandom::fill(&mut bytes).ok()?;
        let nonce = u64::from_be_bytes(bytes);
        let reply = timeout_at(deadline, async {
            let link = self
                .carrier
                .dial_stream(&self.addr(member), wire::PLACE_ALPN)
                .await
                .ok()?;
            if link.control.remote().node_id() != Some(&member) {
                return None;
            }
            wire::place_round_trip(link.stream, &PlaceMessage::DrainRequest { nonce, set }).await
        })
        .await
        .ok()??;
        matches!(reply, PlaceMessage::DrainStatement { nonce: echo, .. } if echo == nonce)
            .then_some(reply)
    }
}

impl<S: Store + 'static> Node<S> {
    /// Close local admission and ask `member` to close its gate and attest its holdings.
    /// `deadline` is absolute; failure leaves the local gate closed.
    ///
    /// # Errors
    /// The gate or local placement snapshot could not be persisted or read.
    pub async fn drain_member(
        &self,
        member: NodeId,
        deadline: Instant,
    ) -> Result<DrainStatus, NodeError> {
        let rpc = self.inner.drain_lock(member);
        let Ok(_rpc) = timeout_at(deadline, rpc.lock()).await else {
            return Ok(DrainStatus::Unknown);
        };
        self.set_member_draining(member, true)?;
        self.fresh_drain_status(member, deadline).await
    }

    async fn fresh_drain_status(
        &self,
        member: NodeId,
        deadline: Instant,
    ) -> Result<DrainStatus, NodeError> {
        let Some(PlaceMessage::DrainStatement {
            held,
            open,
            unresolved,
            membership_head,
            gate_epoch,
            ..
        }) = self.inner.exchange_drain(member, true, deadline).await
        else {
            return Ok(DrainStatus::Unknown);
        };
        let _gate = lock(&self.inner.drain_gate);
        let head = OpId::from_bytes(membership_head);
        if gate_epoch == 0 || !self.inner.member_draining(member) {
            return Ok(DrainStatus::Unknown);
        }
        let own = self.inner.drain_counts(member)?;
        if self.inner.drain_head() != Some(head) {
            return Ok(DrainStatus::Unknown);
        }
        let counts = Counts {
            held: held.max(own.held),
            open: open.max(own.open),
            unresolved: unresolved.max(own.unresolved),
        };
        Ok(counts
            .blocked()
            .unwrap_or(DrainStatus::Drained { gate_epoch, head }))
    }

    /// Lift both gates; retry if the remote lift cannot be confirmed.
    ///
    /// # Errors
    /// The peer did not acknowledge the lift, or local persistence failed.
    pub async fn lift_drain(&self, member: NodeId) -> Result<(), NodeError> {
        let rpc = self.inner.drain_lock(member);
        let _rpc = rpc.lock().await;
        if !self.inner.membership.view().is_member(&member) {
            return Err(NodeError::Refused("member_inactive".into()));
        }
        let deadline = Instant::now() + std::time::Duration::from_secs(10);
        if self
            .inner
            .exchange_drain(member, false, deadline)
            .await
            .is_none()
        {
            return Err(NodeError::HolderNotReachable);
        }
        self.set_member_draining(member, false)
    }
}

fn persist_gate(
    dir: &std::path::Path,
    marker: &std::path::Path,
    draining: bool,
    owner: Option<NodeId>,
    sync: impl FnOnce(&std::path::Path) -> io::Result<()>,
) -> io::Result<u64> {
    use std::io::Write as _;
    let (state, exists) = match fs::read(marker) {
        Ok(bytes) => (GateState::decode(&bytes)?, true),
        Err(error) if error.kind() == io::ErrorKind::NotFound => (GateState::default(), false),
        Err(error) => return Err(error),
    };
    if state.closed == draining && state.owner == owner.filter(|_| draining) {
        // A previous rename may be visible even if its directory sync failed.
        if exists {
            sync(dir)?;
        }
        return Ok(state.epoch);
    }
    let epoch = state
        .epoch
        .checked_add(u64::from(draining))
        .ok_or_else(|| io::Error::other("drain epoch exhausted"))?;
    fs::create_dir_all(dir)?;
    let pending = marker.with_extension("pending");
    let mut file = File::create(&pending)?;
    file.write_all(&[u8::from(draining)])?;
    file.write_all(&epoch.to_be_bytes())?;
    if let Some(owner) = owner.filter(|_| draining) {
        file.write_all(owner.as_bytes())?;
    }
    file.sync_all()?;
    drop(file);
    fs::rename(pending, marker)?;
    sync(dir)?;
    Ok(epoch)
}

#[cfg(test)]
mod owner_tests {
    use super::*;

    #[test]
    fn retry_syncs_visible_gate_after_failed_barrier() {
        let dir = tempfile::tempdir().expect("tempdir");
        let marker = dir.path().join("gate");
        let a = NodeId::from_bytes([1; 32]);
        let b = NodeId::from_bytes([2; 32]);
        for (closed, owner, epoch) in [(true, Some(a), 1), (true, Some(b), 2), (false, None, 2)] {
            assert!(
                persist_gate(dir.path(), &marker, closed, owner, |_| Err(
                    io::Error::other("sync failed")
                ))
                .is_err()
            );
            let mut synced = false;
            let retried = persist_gate(dir.path(), &marker, closed, owner, |_| {
                synced = true;
                Ok(())
            })
            .expect("retry");
            assert!(synced, "retry must sync the visible marker");
            assert_eq!(retried, epoch);
        }
    }

    #[test]
    fn completing_source_keeps_return_target_obligation() {
        let log = LogId::from_bytes([1; 32]);
        let peer = NodeId::from_bytes([2; 32]);
        let mut moves = std::collections::BTreeSet::new();
        moves.insert((log, peer, MoveRole::Source)); // A -> B registered on A.
        moves.insert((log, peer, MoveRole::Target)); // B -> A prepare admitted before A processes LogChanged.
        moves.remove(&(log, peer, MoveRole::Source)); // A finishes processing A -> B.
        assert_eq!(moves.len(), 1);
    }

    #[test]
    fn foreign_admin_cannot_lift_or_reuse_an_active_owners_gate() {
        let owner = NodeId::from_bytes([1; 32]);
        let other = NodeId::from_bytes([2; 32]);
        let state = GateState {
            closed: true,
            epoch: 3,
            owner: Some(owner),
        };
        assert!(!state.permits(other, false, true));
        assert!(!state.permits(other, true, true));
        assert!(state.permits(other, true, false));
        assert!(state.permits(owner, false, true));
    }
}
