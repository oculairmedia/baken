use super::helpers::{
    Client, desktop_caps, exchange, failover_trio, manual_pair, members, replica,
};
use super::{AGENT, CONV, MIN};
use core_log::prune::FeedRetention;
use core_placement::feed::ResyncReason;
use core_sim::{Policy, Sim};
use core_store::{PayloadState, Store};

pub(super) async fn feed_continuity(sim: Sim) {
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
}

pub(super) async fn backpressure(sim: Sim) {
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
}

pub(super) async fn compaction(sim: Sim) {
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
}

pub(super) async fn payload_by_hash(sim: Sim) {
    use core_log::blob::{FetchError, Step, attach, lookup};
    use core_log::{AgentLog, StructuralJudge};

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
}
