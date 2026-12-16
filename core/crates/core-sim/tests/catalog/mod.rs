//! Catalog evidence derived from canonical log entries, including after failover.

use core_sim::Sim;
use core_store::Store;

use super::helpers::{LiveCopies, divergent_turns, failover_trio, replica};
use super::{AGENT, CONV, MIN};

pub(super) async fn divergent_writes(sim: Sim) {
    let holder = divergent_turns(&sim).await;
    // Both sides detect the divergence from their own computation before the holder's
    // divergence entry is required: every node computes the same catalog node id and inputs.
    sim.advance(3_000).await;
    let computed: Vec<_> = (1..=3)
        .map(|n| {
            let analysis = sim.analysis(n, AGENT);
            assert_eq!(analysis.divergences.len(), 1, "node {n} detected it");
            let inputs = analysis.divergences[0].inputs.clone();
            let node_id = inputs.catalog_node_id(&core_proto::ConversationId::new(CONV));
            (inputs, node_id)
        })
        .collect();
    assert!(computed.windows(2).all(|w| w[0] == w[1]), "D5");
    sim.quiesce().await;
    let recorded = replica(&sim, holder).divergence_payloads();
    assert_eq!(recorded.len(), 1);
    assert_eq!(recorded[0].conversations.len(), 1);
    assert_eq!(recorded[0].conversations[0].catalog_node_id, computed[0].1);
    // The losing tail is kept on every node, never discarded.
    for node in 1..=3 {
        let analysis = sim.analysis(node, AGENT);
        assert_eq!(analysis.divergences[0].tail.len(), 2 * 2);
        for hash in &analysis.divergences[0].tail {
            let stored = sim.with_store(node, |s| s.read(|t| t.entry(hash)).expect("read"));
            assert!(stored.is_some());
        }
    }
}

pub(super) async fn recording_survives_failover(sim: Sim) {
    let holder = divergent_turns(&sim).await;
    sim.quiesce().await;
    let analysis = sim.analysis(holder, AGENT);
    assert_eq!(analysis.divergences.len(), 1);
    let id = analysis.divergences[0].inputs.id();
    let entry = analysis.divergences[0]
        .recorded_entry
        .expect("the holder recorded the divergence");
    // Every replica reports the holder's recording entry, in its analysis and its record.
    let check = |phase: &str| {
        for node in 1..=3 {
            let analysis = sim.analysis(node, AGENT);
            let divergence = analysis
                .divergences
                .iter()
                .find(|d| d.inputs.id() == id)
                .expect("the divergence");
            assert_eq!(
                divergence.recorded_entry,
                Some(entry),
                "{phase}: node {node}"
            );
            let record = sim
                .with_store(node, |s| s.read(|t| t.divergence(&id)).expect("read"))
                .expect("a divergence record");
            assert_eq!(record.recorded_entry, Some(entry), "{phase}: node {node}");
            let entries = replica(&sim, node)
                .divergence_payloads()
                .iter()
                .filter(|p| p.divergence_id == id)
                .count();
            assert_eq!(entries, 1, "{phase}: node {node} recorded it once");
        }
    };
    check("before failover");
    // The recording holder fails; the next holder must not record the divergence again.
    sim.crash(holder);
    sim.advance(3 * MIN).await;
    let next = sim
        .holders(AGENT)
        .into_iter()
        .find(|n| *n != holder)
        .expect("a second failover holder");
    sim.turn(next, AGENT, CONV, 1)
        .expect("turn by the next holder");
    sim.restart(holder);
    sim.quiesce().await;
    assert_eq!(sim.holders(AGENT), vec![next]);
    check("after failover");
}

pub(super) async fn placement_copy(sim: Sim) {
    failover_trio(&sim);
    sim.quiesce().await;
    let all = LiveCopies {
        sim: &sim,
        nodes: &[1, 2, 3],
    };
    let genesis = all.check(sim.id(1));
    sim.move_agent(1, AGENT, 2).expect("move");
    sim.advance(10_000).await;
    sim.quiesce().await;
    let moved = all.check(sim.id(2));
    assert!(
        moved.verify(AGENT) > genesis.verify(AGENT),
        "a move raises the epoch"
    );
    sim.crash(2);
    sim.advance(3 * MIN).await;
    let holder = sim.holders(AGENT)[0];
    assert_ne!(holder, 2);
    sim.quiesce().await;
    let survivors = LiveCopies {
        sim: &sim,
        nodes: &[1, 3],
    };
    let failover = survivors.check(sim.id(holder));
    // The reader's max rule: the failover copy beats the stale copy a lagging reader holds.
    assert!(failover.verify(AGENT) > moved.verify(AGENT));
}
