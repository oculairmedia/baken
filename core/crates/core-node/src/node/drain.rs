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

impl<S: Store + 'static> Node<S> {
    /// Durably block new local transfers to `member`, or lift that block.
    /// Existing transfers are not cancelled.
    ///
    /// # Errors
    /// The local drain marker could not be persisted.
    pub fn set_member_draining(&self, member: NodeId, draining: bool) -> Result<(), NodeError> {
        let _gate = lock(&self.inner.drain_gate);
        self.inner
            .persist_drain(member, draining)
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

    fn drain_state(&self, member: NodeId) -> io::Result<(bool, u64)> {
        let bytes = match fs::read(self.drain_marker(member)) {
            Ok(bytes) => bytes,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok((false, 0)),
            Err(error) => return Err(error),
        };
        match bytes.as_slice() {
            [] => Ok((true, 1)), // Legacy marker.
            [closed @ (0 | 1), epoch @ ..] => {
                let epoch = epoch.try_into().map_err(io::Error::other)?;
                Ok((*closed == 1, u64::from_be_bytes(epoch)))
            }
            _ => Err(io::Error::other("invalid drain state")),
        }
    }

    fn persist_drain(&self, member: NodeId, draining: bool) -> io::Result<u64> {
        use std::io::Write as _;
        let (closed, epoch) = self.drain_state(member)?;
        if closed == draining {
            return Ok(epoch);
        }
        let epoch = epoch
            .checked_add(u64::from(draining))
            .ok_or_else(|| io::Error::other("drain epoch exhausted"))?;
        fs::create_dir_all(&self.config.data_dir)?;
        let marker = self.drain_marker(member);
        let pending = marker.with_extension("pending");
        let mut file = File::create(&pending)?;
        file.write_all(&[u8::from(draining)])?;
        file.write_all(&epoch.to_be_bytes())?;
        file.sync_all()?;
        fs::rename(pending, marker)?;
        File::open(&self.config.data_dir)?.sync_all()?;
        Ok(epoch)
    }

    pub(crate) fn member_draining(&self, member: NodeId) -> bool {
        self.drain_state(member).map_or(true, |(closed, _)| closed)
    }

    pub(crate) fn admit_new_incoming_move(
        &self,
        new: bool,
        source: NodeId,
        log: LogId,
    ) -> Result<(), core_placement::pipeline::PrepareRefusal> {
        if new && !self.admit_move(self.id, source, log) {
            return Err(core_placement::pipeline::PrepareRefusal::MemberDraining);
        }
        Ok(())
    }

    pub(crate) fn admit_move(&self, target: NodeId, peer: NodeId, log_id: LogId) -> bool {
        let gate = lock(&self.drain_gate);
        if self.member_draining(target) {
            return false;
        }
        lock(&self.local_moves).insert((log_id, peer));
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
                .filter(|(_, peer)| member == self.id || *peer == member)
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
        if !view.is_member(&peer) || !view.has_capability(&peer, Capability::ADMIN_FULL) {
            return None;
        }
        let gate_epoch = self.persist_drain(self.id, set).ok()?;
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
        let Ok(_rpc) = timeout_at(deadline, self.inner.drain_rpc.lock()).await else {
            return Ok(DrainStatus::Unknown);
        };
        self.set_member_draining(member, true)?;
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
        let _rpc = self.inner.drain_rpc.lock().await;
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
