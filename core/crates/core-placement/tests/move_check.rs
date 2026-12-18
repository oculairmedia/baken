//! The read-only move check (placement-v1 A2-3) answers what `prepare` would, except `bad_epoch`.

mod common;

use common::{Members, epoch, log, node};
use core_log::Pos;
use core_membership::Preset;
use core_placement::pipeline::{Prepare, PrepareRefusal, TargetFacts, check_move, check_prepare};
use core_store::EntryHash;
use proptest::prelude::*;

const OTHER_PARITY: &str = "letta-code@9.9.9+lcp:ff";

fn facts_strategy() -> impl Strategy<Value = TargetFacts> {
    (
        prop_oneof![Just(1_u64), Just(2_u64)],
        prop_oneof![Just(common::PARITY), Just(OTHER_PARITY), Just("unknown")],
        prop::collection::vec("profile/[a-z]{1,4}", 0..2),
        prop::collection::vec("E6:[a-z]{1,4}", 0..2),
        prop::collection::vec("conversations/[a-z]{1,4}", 0..2),
        prop::option::of(1_u64..50),
    )
        .prop_map(
            |(store_format, parity, missing, h1, conflicts, replica)| TargetFacts {
                store_format,
                runtime_parity: parity.into(),
                missing_profiles: missing,
                h1_violations: h1,
                path_conflicts: conflicts,
                replica: replica.map(|seq| Pos {
                    seq,
                    hash: EntryHash::from_bytes([u8::try_from(seq).unwrap_or(u8::MAX); 32]),
                }),
            },
        )
}

proptest! {
    /// MV-1/A2-3: for every target and set of facts, the check's answer is prepare's, with `bad_epoch` (which only a
    /// real prepare can judge) treated as passing.
    #[test]
    fn move_check_agrees_with_check_prepare_except_bad_epoch(
        me in prop_oneof![Just(2_u8), Just(3_u8), Just(4_u8)],
        facts in facts_strategy(),
        valid_epoch in any::<bool>(),
    ) {
        let mut members = Members::new();
        members.add(2, Preset::DesktopNode).add(3, Preset::AlwaysOnLinux).add(4, Preset::Phone { execution: false });
        let view = members.view();
        let proposed = if valid_epoch { epoch(2, me) } else { epoch(1, me) };
        let prepare = Prepare {
            log_id: log(),
            from: epoch(1, 1),
            proposed,
            store_format: 1,
            runtime_parity: common::PARITY.into(),
        };
        let prepared = check_prepare(&prepare, &view, &node(me), &facts);
        let checked = check_move((1, common::PARITY), &view, &node(me), &facts);
        match prepared {
            Err(PrepareRefusal::BadEpoch) => prop_assert!(!valid_epoch),
            other => prop_assert_eq!(checked, other),
        }
    }
}
