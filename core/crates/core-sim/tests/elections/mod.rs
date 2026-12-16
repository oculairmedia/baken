use super::helpers::{failover_trio, fast, members, replica};
use super::{AGENT, CONV, MIN};
use core_log::Reason;
use core_membership::Preset;
use core_proto::Epoch;
use core_sim::{Policy, Refusal, Sim};

pub(super) async fn kill_holder_mid_turn(sim: Sim) {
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
}

pub(super) async fn partition_both_run_unequal_n(sim: Sim) {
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
}

pub(super) async fn partition_both_run_equal_n(sim: Sim) {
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
}

pub(super) async fn simultaneous_claims(sim: Sim) {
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
}

pub(super) async fn quorum_3_voters(sim: Sim) {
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
}
