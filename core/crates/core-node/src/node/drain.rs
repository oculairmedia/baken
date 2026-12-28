use std::fs::{self, File};
use std::io;

use super::{Inner, LogId, Node, NodeError, NodeId, Store, lock};

pub(crate) const MEMBER_DRAINING: &str = "member_draining";

impl<S: Store + 'static> Node<S> {
    /// Durably block new local transfers to `member`, or lift that block.
    /// Existing transfers are not cancelled.
    ///
    /// # Errors
    /// The local drain marker could not be persisted.
    pub fn set_member_draining(&self, member: NodeId, draining: bool) -> Result<(), NodeError> {
        let _moves = lock(&self.inner.local_moves);
        self.inner
            .persist_drain(member, draining)
            .map_err(|error| NodeError::Membership(format!("drain marker: {error}")))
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
        let mut moves = lock(&self.local_moves);
        if self.member_draining(target) {
            return false;
        }
        moves.insert((log_id, peer));
        drop(moves);
        self.replication.touch(log_id);
        true
    }
}
