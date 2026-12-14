//! Bounded wait for a verified old holder's log segment (placement-v1 P-51).
use std::collections::BTreeMap;

use core_placement::FencedReport;
use core_proto::Epoch;
use core_store::EntryHash;

// An authenticated peer can still report an arbitrary missing head. Bound memory per agent.
const MAX_PENDING: usize = 64;

#[derive(Default)]
pub(super) struct PendingFences(BTreeMap<Epoch, FencedReport>);

impl PendingFences {
    pub(super) fn defer(&mut self, report: FencedReport) {
        self.0
            .entry(report.epoch)
            .and_modify(|old| {
                if old.head.seq < report.head.seq {
                    *old = report;
                }
            })
            .or_insert(report);
        if self.0.len() > MAX_PENDING {
            self.0.pop_first();
        }
    }

    pub(super) fn ready(
        &mut self,
        mut present: impl FnMut(&EntryHash) -> bool,
    ) -> Vec<FencedReport> {
        let mut ready = Vec::new();
        self.0.retain(|_, report| {
            if present(&report.head.hash) {
                ready.push(*report);
                false
            } else {
                true
            }
        });
        ready
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_log::Pos;
    use core_proto::crypto::NodeKey;
    use core_store::LogId;

    #[test]
    fn a_late_segment_releases_the_newest_report_once() {
        let mut pending = PendingFences::default();
        let report = FencedReport {
            log_id: LogId::from_bytes([1; 32]),
            epoch: Epoch::genesis(NodeKey::from_seed(&[3; 32]).node_id()),
            head: Pos {
                seq: 7,
                hash: EntryHash::from_bytes([7; 32]),
            },
        };
        pending.defer(report);
        pending.defer(FencedReport {
            head: Pos {
                seq: 6,
                hash: EntryHash::from_bytes([6; 32]),
            },
            ..report
        });
        assert!(pending.ready(|_| false).is_empty());
        assert_eq!(
            pending.ready(|hash| *hash == report.head.hash),
            vec![report]
        );
        assert!(pending.ready(|_| true).is_empty());
    }
}
