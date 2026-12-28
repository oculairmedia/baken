use std::fs::{self, File};
use std::io;

use super::{Inner, LogId, Node, NodeError, NodeId, Store, lock};

pub(crate) const MEMBER_DRAINING: &str = "member_draining";

/// Result of a local drain check, not a constellation-wide retirement proof.
#[derive(Debug, PartialEq, Eq)]
pub enum DrainStatus {
    /// A locally observed obligation prevents removal.
    Blocked {
        /// Known placements naming the member.
        held: usize,
        /// Locally registered transfers involving the member.
        open: usize,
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
        let held = self
            .inner
            .read_local_placements()?
            .iter()
            .filter(|placement| {
                placement
                    .record
                    .as_ref()
                    .and_then(core_placement::PlacementRecord::holder)
                    == Some(member)
            })
            .count();
        let open = lock(&self.inner.local_moves)
            .iter()
            .filter(|(_, peer)| member == self.inner.id || *peer == member)
            .count();
        Ok(if held == 0 && open == 0 {
            DrainStatus::Unknown
        } else {
            DrainStatus::Blocked { held, open }
        })
    }
}

impl<S: Store + 'static> Inner<S> {
    fn drain_marker(&self, member: NodeId) -> std::path::PathBuf {
        self.config
            .data_dir
            .join(format!("drain-{}", member.to_hex()))
    }

    fn persist_drain(&self, member: NodeId, draining: bool) -> io::Result<()> {
        let marker = self.drain_marker(member);
        fs::create_dir_all(&self.config.data_dir)?;
        if draining {
            File::options()
                .write(true)
                .create(true)
                .truncate(false)
                .open(marker)?
                .sync_all()?;
        } else if let Err(error) = fs::remove_file(marker)
            && error.kind() != io::ErrorKind::NotFound
        {
            return Err(error);
        }
        File::open(&self.config.data_dir)?.sync_all()
    }

    pub(crate) fn member_draining(&self, member: NodeId) -> bool {
        self.drain_marker(member).try_exists().unwrap_or(true)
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
