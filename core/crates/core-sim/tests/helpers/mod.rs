//! Shared cluster setup and per-replica observations for the simulator scenarios.

use std::collections::BTreeSet;

use core_catalog::model::PlacementCopy;
use core_log::blob::{Assembly, BlobMessage, FetchError, Step, chunks};
use core_log::payload::kind;
use core_log::{Analysis, Payload, Reason};
use core_membership::{CapSet, Preset};
use core_placement::feed::{
    CursorVerdict, FeedCursor, JournalView, ResyncReason, classify, continuity_epoch, cursor_line,
    feed_epoch,
};
use core_proto::{Epoch, NodeId};
use core_sim::{NodeSpec, Policy, Sim};
use core_store::{DivergenceId, EntryHash, Store, StoredEntry};

use super::{AGENT, CONV, MIN};

/// The first node founds the constellation. A scenario decides which peers to admit
/// and when, independently of which machines exist at the start of the run.
pub(super) struct Cluster(&'static [NodeSpec]);

impl Cluster {
    pub(super) const DESKTOP_PAIR: Self = Self(&[NodeSpec::desktop(1), NodeSpec::desktop(2)]);
    pub(super) const DESKTOP_TRIO: Self = Self(&[
        NodeSpec::desktop(1),
        NodeSpec::desktop(2),
        NodeSpec::desktop(3),
    ]);
    pub(super) const FOUR_DESKTOPS: Self = Self(&[
        NodeSpec::desktop(1),
        NodeSpec::desktop(2),
        NodeSpec::desktop(3),
        NodeSpec::desktop(4),
    ]);
    pub(super) const PHONE_PAIR: Self = Self(&[NodeSpec::phone(1), NodeSpec::phone(2)]);
    pub(super) const DESKTOP_AND_PHONE: Self = Self(&[NodeSpec::desktop(1), NodeSpec::phone(2)]);
    pub(super) const THREE_VOTERS: Self = Self(&[
        NodeSpec::desktop(1),
        NodeSpec::always_on(2),
        NodeSpec::always_on(3),
        NodeSpec::always_on(4),
    ]);

    pub(super) fn run<F: Future<Output = ()>>(&self, seed: u64, scenario: impl FnOnce(Sim) -> F) {
        core_sim::run(seed, self.0, self.0[0].name, scenario);
    }
}

pub(super) fn desktop_caps() -> CapSet {
    Preset::DesktopNode.capabilities()
}

/// Founder 1 adds every other node as a desktop node and sets `policy`.
pub(super) fn members(sim: &Sim, others: &[u8], policy: &Policy) {
    for n in others {
        sim.add(1, *n, desktop_caps()).expect("add");
    }
    sim.policy(1, policy).expect("policy");
}

pub(super) fn manual() -> Policy {
    Policy {
        manual: true,
        ..Policy::default()
    }
}

pub(super) fn fast() -> Policy {
    Policy::auto(MIN, 10_000)
}

/// Admit node 2 without automatic failover. A third machine, if present, stays outside.
pub(super) fn manual_pair(sim: &Sim) {
    members(sim, &[2], &manual());
    sim.create_agent(1, AGENT).expect("genesis");
}

pub(super) fn failover_trio(sim: &Sim) {
    members(sim, &[2, 3], &fast());
    sim.create_agent(1, AGENT).expect("genesis");
}

/// Give each side of a partition its own turn, then reconnect them. The caller chooses
/// how long to let the two sides reconcile before making its observations.
pub(super) async fn divergent_turns(sim: &Sim) -> u8 {
    failover_trio(sim);
    sim.turn(1, AGENT, CONV, 2).expect("turn");
    sim.advance(2_000).await;
    sim.partition(&[&[1], &[2, 3]]);
    sim.turn(1, AGENT, CONV, 2).expect("old side");
    sim.advance(3 * MIN).await;
    let holder = sim
        .holders(AGENT)
        .into_iter()
        .find(|n| *n != 1)
        .expect("a failover holder");
    sim.turn(holder, AGENT, CONV, 2).expect("new side");
    sim.heal();
    holder
}

/// A live view of one node's copy of the scenario agent. Each operation reads the
/// current state, including any delivery or recovery since the preceding operation.
pub(super) struct Replica<'a> {
    sim: &'a Sim,
    node: u8,
}

pub(super) fn replica(sim: &Sim, node: u8) -> Replica<'_> {
    Replica { sim, node }
}

impl Replica<'_> {
    fn analysis(&self) -> Analysis {
        self.sim.analysis(self.node, AGENT)
    }

    pub(super) fn line_hashes(&self) -> Vec<EntryHash> {
        self.analysis().line.iter().map(|e| e.entry_hash).collect()
    }

    pub(super) fn canonical_epoch(&self) -> Option<Epoch> {
        self.sim.record(self.node, AGENT).map(|r| r.epoch)
    }

    /// The epoch whose feed this node serves (C1 §7.3).
    pub(super) fn continuity(&self) -> Epoch {
        let line = self.analysis().line;
        self.sim
            .with_store(self.node, |store| {
                store.read(|txn| continuity_epoch(&line, txn))
            })
            .expect("read")
            .expect("a continuity epoch")
    }

    pub(super) fn opens(&self, reason: Reason) -> Vec<core_log::EpochOpen> {
        let analysis = self.analysis();
        let mut out = Vec::new();
        for segment in &analysis.segments {
            let entries = self.sim.with_store(self.node, |s| {
                s.read(|t| t.segment_entries(&Sim::log_id(AGENT), &segment.epoch, 0, usize::MAX))
                    .expect("read")
            });
            for entry in entries.iter().filter(|e| e.kind == kind::EPOCH_OPEN) {
                if let Some(Payload::EpochOpen(open)) = self.sim.payload_of(self.node, entry)
                    && open.reason == reason
                {
                    out.push(open);
                }
            }
        }
        out
    }

    pub(super) fn divergence_payloads(&self) -> Vec<core_log::payload::DivergencePayload> {
        self.sim
            .canonical_payloads(self.node, AGENT)
            .into_iter()
            .filter_map(|(_, p)| match p {
                Some(Payload::Divergence(d)) => Some(*d),
                _ => None,
            })
            .collect()
    }

    pub(super) fn equivocation_ids(&self) -> BTreeSet<DivergenceId> {
        self.analysis()
            .divergences
            .iter()
            .filter(|d| d.inputs.equivocation)
            .map(|d| d.inputs.id())
            .collect()
    }

    pub(super) fn feed_positions(&self) -> Vec<(Epoch, EntryHash)> {
        self.analysis()
            .line
            .iter()
            .filter(|entry| entry.kind == kind::FEED_APPEND)
            .map(|entry| (entry.epoch, entry.entry_hash))
            .collect()
    }

    fn conversation_feed(&self) -> Vec<(u64, EntryHash)> {
        self.analysis()
            .line
            .iter()
            .filter(|e| e.kind == kind::FEED_APPEND)
            .filter_map(|e| match self.sim.payload_of(self.node, e) {
                Some(Payload::FeedAppend {
                    conversation_id,
                    feed_seq,
                    ..
                }) if conversation_id.as_str() == CONV => Some((feed_seq, e.entry_hash)),
                _ => None,
            })
            .collect()
    }

    /// The placement copy this holder would write from the canonical epoch's open.
    fn placement_copy(&self) -> PlacementCopy {
        let epoch = self.canonical_epoch().expect("a canonical epoch");
        let analysis = self.analysis();
        let open = analysis
            .line
            .iter()
            .find(|e| e.kind == kind::EPOCH_OPEN && e.epoch == epoch)
            .expect("the canonical epoch_open");
        PlacementCopy::of_open(open, "sim", 0).expect("an epoch_open copy")
    }
}

/// A feed v1 client following one conversation (C1 §7).
#[derive(Default)]
pub(super) struct Client {
    cursor: Option<FeedCursor>,
    pub(super) seen: Vec<u64>,
    pub(super) resyncs: Vec<ResyncReason>,
    pub(super) lagging: u32,
}

impl Client {
    pub(super) fn read(&mut self, source: &Replica<'_>) {
        let feed = source.conversation_feed();
        let epoch = source.continuity();
        let head = feed.last().map_or(0, |(s, _)| *s);
        let line_at_cursor = self.cursor.as_ref().and_then(|c| {
            feed.iter()
                .find(|(s, _)| *s == c.seq)
                .map(|(_, h)| cursor_line(h))
        });
        let journal = JournalView {
            feed_epoch: feed_epoch(&epoch),
            base_seq: 0,
            head_seq: head,
            line_at_cursor,
            is_holder: source.sim.holders(AGENT).contains(&source.node),
        };
        self.apply(&journal, &feed);
    }

    fn apply(&mut self, journal: &JournalView, feed: &[(u64, EntryHash)]) {
        let head = journal.head_seq;
        let verdict = classify(self.cursor.as_ref(), journal);
        let jump = |seq: u64| FeedCursor {
            epoch: journal.feed_epoch,
            seq,
            line: feed
                .iter()
                .find(|(s, _)| *s == seq)
                .map(|(_, h)| cursor_line(h)),
        };
        match verdict {
            CursorVerdict::Replay => {
                let from = self.cursor.as_ref().map_or(0, |c| c.seq);
                for (seq, _) in feed.iter().filter(|(s, _)| *s > from) {
                    let expected = self.seen.last().map_or(1, |s| s + 1);
                    assert_eq!(*seq, expected, "no gap, no duplicate");
                    self.seen.push(*seq);
                }
                self.cursor = Some(jump(head));
            }
            CursorVerdict::Lagging => self.lagging += 1,
            CursorVerdict::Snapshot(reason) => {
                if reason != ResyncReason::NoCursor {
                    self.resyncs.push(reason);
                }
                self.seen = feed.iter().map(|(s, _)| *s).collect();
                self.cursor = Some(jump(head));
            }
        }
    }
}

/// The live nodes of a scenario, whose placement copies are checked against the log.
pub(super) struct LiveCopies<'a> {
    pub(super) sim: &'a Sim,
    pub(super) nodes: &'a [u8],
}

impl LiveCopies<'_> {
    /// Every live node's copy verifies to its canonical epoch and names the holder of record; a
    /// copy whose signer is not the claimant never verifies.
    pub(super) fn check(&self, holder: NodeId) -> PlacementCopy {
        let copies: Vec<PlacementCopy> = self
            .nodes
            .iter()
            .map(|n| replica(self.sim, *n).placement_copy())
            .collect();
        let holder_hex = holder.to_hex();
        let other = self
            .sim
            .id(if holder == self.sim.id(1) { 2 } else { 1 })
            .to_hex();
        for (node, copy) in self.nodes.iter().zip(&copies) {
            assert_eq!(
                copy.verify(AGENT),
                replica(self.sim, *node).canonical_epoch(),
                "node {node}"
            );
            assert_eq!(copy.holder, holder_hex, "node {node}");
            let mut forged = copy.clone();
            forged.signer.clone_from(&other);
            assert_eq!(forged.verify(AGENT), None, "node {node}: forged signer");
            assert_eq!(
                copy.verify("agent-other"),
                None,
                "node {node}: another agent's log"
            );
        }
        copies[0].clone()
    }
}

pub(super) fn exchange(bytes: &[u8], entry: &StoredEntry) -> Result<Step, FetchError> {
    let mut assembly = Assembly::new(entry);
    let mut step = assembly.push(BlobMessage::Blob {
        hash: entry.payload_hash,
        len: bytes.len() as u64,
    })?;
    for chunk in chunks(bytes) {
        step = assembly.push(chunk)?;
    }
    Ok(step)
}
