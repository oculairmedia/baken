//! Planned transfers, competing requests, crash recovery and failed target verification.

use std::collections::BTreeSet;

use core_log::Reason;
use core_log::payload::kind;
use core_sim::{MovePoint, MoveRefusal, Refusal, Sim};
use core_store::{EntryHash, PlacementState};

use super::helpers::{manual, manual_pair, members, replica};
use super::{AGENT, CONV, MIN};

pub(super) async fn clean(sim: Sim) {
    manual_pair(&sim);
    sim.turn(1, AGENT, CONV, 3).expect("turn");
    // A memory edit made just before the move.
    let edit: &[u8] = b"{\"memory\":\"uncommitted edit\"}";
    sim.file_put(1, AGENT, &[("agents/agent-alpha.json", edit)])
        .expect("edit");
    sim.advance(2_000).await;
    let before = replica(&sim, 1).line_hashes();
    sim.move_agent(1, AGENT, 2).expect("move");
    sim.advance(10_000).await;
    assert_eq!(sim.holders(AGENT), vec![2]);
    // The edit is in the target's store on its first turn.
    assert_eq!(
        sim.materialize(2, AGENT).file("agents/agent-alpha.json"),
        Some(edit)
    );
    sim.turn(2, AGENT, CONV, 2)
        .expect("first turn at the target");
    assert_eq!(
        sim.turn(1, AGENT, CONV, 1),
        Err(Refusal::Gate("not_holder"))
    );
    // D3: a move keeps the feed epoch.
    assert_eq!(replica(&sim, 2).continuity().n, 1);
    sim.quiesce().await;
    let line = replica(&sim, 1).line_hashes();
    assert_eq!(&line[..before.len()], &before[..]);
}

pub(super) async fn competing(sim: Sim) {
    members(&sim, &[2, 3], &manual());
    sim.create_agent(1, AGENT).expect("genesis");
    let first = sim.turn(1, AGENT, CONV, 1).expect("turn before move");
    sim.quiesce().await;
    let before = replica(&sim, 1).line_hashes();
    let original = replica(&sim, 1).canonical_epoch().expect("genesis epoch");
    let next = original.next(sim.id(2));

    // No yield between requests: the first prepare is still in flight.
    sim.move_agent(1, AGENT, 2).expect("first handoff");
    assert_eq!(sim.move_agent(1, AGENT, 3), Err(MoveRefusal::Busy));
    sim.quiesce().await;

    assert_eq!(sim.holders(AGENT), vec![2]);
    for node in [1, 3] {
        assert_eq!(
            sim.turn(node, AGENT, CONV, 1),
            Err(Refusal::Gate("not_holder"))
        );
    }
    let last = sim.turn(2, AGENT, CONV, 1).expect("turn after move");
    sim.quiesce().await;

    for node in [1, 2, 3] {
        let copy = replica(&sim, node);
        assert_eq!(copy.canonical_epoch(), Some(next));
        assert_eq!(copy.opens(Reason::Move).len(), 1);
        assert!(copy.line_hashes().starts_with(&before));
        // A one-message turn ends in a single feed append. Compare both acknowledged hashes in order.
        let feed = copy.feed_positions();
        assert_eq!(feed, [(original, first.hash), (next, last.hash)]);
    }
}

pub(super) async fn crash_at(sim: Sim, point: MovePoint) {
    manual_pair(&sim);
    let first = sim.turn(1, AGENT, CONV, 5).expect("turn");
    sim.advance(2_000).await;
    let before = replica(&sim, 1).line_hashes();
    let crashed = if point.on_source() { 1 } else { 2 };
    sim.crash_at(crashed, point);
    sim.move_agent(1, AGENT, 2).expect("move");
    sim.advance(20_000).await;
    assert!(!sim.is_up(crashed), "{point:?} fired");
    sim.restart(crashed);
    // Past the top-up timeout, so a source stuck waiting for `verified` aborts.
    sim.advance(11 * MIN).await;
    sim.quiesce().await;
    let (expected, other) = if point < MovePoint::SourceAfterSeal {
        (1, 2)
    } else {
        (2, 1)
    };
    assert_eq!(sim.holders(AGENT), vec![expected], "{point:?}");
    // P4: the post-move canonical line holds every entry from before the seal.
    for node in [1, 2] {
        let line: BTreeSet<EntryHash> = replica(&sim, node).line_hashes().into_iter().collect();
        assert!(before.iter().all(|h| line.contains(h)), "{point:?}");
    }
    // One holder, and it takes turns; nothing is doubled.
    let last = sim
        .turn(expected, AGENT, CONV, 2)
        .expect("turn after the move");
    sim.quiesce().await;
    // Each acknowledged turn ends with its last feed entry (five messages, then two).
    // Hash containment alone would miss a duplicate with a new sequence number.
    let feed = replica(&sim, expected).feed_positions();
    assert_eq!(feed.len(), 7, "{point:?}");
    assert_eq!(feed[4].1, first.hash, "{point:?}");
    assert_eq!(feed[6].1, last.hash, "{point:?}");
    assert_eq!(replica(&sim, other).feed_positions(), feed, "{point:?}");
}

pub(super) async fn verification_mismatch(sim: Sim) {
    manual_pair(&sim);
    sim.turn(1, AGENT, CONV, 4).expect("turn");
    sim.advance(2_000).await;
    sim.corrupt_materialize(2, true);
    let record = sim.record(1, AGENT).expect("record");
    let count = sim.entry_count(1, AGENT);
    sim.move_agent(1, AGENT, 2).expect("move");
    sim.advance(10_000).await;
    // P5: the source still holds at the same epoch; only the checkpoint was added.
    let after = sim.record(1, AGENT).expect("record");
    assert_eq!(after.epoch, record.epoch);
    assert_eq!(after.state, PlacementState::Active);
    assert_eq!(sim.holders(AGENT), vec![1]);
    assert_eq!(sim.entry_count(1, AGENT), count + 1);
    let last = sim.analysis(1, AGENT).line.last().cloned().expect("tip");
    assert_eq!(last.kind, kind::CHECKPOINT);
    sim.turn(1, AGENT, CONV, 1)
        .expect("the source takes turns again");
    sim.quiesce().await;
}
