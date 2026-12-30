use std::collections::BTreeMap;

use core_log::Pos;
use core_placement::MoveTarget;
use core_placement::pipeline::{Prepare, PrepareRefusal};
use core_placement::wire::MoveId;
use core_store::LogId;

use super::TargetMove;

/// Keep, replace or refuse the target of a move, by the rules of the node (placement-v1 P-31).
pub(super) fn prepare_target(
    targets: &mut BTreeMap<LogId, TargetMove>,
    prepare: Prepare,
    id: MoveId,
    incoming: (Pos, u64),
) -> Result<Pos, PrepareRefusal> {
    let (complete, now) = incoming;
    let from = prepare.from;
    if let Some(target) = targets.get(&id.log_id) {
        let same_move = target.from == from && target.id.proposed == id.proposed;
        if !same_move || target.id.attempt > id.attempt {
            return Err(PrepareRefusal::BadEpoch);
        }
        if target.id == id {
            return Ok(target.complete);
        }
    }
    targets.insert(
        id.log_id,
        TargetMove {
            id,
            source: from.claimant,
            from,
            complete,
            machine: MoveTarget::new(prepare, now),
        },
    );
    Ok(complete)
}

#[cfg(test)]
mod attempt_tests {
    use core_log::hashes::log_id;
    use core_proto::{AgentId, Epoch};
    use core_store::EntryHash;

    use super::*;
    use crate::model::{PARITY, STORE_FORMAT, node_id};

    #[test]
    fn delayed_prepare_cannot_rewind_a_newer_target() {
        let log_id = log_id(&AgentId::new("agent-attempt"));
        let from = Epoch {
            n: 1,
            claimant: node_id(1),
        };
        let proposed = Epoch {
            n: 2,
            claimant: node_id(2),
        };
        let prepare = Prepare {
            log_id,
            from,
            proposed,
            store_format: STORE_FORMAT,
            runtime_parity: PARITY.into(),
        };
        let id = MoveId {
            log_id,
            proposed,
            attempt: 2,
        };
        let initial = Pos {
            seq: 1,
            hash: EntryHash::from_bytes([1; 32]),
        };
        let later = Pos {
            seq: 2,
            hash: EntryHash::from_bytes([2; 32]),
        };
        let mut targets = BTreeMap::new();
        let accept = |targets: &mut BTreeMap<LogId, TargetMove>, attempt, complete| {
            prepare_target(
                targets,
                prepare.clone(),
                MoveId { attempt, ..id },
                (complete, 10),
            )
        };
        assert_eq!(accept(&mut targets, 2, initial), Ok(initial));
        assert!(accept(&mut targets, 1, later).is_err());
        assert_eq!(accept(&mut targets, 2, later), Ok(initial));
        assert_eq!(targets[&log_id].id, id);
        assert_eq!(accept(&mut targets, 3, later), Ok(later));
        assert_eq!(targets[&log_id].id.attempt, 3);
    }
}
