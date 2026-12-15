//! C1 §9.3 simulator scenarios, plus payload recovery by hash (log-v1 §9.8)
//! and catalog placement copies (catalog-v1 §3.4). Test names and seeds live here.
//! Each step checks safety. After the network settles, each call to `quiesce`
//! checks the convergence invariants per component.

use core_log::Reason;
use core_log::prune::FeedRetention;
use core_membership::Preset;
use core_placement::feed::ResyncReason;
use core_proto::Epoch;
use core_sim::model::{LOG_ALPN, PLACE_ALPN, REDIAL_MS};
use core_sim::{MovePoint, Policy, Refusal, Sim};
use core_store::{PayloadState, PlacementState, Store};

mod catalog;
mod handoff;
mod helpers;

use helpers::{
    Client, Cluster, desktop_caps, exchange, failover_trio, fast, manual_pair, members, replica,
};

const AGENT: &str = "agent-alpha";
const CONV: &str = "conv-1";
const MIN: u64 = 60_000;
const HOUR: u64 = 60 * MIN;

#[test]
fn s01_join_and_replicate() {
    Cluster::DESKTOP_PAIR.run(1, |sim| async move {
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
fn background_phones_keep_live_sessions_and_membership_then_redial_on_resume() {
    Cluster::PHONE_PAIR.run(1201, |sim| async move {
        manual_pair(&sim);
        sim.advance(2 * REDIAL_MS).await;
        assert_eq!(sim.entry_count(2, AGENT), 1);

        // Either peer can dial. Put both in the background before breaking their link.
        sim.set_foreground(1, false);
        sim.set_foreground(2, false);
        sim.turn(1, AGENT, CONV, 1).expect("live turn");
        sim.advance(REDIAL_MS / 2).await;
        let live = replica(&sim, 2).line_hashes();
        assert!(live.len() > 1);
        assert_eq!(live, replica(&sim, 1).line_hashes());

        sim.sever(1, 2);
        sim.advance(REDIAL_MS / 2).await;
        let previous = sim.view(2);
        sim.policy(1, &fast()).expect("membership update");
        sim.turn(1, AGENT, CONV, 1).expect("offline turn");
        sim.advance(3 * REDIAL_MS).await;
        assert_ne!(previous, sim.view(2));
        assert_eq!(sim.view(1), sim.view(2));
        assert_ne!(live, replica(&sim, 1).line_hashes());
        assert_eq!(
            live,
            replica(&sim, 2).line_hashes(),
            "phone redial is deferred"
        );

        sim.set_foreground(2, true);
        sim.advance(REDIAL_MS / 2).await;
        assert_eq!(
            replica(&sim, 2).line_hashes(),
            replica(&sim, 1).line_hashes()
        );
    });
}

#[test]
fn background_desktop_redials_a_background_phone_at_normal_cadence() {
    Cluster::DESKTOP_AND_PHONE.run(1202, |sim| async move {
        manual_pair(&sim);
        sim.advance(2 * REDIAL_MS).await;
        assert_eq!(sim.entry_count(2, AGENT), 1);
        sim.set_foreground(1, false);
        sim.set_foreground(2, false);
        sim.sever(1, 2);
        sim.advance(REDIAL_MS / 2).await;
        sim.turn(1, AGENT, CONV, 1).expect("offline turn");
        sim.advance(2 * REDIAL_MS).await;
        assert!(sim.entry_count(2, AGENT) > 1);
        assert_eq!(
            replica(&sim, 2).line_hashes(),
            replica(&sim, 1).line_hashes()
        );
    });
}

#[test]
fn s02_catch_up_after_a_day() {
    Cluster::DESKTOP_PAIR.run(2, |sim| async move {
        manual_pair(&sim);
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
            replica(&sim, 2).line_hashes(),
            replica(&sim, 1).line_hashes(),
            "no gap, no duplicate"
        );
        assert!(sim.rejected(2).is_empty());
    });
}

#[test]
fn s03_kill_holder_mid_turn() {
    Cluster::DESKTOP_TRIO.run(3, |sim| async move {
        failover_trio(&sim);
        sim.turn(1, AGENT, CONV, 4).expect("turn");
        sim.tool_call(1, AGENT, CONV, "tool-1", false)
            .expect("tool call");
        sim.advance(3_000).await;
        let acked = replica(&sim, 1).line_hashes();
        sim.crash(1);
        sim.advance(3 * MIN).await;
        let holders = sim.holders(AGENT);
        assert_eq!(holders.len(), 1, "one holder after failover: {holders:?}");
        let holder = holders[0];
        assert_ne!(holder, 1);
        // L7: every entry the old holder had acked is on every replica's canonical line.
        for node in [2, 3] {
            let line = replica(&sim, node).line_hashes();
            assert_eq!(&line[..acked.len()], &acked[..]);
        }
        // D2: the failover epoch_open lists the tool call that started and never finished.
        let failovers = replica(&sim, holder).opens(Reason::Failover);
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
fn s04_move_clean() {
    Cluster::DESKTOP_PAIR.run(4, handoff::clean);
}

#[test]
fn competing_handoffs_leave_one_writer_and_each_turn_once() {
    Cluster::DESKTOP_TRIO.run(401, handoff::competing);
}

#[test]
fn s05_move_crash_matrix() {
    for (i, point) in MovePoint::ALL.into_iter().enumerate() {
        Cluster::DESKTOP_PAIR.run(50 + i as u64, |sim| handoff::crash_at(sim, point));
    }
}

#[test]
fn s06_move_verify_mismatch() {
    Cluster::DESKTOP_PAIR.run(6, handoff::verification_mismatch);
}

#[test]
fn s07_partition_both_run_unequal_n() {
    Cluster::DESKTOP_PAIR.run(7, |sim| async move {
        members(&sim, &[2], &fast());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.turn(1, AGENT, CONV, 2).expect("turn");
        sim.advance(2_000).await;
        sim.partition(&[&[1], &[2]]);
        sim.turn(1, AGENT, CONV, 3)
            .expect("the old holder keeps going");
        sim.advance(3 * MIN).await;
        // P1: both pass the gate, at different epochs, only while partitioned.
        assert_eq!(sim.holders(AGENT), vec![1, 2]);
        sim.turn(2, AGENT, CONV, 2).expect("turn by failover");
        sim.turn(1, AGENT, CONV, 1).expect("turn in the old epoch");
        sim.heal();
        sim.quiesce().await;
        assert_eq!(sim.holders(AGENT), vec![2]);
        // D1: both continuations exist: the canonical one, and node 1's tail as a divergence.
        for node in [1, 2] {
            let analysis = sim.analysis(node, AGENT);
            assert_eq!(analysis.divergences.len(), 1);
            assert_eq!(analysis.divergences[0].tail.len(), 3 * 2 + 2);
        }
        assert_eq!(replica(&sim, 1).divergence_payloads().len(), 1);
    });
}

#[test]
fn s07_partition_both_run_equal_n() {
    Cluster::DESKTOP_TRIO.run(71, |sim| async move {
        members(&sim, &[2, 3], &fast());
        sim.advance(2_000).await;
        sim.create_agent(3, AGENT).expect("genesis");
        sim.turn(3, AGENT, CONV, 2).expect("turn");
        sim.advance(2_000).await;
        sim.crash(3);
        sim.partition(&[&[1], &[2]]);
        sim.advance(3 * MIN).await;
        assert_eq!(sim.holders(AGENT), vec![1, 2]);
        sim.turn(1, AGENT, CONV, 2).expect("turn");
        sim.turn(2, AGENT, CONV, 2).expect("turn");
        sim.heal();
        sim.quiesce().await;
        // P6: equal n resolves to the higher claimant id on every node.
        let winner = if sim.id(1) > sim.id(2) { 1 } else { 2 };
        assert_eq!(sim.holders(AGENT), vec![winner]);
        for node in [1, 2] {
            assert_eq!(
                replica(&sim, node).canonical_epoch(),
                Some(Epoch {
                    n: 2,
                    claimant: sim.id(winner)
                })
            );
            let analysis = sim.analysis(node, AGENT);
            assert_eq!(analysis.divergences.len(), 1);
            let inputs = &analysis.divergences[0].inputs;
            assert_eq!(inputs.stranded_epoch.n, inputs.winning_epoch.n);
        }
    });
}

#[test]
fn s08_simultaneous_claims() {
    Cluster::FOUR_DESKTOPS.run(8, |sim| async move {
        members(&sim, &[2, 3, 4], &Policy::auto(MIN, 0));
        sim.advance(2_000).await;
        sim.create_agent(4, AGENT).expect("genesis");
        sim.turn(4, AGENT, CONV, 2).expect("turn");
        sim.advance(2_000).await;
        sim.crash(4);
        sim.advance(3 * MIN).await;
        sim.quiesce().await;
        // P6: three claims at one n; the highest claimant id wins everywhere.
        let winner = [1, 2, 3]
            .into_iter()
            .max_by_key(|n| sim.id(*n))
            .expect("a winner");
        assert_eq!(sim.holders(AGENT), vec![winner]);
        let claimed: usize = [1, 2, 3]
            .iter()
            .map(|n| replica(&sim, *n).opens(Reason::Failover).len())
            .max()
            .unwrap_or(0);
        assert_eq!(claimed, 3, "every candidate claimed at once");
        for node in [1, 2, 3] {
            assert_eq!(sim.analysis(node, AGENT).divergences.len(), 2);
        }
    });
}

#[test]
fn s09_quorum_3_voters() {
    Cluster::THREE_VOTERS.run(9, |sim| async move {
        for n in [2, 3, 4] {
            sim.add(1, n, Preset::AlwaysOnLinux.capabilities())
                .expect("add");
        }
        sim.policy(
            1,
            &Policy {
                quorum: Some((vec![2, 3, 4], Some(2))),
                self_fence_ms: Some(30_000),
                ..fast()
            },
        )
        .expect("policy");
        sim.create_agent(1, AGENT).expect("genesis");
        sim.turn(1, AGENT, CONV, 2).expect("turn");
        sim.advance(2_000).await;
        // The holder is isolated with one voter.
        sim.partition(&[&[1, 2], &[3, 4]]);
        sim.advance(40_000).await;
        assert_eq!(
            sim.turn(1, AGENT, CONV, 1),
            Err(Refusal::SelfFenced),
            "the isolated holder self-fences"
        );
        sim.advance(3 * MIN).await;
        let majority: Vec<u8> = sim
            .holders(AGENT)
            .into_iter()
            .filter(|n| [3, 4].contains(n))
            .collect();
        assert_eq!(majority.len(), 1, "the majority side failed over");
        let holder = majority[0];
        sim.heal();
        sim.quiesce().await;
        assert_eq!(sim.holders(AGENT), vec![holder]);
        // P7: one certified failover claim.
        let certified: Vec<_> = replica(&sim, holder)
            .opens(Reason::Failover)
            .into_iter()
            .filter(|o| o.votes.len() >= 2)
            .collect();
        assert_eq!(certified.len(), 1);
    });
}

#[test]
fn s10_revoke_stolen_holder() {
    Cluster::DESKTOP_TRIO.run(10, |sim| async move {
        failover_trio(&sim);
        sim.turn(1, AGENT, CONV, 2).expect("turn");
        sim.advance(2_000).await;
        sim.move_agent(1, AGENT, 2).expect("move");
        sim.advance(10_000).await;
        assert_eq!(sim.holders(AGENT), vec![2]);
        sim.turn(2, AGENT, CONV, 2).expect("turn at the new holder");
        sim.advance(2_000).await;
        let e2 = replica(&sim, 1).canonical_epoch().expect("epoch");
        sim.partition(&[&[1, 3], &[2]]);
        sim.revoke(1, 2).expect("revoke");
        sim.advance(2_000).await;
        // P8: the revoked claimant's tip loses validity; the canonical segment falls back to the
        // highest valid one below it. A higher n exists but is invalid, so nobody holds the agent
        // (superseded_unknown, C1 §5.3) and no automatic failover fires: an admin takes over.
        for node in [1, 3] {
            let record = sim.record(node, AGENT).expect("record");
            assert_eq!(record.epoch.n, 1);
            assert_eq!(record.max_n_seen, e2.n);
            assert_eq!(record.state, PlacementState::SupersededUnknown);
        }
        sim.turn(2, AGENT, CONV, 3)
            .expect("the stolen holder does not know yet");
        sim.advance(3 * MIN).await;
        assert!(sim.holders(AGENT).iter().all(|n| *n == 2));
        sim.claim(3, AGENT, Reason::Takeover).expect("takeover");
        sim.advance(5_000).await;
        let holders: Vec<u8> = sim.holders(AGENT).into_iter().filter(|n| *n != 2).collect();
        assert_eq!(holders.len(), 1);
        let holder = holders[0];
        assert_eq!(
            replica(&sim, holder).canonical_epoch().map(|e| e.n),
            Some(3)
        );
        let recorded = replica(&sim, holder).divergence_payloads();
        assert!(recorded.iter().any(|d| d.from_revoked));
        sim.heal();
        sim.advance(10_000).await;
        assert!(
            !sim.admitted(2, 1, LOG_ALPN).await,
            "M8: refused after the revoke"
        );
        assert!(sim.holders(AGENT).iter().all(|n| *n != 2));
        sim.quiesce().await;
    });
}

#[test]
fn s11_restore_from_backup() {
    Cluster::DESKTOP_PAIR.run(11, |sim| async move {
        manual_pair(&sim);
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
        let ids = replica(&sim, 1).equivocation_ids();
        assert_eq!(ids.len(), 1);
        assert_eq!(ids, replica(&sim, 2).equivocation_ids());
        assert_eq!(sim.holders(AGENT), vec![1]);
        sim.turn(1, AGENT, CONV, 1)
            .expect("the holder keeps writing");
        sim.quiesce().await;
    });
}

#[test]
fn s12_phone_only_candidate() {
    // P9: a phone is never an automatic candidate unless allowed.
    Cluster::DESKTOP_AND_PHONE.run(12, |sim| async move {
        members(&sim, &[2], &fast());
        sim.create_agent(1, AGENT).expect("genesis");
        sim.advance(2_000).await;
        sim.crash(1);
        sim.advance(10 * MIN).await;
        let record = sim.record(2, AGENT).expect("record");
        assert_eq!(record.epoch.n, 1);
        assert_eq!(record.holder(), Some(sim.id(1)));
        assert!(replica(&sim, 2).opens(Reason::Failover).is_empty());
    });
    // ... and never in manual mode.
    Cluster::DESKTOP_PAIR.run(121, |sim| async move {
        manual_pair(&sim);
        sim.advance(2_000).await;
        sim.crash(1);
        sim.advance(10 * MIN).await;
        assert_eq!(sim.record(2, AGENT).expect("record").epoch.n, 1);
    });
    // With allow_phone_auto the phone fails over.
    Cluster::DESKTOP_AND_PHONE.run(122, |sim| async move {
        members(
            &sim,
            &[2],
            &Policy {
                allow_phone_auto: true,
                ..fast()
            },
        );
        sim.create_agent(1, AGENT).expect("genesis");
        sim.advance(2_000).await;
        sim.crash(1);
        sim.advance(3 * MIN).await;
        assert_eq!(sim.holders(AGENT), vec![2]);
    });
}

#[test]
fn s13_feed_continuity() {
    Cluster::DESKTOP_TRIO.run(13, |sim| async move {
        failover_trio(&sim);
        sim.turn(1, AGENT, CONV, 3).expect("turn");
        sim.advance(2_000).await;
        let mut client = Client::default();
        let b = replica(&sim, 2);
        let c = replica(&sim, 3);
        client.read(&c);
        // A move A to B: no resync.
        sim.move_agent(1, AGENT, 2).expect("move");
        sim.advance(10_000).await;
        sim.turn(2, AGENT, CONV, 3).expect("turn at B");
        sim.advance(2_000).await;
        client.read(&c);
        assert!(client.resyncs.is_empty(), "a move never resyncs");
        // A failover B to A: one epoch_changed resync.
        sim.crash(2);
        sim.advance(3 * MIN).await;
        assert_eq!(sim.holders(AGENT), vec![1]);
        sim.turn(1, AGENT, CONV, 3).expect("turn after failover");
        sim.advance(2_000).await;
        client.read(&c);
        assert_eq!(client.resyncs, vec![ResyncReason::EpochChanged]);
        // B comes back, catches up, then lags behind while the client switches C to B.
        sim.restart(2);
        sim.advance(15_000).await;
        sim.partition(&[&[1, 3], &[2]]);
        sim.turn(1, AGENT, CONV, 2).expect("turn");
        sim.advance(2_000).await;
        client.read(&c);
        client.read(&b);
        assert_eq!(client.lagging, 1, "the lagging replica answers lagging");
        sim.heal();
        sim.quiesce().await;
        client.read(&b);
        assert_eq!(client.resyncs, vec![ResyncReason::EpochChanged]);
        assert_eq!(client.seen.last().copied(), Some(3 + 3 + 3 + 2));
    });
}

#[test]
fn s14_backpressure() {
    Cluster::DESKTOP_AND_PHONE.run(14, |sim| async move {
        manual_pair(&sim);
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
            replica(&sim, 2).line_hashes(),
            replica(&sim, 1).line_hashes(),
            "L5: no gap, no duplicate"
        );
        assert!(sim.rejected(2).is_empty());
    });
}

#[test]
fn s15_compaction() {
    Cluster::DESKTOP_TRIO.run(15, |sim| async move {
        manual_pair(&sim);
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
    Cluster::DESKTOP_TRIO.run(16, |sim| async move {
        failover_trio(&sim);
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
fn s17_subagent_moves_with_dispatcher() {
    Cluster::DESKTOP_TRIO.run(17, |sim| async move {
        failover_trio(&sim);
        // The dispatcher runs a subagent: its conversation is written to the dispatcher's log.
        sim.turn(1, AGENT, "sub-conv-1", 2).expect("subagent turn");
        sim.advance(2_000).await;
        sim.move_agent(1, AGENT, 2).expect("move");
        sim.advance(10_000).await;
        sim.turn(2, AGENT, "sub-conv-1", 2)
            .expect("the subagent runs on the new holder");
        assert_eq!(
            sim.turn(1, AGENT, "sub-conv-1", 1),
            Err(Refusal::Gate("not_holder"))
        );
        sim.advance(2_000).await;
        sim.crash(2);
        sim.advance(3 * MIN).await;
        let holder = sim.holders(AGENT)[0];
        sim.turn(holder, AGENT, "sub-conv-1", 2)
            .expect("and on the failover holder");
        sim.restart(2);
        sim.quiesce().await;
        // D6: one log per node, the dispatcher's; the subagent's file has every line in order.
        for node in 1..=3 {
            let logs = sim.with_store(node, |s| s.read(|t| t.logs()).expect("logs"));
            assert_eq!(logs, vec![Sim::log_id(AGENT)]);
            let file = sim
                .materialize(node, AGENT)
                .file("conversations/sub-conv-1/messages.jsonl")
                .map(<[u8]>::to_vec)
                .expect("the subagent's conversation");
            let text = String::from_utf8(file).expect("utf-8");
            assert_eq!(text.lines().count(), 6);
        }
    });
}

#[test]
fn s18_divergence_both_sides_write_catalog() {
    Cluster::DESKTOP_TRIO.run(18, catalog::divergent_writes);
}

#[test]
fn s18_recorded_divergence_survives_failover() {
    Cluster::DESKTOP_TRIO.run(181, catalog::recording_survives_failover);
}

#[test]
fn s20_placement_copy_follows_the_log() {
    Cluster::DESKTOP_TRIO.run(19, catalog::placement_copy);
}

#[test]
fn the_same_seed_and_steps_give_the_same_run() {
    let digest = || {
        let out = std::rc::Rc::new(std::cell::RefCell::new(Vec::new()));
        let sink = std::rc::Rc::clone(&out);
        Cluster::DESKTOP_TRIO.run(99, |sim| async move {
            failover_trio(&sim);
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

/// log-v1 §9.8: a payload too large to travel inline reaches the replica by hash. The replica
/// stores the entry with its payload missing (its `complete_seq` stops before it); bytes that do
/// not hash to the entry are refused and leave it missing; the holder's bytes are attached, after
/// which the replica's `complete_seq` passes the entry and its line folds like the holder's.
#[test]
fn s19_payload_by_hash() {
    use core_log::blob::{FetchError, Step, attach, lookup};
    use core_log::{AgentLog, StructuralJudge};

    Cluster::DESKTOP_PAIR.run(19, |sim| async move {
        members(&sim, &[2], &Policy::default());
        sim.create_agent(1, AGENT).expect("genesis");
        let big = vec![0x42_u8; core_log::MAX_INLINE_PAYLOAD + 1_024];
        let put = sim
            .file_put(1, AGENT, &[("conversations/conv-1/blobs/big.png", &big)])
            .expect("put");
        sim.quiesce().await;
        let log = Sim::log_id(AGENT);
        let missing = sim.with_store(2, |s| {
            s.read(|t| core_log::blob::missing_payloads(t, &log))
                .expect("missing")
        });
        assert_eq!(missing.len(), 1);
        let entry = missing[0].clone();
        assert_eq!(entry.entry_hash, put.hash);
        let complete = |node| {
            sim.with_store(node, |s| {
                s.read(|t| t.segments(&log))
                    .expect("segments")
                    .iter()
                    .filter_map(|seg| seg.complete_seq)
                    .max()
            })
        };
        assert_eq!(complete(2), Some(put.seq - 1));

        let bytes = sim
            .with_store(1, |s| s.read(|t| lookup(t, &entry.payload_hash)))
            .expect("lookup")
            .expect("the holder serves its payload");
        let mut forged = bytes.clone();
        forged[7] ^= 1;
        assert_eq!(exchange(&forged, &entry), Err(FetchError::HashMismatch));
        let Ok(Step::Done(verified)) = exchange(&bytes, &entry) else {
            panic!("the holder's bytes verify")
        };
        sim.with_store(2, |s| {
            s.write(|t| attach(&AgentLog::new(log, &StructuralJudge), t, &entry, verified))
                .expect("attach")
        });
        assert_eq!(complete(2), complete(1));
        assert_eq!(sim.materialize(2, AGENT), sim.materialize(1, AGENT));
        sim.check();
    });
}
