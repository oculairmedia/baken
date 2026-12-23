//! Entry-read cost of deriving placement.

mod common;

use common::{append_payload, build, genesis_payload, log};
use core_log::{AgentLog, Incoming, StructuralJudge};
use core_placement::PlacementRecord;
use core_store::{MemoryStore, Store};

fn read_cost(count: u64) -> usize {
    let store = MemoryStore::counting_entries();
    let log = AgentLog::new(log(), &StructuralJudge);
    store
        .write(|txn| {
            let mut entry = build(1, 1, None, &genesis_payload(), 0);
            log.receive(txn, &entry.entry, &Incoming::Inline(entry.payload.clone()))?;
            for seq in 1..count {
                entry = build(1, 1, Some(&entry), &append_payload(seq, "x"), seq);
                log.receive(txn, &entry.entry, &Incoming::ByHash)?;
            }
            Ok::<_, core_log::LogError>(())
        })
        .unwrap();
    let before = store.entry_reads();
    let record = store
        .read(|txn| PlacementRecord::derive(&log, txn))
        .unwrap()
        .unwrap();
    assert_eq!(record.tip.seq, count - 1);
    store.entry_reads() - before
}

#[test]
fn placement_lookup_cost_is_independent_of_entry_count() {
    let short = read_cost(100);
    assert_eq!(short, read_cost(10_000));
    assert_eq!(short, 3);
}

fn compare(store: &MemoryStore, view: &core_membership::MembershipView) -> Option<PlacementRecord> {
    let judge = core_placement::MembershipJudge::new(view, None);
    let log = AgentLog::new(log(), &judge);
    store
        .read(|txn| {
            let analysis = log.analyze(txn)?;
            let expected = PlacementRecord::from_analysis(
                log.log_id(),
                &analysis,
                txn.max_n_seen(&log.log_id())?.unwrap_or(0),
            );
            let actual = PlacementRecord::derive(&log, txn)?;
            assert_eq!(actual, expected);
            Ok::<_, core_log::LogError>(actual)
        })
        .unwrap()
}

proptest::proptest! {
    #![proptest_config(proptest::test_runner::Config::with_cases(24))]
    #[test]
    fn placement_matches_full_analysis_on_forked_logs(
        n in 1_u64..12,
        with_target in proptest::bool::ANY,
        seal_missing in proptest::bool::ANY,
        choose_second_open in proptest::bool::ANY,
    ) {
        use common::{epoch, open_payload, seal_payload, Members};
        use core_log::{Payload, Reason};
        use core_membership::Preset;
        use core_store::PlacementState;
        let mut members = Members::new();
        members.add(2, Preset::DesktopNode).add(3, Preset::DesktopNode);
        let store = MemoryStore::new();
        let structural = AgentLog::new(log(), &StructuralJudge);
        let g = build(1, 1, None, &genesis_payload(), 1);
        let p = build(1, 1, Some(&g), &Payload::file_put("a.txt", vec![1], false), 2);
        let next = epoch(2, 2);
        let seal = build(1, 1, Some(&p), &seal_payload(with_target.then_some(next), p.pos()), 3);
        let fork = build(1, 1, Some(&g), &append_payload(n, "fork"), n + 10);
        let open = open_payload(Reason::Failover, g.epoch(), Vec::new());
        let a = build(2, 2, Some(&fork), &open, 4);
        let b = build(2, 2, Some(&seal), &open, 5);
        let tip = build(2, 2, Some(if choose_second_open { &b } else { &a }), &append_payload(n, "tip"), 6);
        let receive = |entry: &common::Built, hold: bool| {
            store.write(|txn| structural.receive(txn, &entry.entry, &if hold { Incoming::Inline(entry.payload.clone()) } else { Incoming::ByHash })).unwrap();
        };
        for entry in [&g, &p] { receive(entry, true); }
        store.write(|txn| txn.prune_payload(&p.entry.hash())).unwrap();
        receive(&seal, !seal_missing);
        let expected = if with_target && !seal_missing { PlacementState::SealedTo(next) } else { PlacementState::Placeless };
        assert_eq!(compare(&store, &members.view()).unwrap().state, expected);
        for entry in [&fork, &a, &b, &tip] { receive(entry, true); }
        compare(&store, &members.view());
        let higher = build(3, 3, Some(&tip), &open_payload(Reason::Failover, tip.epoch(), Vec::new()), 7);
        receive(&higher, false);
        assert_eq!(compare(&store, &members.view()).unwrap().state, PlacementState::SupersededUnknown);
        members.revoke(2);
        compare(&store, &members.view());
    }
}

#[test]
fn equivocated_genesis_uses_full_analysis_and_the_actual_missing_payload() {
    use common::{Members, open_payload};
    use core_log::Reason;
    use core_membership::Preset;
    let mut members = Members::new();
    members.add(2, Preset::DesktopNode);
    let view = members.view();
    let store = MemoryStore::counting_entries();
    let structural = AgentLog::new(log(), &StructuralJudge);
    let mut roots = [
        build(1, 1, None, &genesis_payload(), 1),
        build(1, 1, None, &genesis_payload(), 2),
    ];
    roots.sort_by_key(|g| g.entry.hash());
    let head = build(
        2,
        2,
        Some(&roots[1]),
        &open_payload(Reason::Failover, roots[0].epoch(), Vec::new()),
        3,
    );
    store
        .write(|txn| {
            structural.receive(
                txn,
                &roots[0].entry,
                &Incoming::Inline(roots[0].payload.clone()),
            )?;
            structural.receive(txn, &roots[1].entry, &Incoming::ByHash)?;
            structural.receive(txn, &head.entry, &Incoming::Inline(head.payload.clone()))?;
            Ok::<_, core_log::LogError>(())
        })
        .unwrap();
    let before = store.entry_reads();
    let record = store
        .read(|txn| PlacementRecord::derive(&structural, txn))
        .unwrap();
    let light_reads = store.entry_reads() - before;
    let before_full = store.entry_reads();
    let analysis = store.read(|txn| structural.analyze(txn)).unwrap();
    assert_eq!(analysis.canonical, Some(head.epoch()));
    assert_eq!(analysis.line[0].entry_hash, roots[1].entry.hash());
    assert!(record.is_none());
    assert_eq!(light_reads, store.entry_reads() - before_full + 1);
    compare(&store, &view);
}
