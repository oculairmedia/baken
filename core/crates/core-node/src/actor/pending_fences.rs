//! Bounded wait for a verified old holder's log segment (placement-v1 P-51).
use std::collections::BTreeMap;

use core_log::{AgentLog, ClaimJudge, SignedEntry};
use core_placement::fenced::{FencedAssessment, FencedReport, assess};
use core_proto::crypto::NodeKey;
use core_proto::{Epoch, NodeId};
use core_store::{EntryHash, Store};

use super::fenced_projection::{Failure, recording_update};

// An authenticated peer can still report an arbitrary missing head. Bound memory per agent.
const MAX_PENDING: usize = 64;

/// Only a report from the authenticated claimant authorizes a retry. The store's
/// divergence rows describe observed forks, including ones nobody has reported.
#[derive(Default)]
pub(super) struct PendingFences(BTreeMap<Epoch, (FencedReport, EntryHash)>);

impl PendingFences {
    /// Reassess against the same snapshot that will receive the signed entries. A
    /// delayed input rolls back the transaction, including any earlier sibling.
    pub(super) fn record<J: ClaimJudge>(
        &mut self,
        store: &impl Store,
        log: &AgentLog<'_, J>,
        key: &NodeKey,
        sender: NodeId,
        report: FencedReport,
        ts_ms: u64,
    ) -> Result<Vec<SignedEntry>, Failure> {
        if sender != report.epoch.claimant || report.log_id != log.log_id() {
            return Ok(Vec::new());
        }
        let result = store.write(|txn| {
            let analysis = log.analyze(txn)?;
            if analysis
                .canonical
                .is_none_or(|epoch| epoch.claimant != key.node_id())
            {
                return Ok(Vec::new());
            }
            if let Some(head) = txn.entry(&report.head.hash)?
                && (head.epoch, head.seq, head.log_id)
                    != (report.epoch, report.head.seq, report.log_id)
            {
                return Ok(Vec::new());
            }
            match assess(&report, &sender, &analysis, txn)? {
                FencedAssessment::NeedEntries { .. } => {
                    return Err(Failure::Missing(report.head.hash));
                }
                FencedAssessment::Divergent { .. } => {}
                _ => return Ok(Vec::new()),
            }
            let mut entries = Vec::new();
            // A report also covers already-recorded divergences of this
            // epoch whose tails may have grown (log-v1 section 8.4).
            for divergence in analysis
                .divergences
                .iter()
                .filter(|d| d.inputs.stranded_epoch == report.epoch)
            {
                if let Some(projection) = recording_update(txn, &analysis.line, divergence)? {
                    entries.push(log.record_divergence(
                        txn,
                        key,
                        divergence,
                        &projection,
                        ts_ms,
                    )?);
                }
            }
            Ok(entries)
        });
        if let Err(Failure::Missing(hash)) = result {
            self.defer(report, hash);
            return Ok(Vec::new());
        }
        result
    }

    fn defer(&mut self, report: FencedReport, missing: EntryHash) {
        self.0
            .entry(report.epoch)
            .and_modify(|(old, waiting)| {
                if old.head.seq < report.head.seq || old.head == report.head {
                    *old = report;
                    *waiting = missing;
                }
            })
            .or_insert((report, missing));
        if self.0.len() > MAX_PENDING {
            self.0.pop_first();
        }
    }

    pub(super) fn ready_in(&mut self, store: &impl Store) -> Vec<FencedReport> {
        self.ready(|hash| {
            store
                .read(|txn| {
                    let Some(entry) = txn.entry(hash)? else {
                        return Ok(false);
                    };
                    Ok::<_, core_store::StoreError>(match entry.payload_state {
                        core_store::PayloadState::Missing => false,
                        core_store::PayloadState::Pruned => true,
                        core_store::PayloadState::Stored => {
                            txn.blob_len(&entry.payload_hash)?.is_some()
                        }
                    })
                })
                .unwrap_or(false)
        })
    }

    fn ready(&mut self, mut complete: impl FnMut(&EntryHash) -> bool) -> Vec<FencedReport> {
        let mut ready = Vec::new();
        self.0.retain(|_, (report, missing)| {
            if complete(missing) {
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
    use core_log::{
        EpochOpen, Incoming, LogError, Payload, Pos, Reason, StructuralJudge, blob, payload::kind,
    };
    use core_projection::layout::ConversationKey;
    use core_proto::AgentId;
    use core_store::{LogId, MemoryStore, PayloadState};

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
        pending.defer(report, report.head.hash);
        pending.defer(
            FencedReport {
                head: Pos {
                    seq: 6,
                    hash: EntryHash::from_bytes([6; 32]),
                },
                ..report
            },
            EntryHash::from_bytes([6; 32]),
        );
        assert!(pending.ready(|_| false).is_empty());
        assert_eq!(
            pending.ready(|hash| *hash == report.head.hash),
            vec![report]
        );
        assert!(pending.ready(|_| true).is_empty());
    }

    fn position(entry: &SignedEntry) -> Pos {
        Pos {
            seq: entry.header().seq,
            hash: entry.hash(),
        }
    }

    struct IncompleteLog {
        source: MemoryStore,
        replica: MemoryStore,
        report: FencedReport,
        prefix: (SignedEntry, Payload),
        tail: (SignedEntry, Payload),
    }

    fn delayed_blobs(
        log: &AgentLog<'_, StructuralJudge>,
        agent: AgentId,
        old: &NodeKey,
        holder: &NodeKey,
    ) -> Result<IncompleteLog, Failure> {
        let source = MemoryStore::new();
        let open = EpochOpen {
            agent_id: Some(agent),
            reason: Reason::Genesis,
            prior_epoch: None,
            votes: vec![],
            store_format: 1,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: vec![],
        };
        let genesis = source.write(|txn| log.genesis(txn, old, open.clone(), 1))?;
        let replica = source.backup();
        let dir = ConversationKey::Conversation { id: "chat".into() }.dir_name();
        let path = format!("conversations/{dir}/messages.jsonl");
        let prefix = Payload::FileAppend {
            path: path.clone(),
            offset: 0,
            bytes: b"{\"type\":\"message\",\"id\":\"shared\"}\n".to_vec(),
        };
        let tail = Payload::FileDelete { path };
        // The reported head is already present. The missing tail payload precedes it.
        let marker = Payload::Unknown {
            kind: 0x8000,
            bytes: vec![0],
        };
        let (fork, stranded, head) = source.write(|txn| {
            let fork = log.append(txn, old, &prefix, 2)?;
            let stranded = log.append(txn, old, &tail, 3)?;
            let head = log.append(txn, old, &marker, 4)?;
            Ok::<_, LogError>((fork, stranded, head))
        })?;
        let report = FencedReport {
            log_id: log.log_id(),
            epoch: genesis.header().epoch,
            head: position(&head),
        };
        let takeover = EpochOpen {
            agent_id: None,
            reason: Reason::Failover,
            prior_epoch: Some(report.epoch),
            ..open
        };
        replica.write(|txn| {
            log.receive(txn, &fork, &Incoming::ByHash)?;
            log.claim(txn, holder, &takeover, position(&fork), 5)?;
            log.receive(txn, &stranded, &Incoming::ByHash)?;
            log.receive(txn, &head, &Incoming::Inline(marker.encode()))?;
            log.evaluate(txn)
        })?;
        Ok(IncompleteLog {
            source,
            replica,
            report,
            prefix: (fork, prefix),
            tail: (stranded, tail),
        })
    }

    #[test]
    fn missing_tail_and_prefix_blobs_delay_one_complete_recording() -> Result<(), Failure> {
        let agent = AgentId::new("agent-fenced");
        let log = AgentLog::for_agent(&agent, &StructuralJudge);
        let old = NodeKey::from_seed(&[1; 32]);
        let holder = NodeKey::from_seed(&[2; 32]);
        let IncompleteLog {
            replica,
            report,
            prefix,
            tail,
            ..
        } = delayed_blobs(&log, agent, &old, &holder)?;
        let mut pending = PendingFences::default();
        let record = |queue: &mut PendingFences, sender| {
            queue.record(&replica, &log, &holder, sender, report, 6)
        };
        assert!(record(&mut pending, holder.node_id())?.is_empty());
        assert!(
            pending.0.is_empty(),
            "an unrelated peer cannot authorize a retry"
        );
        let mut wrong = report;
        wrong.head.seq += 1;
        assert!(
            pending
                .record(&replica, &log, &holder, old.node_id(), wrong, 6)?
                .is_empty()
        );
        assert!(
            pending.0.is_empty(),
            "a mismatched head is not a late entry"
        );
        assert!(record(&mut pending, old.node_id())?.is_empty());
        assert!(pending.ready_in(&replica).is_empty());

        let attach = |(entry, value): &(SignedEntry, Payload)| {
            replica.write(|txn| {
                let row = txn.entry(&entry.hash())?.expect("stored header");
                blob::attach(&log, txn, &row, value.encode())
            })
        };
        attach(&tail)?;
        assert_eq!(pending.ready_in(&replica), [report]);
        assert!(record(&mut pending, old.node_id())?.is_empty());
        let rows = replica.read(|txn| txn.divergences(&report.log_id))?;
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].recorded_entry, None);
        assert!(pending.ready_in(&replica).is_empty());

        attach(&prefix)?;
        assert!(
            PendingFences::default().ready_in(&replica).is_empty(),
            "no report after restart"
        );
        assert_eq!(pending.ready_in(&replica), [report]);
        let entries = record(&mut pending, old.node_id())?;
        assert_eq!(entries.len(), 1);
        assert!(record(&mut pending, old.node_id())?.is_empty());
        assert!(pending.ready_in(&replica).is_empty());
        let line = replica.read(|txn| log.canonical_line(txn))?;
        assert_eq!(
            line.iter()
                .filter(|entry| entry.kind == kind::DIVERGENCE)
                .count(),
            1
        );
        let bytes = replica
            .read(|txn| txn.blob(&entries[0].header().payload_hash))?
            .expect("signed payload");
        let Payload::Divergence(saved) =
            Payload::decode(kind::DIVERGENCE, &bytes).expect("projection")
        else {
            panic!("expected divergence");
        };
        assert_eq!(saved.tail_head, report.head);
        assert_eq!(saved.conversations.len(), 1);
        assert_eq!(saved.conversations[0].conversation_id.as_str(), "chat");
        assert_eq!(
            saved.conversations[0].last_common_message_id.as_deref(),
            Some("shared")
        );
        Ok(())
    }

    #[test]
    fn later_reports_record_the_grown_tail_and_equal_height_sibling_once() -> Result<(), Failure> {
        let agent = AgentId::new("agent-grown-tail");
        let log = AgentLog::for_agent(&agent, &StructuralJudge);
        let old = NodeKey::from_seed(&[1; 32]);
        let holder = NodeKey::from_seed(&[2; 32]);
        let fixture = delayed_blobs(&log, agent, &old, &holder)?;
        let replica = &fixture.replica;
        for (entry, value) in [&fixture.prefix, &fixture.tail] {
            replica.write(|txn| log.receive(txn, entry, &Incoming::Inline(value.encode())))?;
        }
        let record = |queue: &mut PendingFences, sender, report| {
            queue.record(replica, &log, &holder, sender, report, 9)
        };
        let mut pending = PendingFences::default();
        let first = record(&mut pending, old.node_id(), fixture.report)?;
        assert_eq!(first.len(), 1);
        // A new holder can have the recording's signed header before its
        // payload. The index alone can neither suppress nor authorize a write.
        let previous = first[0].hash();
        replica.write(|txn| txn.set_payload_state(&previous, PayloadState::Missing))?;
        assert!(record(&mut pending, old.node_id(), fixture.report)?.is_empty());
        assert!(pending.ready_in(replica).is_empty());
        replica.write(|txn| txn.set_payload_state(&previous, PayloadState::Stored))?;
        assert_eq!(pending.ready_in(replica), [fixture.report]);
        assert!(record(&mut pending, old.node_id(), fixture.report)?.is_empty());

        // The siblings differ only in their signed timestamps. They leave the
        // same conversation projection, so equality must include the head hash.
        let marker = Payload::Unknown {
            kind: 0x8001,
            bytes: vec![1],
        };
        let sibling = fixture.source.backup();
        let mut heads = [
            fixture
                .source
                .write(|txn| log.append(txn, &old, &marker, 7))?,
            sibling.write(|txn| log.append(txn, &old, &marker, 8))?,
        ];
        heads.sort_by_key(SignedEntry::hash);
        let mut expected = vec![fixture.report.head];
        for head in heads.iter().rev() {
            replica.write(|txn| {
                log.receive(txn, head, &Incoming::Inline(marker.encode()))?;
                log.evaluate(txn)
            })?;
            let report = FencedReport {
                head: position(head),
                ..fixture.report
            };
            assert!(record(&mut pending, holder.node_id(), report)?.is_empty());
            assert!(pending.0.is_empty());
            assert_eq!(record(&mut pending, old.node_id(), report)?.len(), 1);
            assert!(record(&mut pending, old.node_id(), report)?.is_empty());
            expected.push(report.head);
        }
        assert!(record(&mut pending, old.node_id(), fixture.report)?.is_empty());
        let analysis = replica.read(|txn| log.analyze(txn))?;
        let [divergence] = analysis.divergences.as_slice() else {
            panic!("one fork");
        };
        assert_eq!(divergence.tail.len(), 4, "both siblings retained");
        let row = replica
            .read(|txn| txn.divergence(&divergence.inputs.id()))?
            .expect("row");
        assert_eq!(row.tail_head_seq, heads[0].header().seq);
        assert_eq!(row.recorded_entry, divergence.recorded_entry);
        let mut history = Vec::new();
        for entry in analysis.line.iter().filter(|e| e.kind == kind::DIVERGENCE) {
            let value = replica.read(|txn| super::super::fenced_projection::payload(txn, entry))?;
            let Some(Payload::Divergence(saved)) = value else {
                panic!("signed divergence");
            };
            assert_eq!(saved.divergence_id, divergence.inputs.id());
            history.push(saved.tail_head);
        }
        assert_eq!(history, expected);
        Ok(())
    }
}
