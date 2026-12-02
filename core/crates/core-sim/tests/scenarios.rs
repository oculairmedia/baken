//! The C1 §9.3 simulator scenarios that need neither moves, quorum claims nor the invariant
//! checker, one test each: joining and replication, catch-up, a holder killed mid-turn, restore
//! from backup, backpressure, compaction and idle. `quiesce` lets the network settle.

use std::collections::BTreeSet;

use core_log::payload::kind;
use core_log::prune::FeedRetention;
use core_log::{Payload, Reason};
use core_membership::{CapSet, Preset};
use core_sim::model::{LOG_ALPN, PLACE_ALPN};
use core_sim::{NodeSpec, Policy, Sim, run};
use core_store::{EntryHash, PayloadState, Store};

const AGENT: &str = "agent-alpha";
const CONV: &str = "conv-1";
const MIN: u64 = 60_000;
const HOUR: u64 = 60 * MIN;

fn desktops(n: u8) -> Vec<NodeSpec> {
    (1..=n).map(NodeSpec::desktop).collect()
}

fn desktop_caps() -> CapSet {
    Preset::DesktopNode.capabilities()
}

/// Founder 1 adds every other node as a desktop node and sets `policy`.
fn members(sim: &Sim, others: &[u8], policy: &Policy) {
    for n in others {
        sim.add(1, *n, desktop_caps()).expect("add");
    }
    sim.policy(1, policy).expect("policy");
}

fn manual() -> Policy {
    Policy {
        manual: true,
        ..Policy::default()
    }
}

fn fast() -> Policy {
    Policy::auto(MIN, 10_000)
}

fn line_hashes(sim: &Sim, node: u8) -> Vec<EntryHash> {
    sim.analysis(node, AGENT)
        .line
        .iter()
        .map(|e| e.entry_hash)
        .collect()
}

fn opens(sim: &Sim, node: u8, reason: Reason) -> Vec<core_log::EpochOpen> {
    let analysis = sim.analysis(node, AGENT);
    let mut out = Vec::new();
    for segment in &analysis.segments {
        let entries = sim.with_store(node, |s| {
            s.read(|t| t.segment_entries(&Sim::log_id(AGENT), &segment.epoch, 0, usize::MAX))
                .expect("read")
        });
        for entry in entries.iter().filter(|e| e.kind == kind::EPOCH_OPEN) {
            if let Some(Payload::EpochOpen(open)) = sim.payload_of(node, entry)
                && open.reason == reason
            {
                out.push(open);
            }
        }
    }
    out
}

#[test]
fn s01_join_and_replicate() {
    run(1, &desktops(2), 1, |sim| async move {
        // Before it is added, node 2 is refused on the log and placement ALPNs (M8).
        sim.advance(2_000).await;
        assert!(!sim.admitted(2, 1, LOG_ALPN).await);
        assert!(!sim.admitted(2, 1, PLACE_ALPN).await);
        members(&sim, &[2], &Policy::default());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.turn(1, AGENT, CONV, 5).expect("turn");
        sim.advance(5_000).await;
        assert!(sim.admitted(2, 1, LOG_ALPN).await);
        assert_eq!(sim.entry_count(2, AGENT), sim.entry_count(1, AGENT));
        // The live tail.
        for _ in 0..5 {
            sim.turn(1, AGENT, CONV, 3).expect("turn");
            sim.advance(500).await;
        }
        sim.quiesce().await;
        assert_eq!(sim.entry_count(2, AGENT), 1 + 5 * 2 + 5 * 3 * 2);
        assert_eq!(sim.view(1), sim.view(2));
    });
}

#[test]
fn s02_catch_up_after_a_day() {
    run(2, &desktops(2), 1, |sim| async move {
        members(&sim, &[2], &manual());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.advance(2_000).await;
        sim.crash(2);
        // 2,000 entries over 24 virtual hours while node 2 is offline.
        for _ in 0..20 {
            sim.turn(1, AGENT, CONV, 50).expect("turn");
            sim.advance(HOUR + 12 * MIN).await;
        }
        assert_eq!(sim.entry_count(1, AGENT), 1 + 2_000);
        sim.restart(2);
        sim.quiesce().await;
        assert_eq!(
            line_hashes(&sim, 2),
            line_hashes(&sim, 1),
            "no gap, no duplicate"
        );
        assert!(sim.rejected(2).is_empty());
    });
}

#[test]
fn s03_kill_holder_mid_turn() {
    run(3, &desktops(3), 1, |sim| async move {
        members(&sim, &[2, 3], &fast());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.turn(1, AGENT, CONV, 4).expect("turn");
        sim.tool_call(1, AGENT, CONV, "tool-1", false)
            .expect("tool call");
        sim.advance(3_000).await;
        let acked = line_hashes(&sim, 1);
        sim.crash(1);
        sim.advance(3 * MIN).await;
        let holders = sim.holders(AGENT);
        assert_eq!(holders.len(), 1, "one holder after failover: {holders:?}");
        let holder = holders[0];
        assert_ne!(holder, 1);
        // L7: every entry the old holder had acked is on every replica's canonical line.
        for node in [2, 3] {
            let line = line_hashes(&sim, node);
            assert_eq!(&line[..acked.len()], &acked[..]);
        }
        // D2: the failover epoch_open lists the tool call that started and never finished.
        let failovers = opens(&sim, holder, Reason::Failover);
        assert_eq!(failovers.len(), 1);
        assert!(
            failovers[0]
                .uncertain
                .iter()
                .any(|a| a.idempotency_key == "tool-1")
        );
        sim.restart(1);
        sim.quiesce().await;
        assert_eq!(sim.holders(AGENT), vec![holder]);
    });
}

#[test]
fn s11_restore_from_backup() {
    run(11, &desktops(2), 1, |sim| async move {
        members(&sim, &[2], &manual());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.turn(1, AGENT, CONV, 25).expect("turn");
        sim.advance(2_000).await;
        let backup = sim.backup(1);
        sim.turn(1, AGENT, CONV, 25).expect("turn");
        sim.advance(3_000).await;
        assert_eq!(sim.entry_count(2, AGENT), 101);
        sim.crash(1);
        sim.restore(1, backup);
        sim.partition(&[&[1], &[2]]);
        sim.restart(1);
        sim.advance(12_000).await;
        // No peer answered the startup probe; resume_alone lets it write at its old head.
        sim.turn(1, AGENT, CONV, 5).expect("turn after the restore");
        sim.heal();
        sim.quiesce().await;
        // L9: the equivocation is recorded with one id on both nodes.
        let ids = |node: u8| -> BTreeSet<_> {
            sim.analysis(node, AGENT)
                .divergences
                .iter()
                .filter(|d| d.inputs.equivocation)
                .map(|d| d.inputs.id())
                .collect()
        };
        assert_eq!(ids(1).len(), 1);
        assert_eq!(ids(1), ids(2));
        assert_eq!(sim.holders(AGENT), vec![1]);
        sim.turn(1, AGENT, CONV, 1)
            .expect("the holder keeps writing");
        sim.quiesce().await;
    });
}

#[test]
fn s14_backpressure() {
    let specs = [NodeSpec::desktop(1), NodeSpec::phone(2)];
    run(14, &specs, 1, |sim| async move {
        members(&sim, &[2], &manual());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.advance(2_000).await;
        // A slow phone: every frame takes 3 s; the burst is larger than the unacked budget.
        sim.delay(1, 2, 3_000);
        for _ in 0..10 {
            sim.turn(1, AGENT, CONV, 100).expect("turn");
        }
        sim.advance(2 * MIN).await;
        sim.delay(1, 2, 0);
        sim.quiesce().await;
        assert_eq!(
            line_hashes(&sim, 2),
            line_hashes(&sim, 1),
            "L5: no gap, no duplicate"
        );
        assert!(sim.rejected(2).is_empty());
    });
}

#[test]
fn s15_compaction() {
    run(15, &desktops(3), 1, |sim| async move {
        members(&sim, &[2], &manual());
        sim.create_agent(1, AGENT).expect("genesis");
        for _ in 0..50 {
            sim.turn(1, AGENT, CONV, 100).expect("turn");
        }
        for round in 0..20 {
            let records: Vec<String> = (0..10)
                .map(|i| format!("{{\"agent\":\"alpha\",\"rev\":{}}}", round * 10 + i))
                .collect();
            let files: Vec<(&str, &[u8])> = records
                .iter()
                .map(|r| ("agents/agent-alpha.json", r.as_bytes()))
                .collect();
            sim.file_put(1, AGENT, &files).expect("record rewrite");
        }
        sim.checkpoint(1, AGENT).expect("checkpoint");
        sim.advance(10_000).await;
        sim.quiesce().await;
        let manifests = |sim: &Sim| -> Vec<_> {
            [1, 2]
                .iter()
                .map(|n| sim.materialize(*n, AGENT).manifest())
                .collect()
        };
        let before = manifests(&sim);
        let retention = FeedRetention {
            max_entries: 1_000,
            max_bytes: 4 * 1024 * 1024,
        };
        for node in [1, 2] {
            let pruned = sim.compact(node, AGENT, retention).expect("prune");
            assert!(pruned.len() > 4_000, "node {node} pruned {}", pruned.len());
        }
        // L11: compaction prunes only compactable payloads and keeps the materialized manifest.
        assert_eq!(manifests(&sim), before);
        for node in [1, 2] {
            for entry in sim.analysis(node, AGENT).line {
                if entry.payload_state == PayloadState::Pruned {
                    assert!(entry.is_compactable());
                }
            }
        }
        // A node joining after compaction catches up from the pruned log.
        sim.add(1, 3, desktop_caps()).expect("add");
        sim.turn(1, AGENT, CONV, 5).expect("turn after compaction");
        sim.quiesce().await;
        assert_eq!(
            sim.materialize(3, AGENT).manifest(),
            sim.materialize(1, AGENT).manifest()
        );
    });
}

#[test]
fn s16_idle() {
    run(16, &desktops(3), 1, |sim| async move {
        members(&sim, &[2, 3], &fast());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.turn(1, AGENT, CONV, 2).expect("turn");
        sim.quiesce().await;
        let counts: Vec<usize> = (1..=3).map(|n| sim.entry_count(n, AGENT)).collect();
        let frames: Vec<_> = (1..=3).map(|n| sim.frames(n)).collect();
        sim.advance(24 * HOUR).await;
        // D4: zero entries, and no frames other than pings.
        assert_eq!(
            (1..=3)
                .map(|n| sim.entry_count(n, AGENT))
                .collect::<Vec<_>>(),
            counts
        );
        for n in 1..=3 {
            let now = sim.frames(n);
            let then = frames[usize::from(n - 1)];
            assert_eq!(
                now.other, then.other,
                "node {n} sent non-ping frames while idle"
            );
            assert!(now.pings > then.pings, "the sessions stay alive with pings");
        }
        assert_eq!(sim.holders(AGENT), vec![1]);
    });
}

#[test]
fn the_same_seed_and_steps_give_the_same_run() {
    let digest = || {
        let out = std::rc::Rc::new(std::cell::RefCell::new(Vec::new()));
        let sink = std::rc::Rc::clone(&out);
        run(99, &desktops(3), 1, |sim| async move {
            members(&sim, &[2, 3], &fast());
            sim.create_agent(1, AGENT).expect("genesis");
            sim.drop_rate(20_000);
            for i in 0..6 {
                let _ = sim.turn(1, AGENT, CONV, 3);
                sim.advance(1_500 + i * 700).await;
            }
            sim.partition(&[&[1], &[2, 3]]);
            sim.advance(3 * MIN).await;
            sim.heal();
            sim.drop_rate(0);
            sim.quiesce().await;
            *sink.borrow_mut() = sim.digest();
        });
        out.take()
    };
    assert_eq!(digest(), digest());
}
