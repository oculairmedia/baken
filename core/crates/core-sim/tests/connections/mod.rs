use super::helpers::{failover_trio, fast, manual_pair, members, replica};
use super::{AGENT, CONV, HOUR, MIN};
use core_sim::model::{LOG_ALPN, PLACE_ALPN, REDIAL_MS};
use core_sim::{Policy, Sim};

pub(super) async fn join_and_replicate(sim: Sim) {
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
}

pub(super) async fn background_phones_keep_live_sessions_and_membership_then_redial_on_resume(
    sim: Sim,
) {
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
}

pub(super) async fn background_desktop_redials_a_background_phone_at_normal_cadence(sim: Sim) {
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
}

pub(super) async fn catch_up_after_a_day(sim: Sim) {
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
}

pub(super) async fn idle(sim: Sim) {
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
}
