use super::{Inner, LogId, Node, Store};

impl<S: Store + 'static> Inner<S> {
    pub(crate) fn watch_recovery(&self, log_id: LogId, now: u64) -> u64 {
        let since = self.startup.watch(log_id, now);
        self.replication.touch(log_id);
        since
    }

    pub(crate) fn finish_recovery(&self, log_id: LogId) {
        self.startup.done(log_id);
        self.replication.touch(log_id);
    }
}

impl<S: Store + 'static> Node<S> {
    /// Successful sealed scans, Git object batches loaded and fallback checkouts.
    #[cfg(feature = "testing")]
    #[must_use]
    pub fn late_scan_counts(&self) -> (usize, usize, usize) {
        let [scans, batches, checkouts] = self
            .inner
            .late_counts
            .each_ref()
            .map(|counter| counter.load(std::sync::atomic::Ordering::Relaxed));
        (scans, batches, checkouts)
    }
}
