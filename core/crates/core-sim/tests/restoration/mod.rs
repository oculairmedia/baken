use super::helpers::{failover_trio, manual_pair, replica};
use super::{AGENT, CONV, MIN};
use core_log::Reason;
use core_sim::model::LOG_ALPN;
use core_sim::{Refusal, Sim};
use core_store::{PlacementState, Store};

pub(super) async fn revoke_stolen_holder(sim: Sim) {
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
}

pub(super) async fn restore_from_backup(sim: Sim) {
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
}

pub(super) async fn subagent_moves_with_dispatcher(sim: Sim) {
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
}
