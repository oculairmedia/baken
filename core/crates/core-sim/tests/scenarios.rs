//! C1 §9.3 simulator scenarios, plus payload recovery by hash (log-v1 §9.8)
//! and catalog placement copies (catalog-v1 §3.4). Test names and seeds live here.
//! Each step checks safety. After the network settles, each call to `quiesce`
//! checks the convergence invariants per component.

use core_log::Reason;
use core_sim::{MovePoint, Policy};
use helpers::{Cluster, failover_trio, fast, manual_pair, members, replica};

mod catalog;
mod connections;
mod elections;
mod handoff;
mod helpers;
mod replication;
mod restoration;

const AGENT: &str = "agent-alpha";
const CONV: &str = "conv-1";
const MIN: u64 = 60_000;
const HOUR: u64 = 60 * MIN;

#[test]
fn s01_join_and_replicate() {
    Cluster::DESKTOP_PAIR.run(1, connections::join_and_replicate);
}

#[test]
fn background_phones_keep_live_sessions_and_membership_then_redial_on_resume() {
    Cluster::PHONE_PAIR.run(
        1201,
        connections::background_phones_keep_live_sessions_and_membership_then_redial_on_resume,
    );
}

#[test]
fn background_desktop_redials_a_background_phone_at_normal_cadence() {
    Cluster::DESKTOP_AND_PHONE.run(
        1202,
        connections::background_desktop_redials_a_background_phone_at_normal_cadence,
    );
}

#[test]
fn s02_catch_up_after_a_day() {
    Cluster::DESKTOP_PAIR.run(2, connections::catch_up_after_a_day);
}

#[test]
fn s03_kill_holder_mid_turn() {
    Cluster::DESKTOP_TRIO.run(3, elections::kill_holder_mid_turn);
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
    Cluster::DESKTOP_PAIR.run(7, elections::partition_both_run_unequal_n);
}

#[test]
fn s07_partition_both_run_equal_n() {
    Cluster::DESKTOP_TRIO.run(71, elections::partition_both_run_equal_n);
}

#[test]
fn s08_simultaneous_claims() {
    Cluster::FOUR_DESKTOPS.run(8, elections::simultaneous_claims);
}

#[test]
fn s09_quorum_3_voters() {
    Cluster::THREE_VOTERS.run(9, elections::quorum_3_voters);
}

#[test]
fn s10_revoke_stolen_holder() {
    Cluster::DESKTOP_TRIO.run(10, restoration::revoke_stolen_holder);
}

#[test]
fn s11_restore_from_backup() {
    Cluster::DESKTOP_PAIR.run(11, restoration::restore_from_backup);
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
    Cluster::DESKTOP_TRIO.run(13, replication::feed_continuity);
}

#[test]
fn s14_backpressure() {
    Cluster::DESKTOP_AND_PHONE.run(14, replication::backpressure);
}

#[test]
fn s15_compaction() {
    Cluster::DESKTOP_TRIO.run(15, replication::compaction);
}

#[test]
fn s16_idle() {
    Cluster::DESKTOP_TRIO.run(16, connections::idle);
}

#[test]
fn s17_subagent_moves_with_dispatcher() {
    Cluster::DESKTOP_TRIO.run(17, restoration::subagent_moves_with_dispatcher);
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
    Cluster::DESKTOP_PAIR.run(19, replication::payload_by_hash);
}
