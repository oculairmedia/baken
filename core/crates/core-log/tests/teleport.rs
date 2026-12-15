//! Teleport handoff and outcome records through an actual signed log and its prune pass.

mod common;

use common::{agent, epoch, genesis_payload, key, node};
use core_log::hashes::payload_hash;
use core_log::payload::{Checkpoint, kind};
use core_log::prune::{FeedRetention, prune};
use core_log::teleport::{ABORTED, HANDOFF, Handoff, Record, Replay};
use core_log::{
    AgentLog, EntryHeader, HeaderError, LogError, Payload, Pos, SignedEntry, StructuralJudge,
};
use core_proto::{AgentId, Epoch};
use core_store::{MemoryStore, PayloadState, Store, StoredEntry};
use serde_json::Value;

const VECTORS: &str =
    include_str!("../../../../docs/reference/contracts/teleport-v1/fixtures/teleport-handoff.json");

fn log() -> AgentLog<'static, StructuralJudge> {
    AgentLog::for_agent(&agent(), &StructuralJudge)
}

fn source() -> MemoryStore {
    let source = MemoryStore::new();
    let Payload::EpochOpen(open) = genesis_payload() else {
        unreachable!()
    };
    source
        .write(|txn| log().genesis(txn, &key(1), open, 1))
        .expect("genesis");
    source
}

// Use the contract's nested values, rebinding only the test agent, node identities and key.
fn record(target: Option<u8>) -> Record {
    let cases: Value = serde_json::from_str(VECTORS).expect("teleport vectors");
    let mut entry = cases["cases"][usize::from(target.is_none())]["entry"].clone();
    let teleport_id = "tp-shared";
    entry["ready"]["runtime"]["agent_id"] = agent().as_str().into();
    entry["ready"]["teleport_id"] = teleport_id.into();
    let handoff = target.map(|id| {
        entry["bundle"]["agent_id"] = agent().as_str().into();
        entry["bundle"]["teleport_id"] = teleport_id.into();
        entry["continue"]["teleport_id"] = teleport_id.into();
        entry["continue"]["source"]["device_id"] = node(1).to_hex().into();
        Handoff {
            target: node(id),
            bundle: entry["bundle"].to_string(),
            continuation: entry["continue"].to_string(),
        }
    });
    Record {
        teleport_id: teleport_id.into(),
        conversation_id: entry["conversation_id"]
            .as_str()
            .expect("conversation")
            .into(),
        // Extra whitespace makes a parse-and-reserialize observable.
        ready: format!(" {}\n", entry["ready"]),
        handoff,
    }
}

fn append(store: &MemoryStore, input: &Record) -> Result<core_log::SignedEntry, LogError> {
    store.write(|txn| log().append_teleport(txn, &key(1), input, 2))
}

fn lookup(store: &MemoryStore) -> Option<Replay> {
    store
        .read(|txn| log().teleport_replay(txn, "conv-c1", "tp-shared"))
        .expect("history")
}

fn checkpoint_payload() -> Payload {
    Payload::Checkpoint(Checkpoint {
        manifest: vec![],
        refs: vec![],
        feed_heads: vec![],
        store_format: 1,
        runtime_parity: "p".into(),
        h1_violations: vec![],
    })
}

fn checkpoint(store: &MemoryStore) -> Pos {
    let payload = checkpoint_payload();
    let entry = store
        .write(|txn| log().append(txn, &key(1), &payload, 3))
        .expect("checkpoint");
    Pos {
        seq: entry.header().seq,
        hash: entry.hash(),
    }
}

#[test]
fn loopback_settles_once_and_survives_pruning() {
    let store = source();
    let input = record(Some(1));
    let entry = append(&store, &input).expect("accepted");
    assert_eq!(entry.header().kind, HANDOFF);
    assert_eq!(entry.header().flags, 0);
    checkpoint(&store);
    store
        .write(|txn| prune(&log(), txn, FeedRetention::default()))
        .expect("prune");
    let Some(Replay::Settled(found)) = lookup(&store) else {
        panic!("loopback lost")
    };
    assert_eq!(found.ready, input.ready);
    assert_eq!(
        found.handoff.unwrap().continuation,
        input.handoff.unwrap().continuation
    );
    assert!(append(&store, &record(Some(1))).is_err());
    assert!(append(&store, &record(None)).is_err());
    assert!(
        store
            .read(|txn| log().teleport_replay(txn, "other", "tp-shared"))
            .unwrap()
            .is_none()
    );
    assert!(
        store
            .read(|txn| log().teleport_replay(txn, "conv-c1", "other"))
            .unwrap()
            .is_none()
    );
    let other = AgentLog::for_agent(&AgentId::new("agent-b"), &StructuralJudge);
    assert!(
        store
            .write(|txn| other.append_teleport(txn, &key(1), &record(Some(1)), 5))
            .is_err()
    );
}

#[test]
fn abort_after_an_unsealed_checkpoint_supersedes_the_pending_handoff() {
    let store = source();
    append(&store, &record(Some(2))).expect("handoff");
    checkpoint(&store);
    assert!(matches!(lookup(&store), Some(Replay::Pending(_))));
    let refusal = record(None);
    let abort = append(&store, &refusal).expect("abort");
    assert_eq!(abort.header().kind, ABORTED);
    assert_eq!(abort.header().flags, 0);
    let Some(Replay::Settled(found)) = lookup(&store) else {
        panic!("missing abort")
    };
    assert_eq!(found.ready, refusal.ready);
    assert!(found.handoff.is_none());
    assert!(append(&store, &refusal).is_err());
}

#[test]
fn only_a_seal_to_the_intended_target_settles_a_remote_handoff() {
    for destination in [2, 3] {
        let store = source();
        append(&store, &record(Some(2))).expect("handoff");
        let pos = checkpoint(&store);
        let target = Epoch {
            n: 2,
            claimant: node(destination),
        };
        store
            .write(|txn| log().seal(txn, &key(1), Some(target), pos, 4))
            .expect("seal");
        assert_eq!(
            matches!(lookup(&store), Some(Replay::Settled(_))),
            destination == 2
        );
    }
}

#[test]
fn a_seal_to_the_right_device_at_the_wrong_epoch_does_not_settle() {
    for number in [1, 3] {
        let store = source();
        append(&store, &record(Some(2))).expect("handoff");
        let pos = checkpoint(&store);
        store
            .write(|txn| log().seal(txn, &key(1), Some(epoch(number, 2)), pos, 4))
            .expect("seal");
        assert!(matches!(lookup(&store), Some(Replay::Pending(_))));
    }
}

// Load the checkpoint directly so the stored evidence can disagree with what
// was signed, while the real holder still seals the original checkpoint hash.
fn replay_checkpoint(
    bytes: &[u8],
    damage: impl FnOnce(&mut StoredEntry, &mut Option<Vec<u8>>),
) -> Result<Option<Replay>, LogError> {
    let store = source();
    let handoff = append(&store, &record(Some(2))).expect("handoff");
    let header = EntryHeader {
        seq: handoff.header().seq + 1,
        prev: handoff.hash(),
        kind: kind::CHECKPOINT,
        ts_ms: 3,
        payload_len: bytes.len() as u64,
        payload_hash: payload_hash(bytes),
        ..*handoff.header()
    };
    let signed = SignedEntry::sign(header, &key(1)).expect("signed checkpoint");
    let pos = Pos {
        seq: header.seq,
        hash: signed.hash(),
    };
    let mut row = signed.to_stored(PayloadState::Missing);
    let mut payload = Some(bytes.to_vec());
    damage(&mut row, &mut payload);
    store
        .write(|txn| txn.append_canonical(&row, payload.as_deref()))
        .expect("checkpoint row");
    store
        .write(|txn| log().seal(txn, &key(1), Some(epoch(2, 2)), pos, 4))
        .expect("seal");
    store.read(|txn| log().teleport_replay(txn, "conv-c1", "tp-shared"))
}

#[test]
fn a_valid_seal_cannot_vouch_for_a_corrupt_checkpoint_signature() {
    let bytes = checkpoint_payload().encode();
    let replay = replay_checkpoint(&bytes, |row, _| row.signature[0] ^= 1);
    assert!(matches!(
        replay,
        Err(LogError::Header(HeaderError::BadSignature))
    ));
}

#[test]
fn a_sealed_checkpoint_needs_its_original_decodable_payload() {
    let bytes = checkpoint_payload().encode();
    let missing = replay_checkpoint(&bytes, |_, payload| *payload = None);
    assert!(matches!(missing, Err(LogError::PayloadMismatch)));
    let changed = replay_checkpoint(&bytes, |_, payload| payload.as_mut().unwrap()[0] ^= 1);
    assert!(matches!(changed, Err(LogError::PayloadMismatch)));
    // A correctly signed empty BCBOR map is not a checkpoint.
    let malformed = replay_checkpoint(&[0xa0], |_, _| {});
    assert!(matches!(malformed, Err(LogError::Payload(_))));
}

#[test]
fn a_forged_continuation_or_wrong_scope_cannot_enter_the_log() {
    let store = source();
    let mut wrong = record(Some(1));
    wrong.conversation_id = "another".into();
    assert!(append(&store, &wrong).is_err());
    let mut changed = record(Some(1));
    let handoff = changed.handoff.as_mut().unwrap();
    let mut next: Value = serde_json::from_str(&handoff.continuation).unwrap();
    next["continuation"]["approvals"] = Value::Array(vec![]);
    handoff.continuation = next.to_string();
    assert!(append(&store, &changed).is_err());
    assert!(lookup(&store).is_none());
}

#[test]
fn matching_invalid_continuations_or_an_unnamed_source_are_refused() {
    let store = source();
    for malformed in [
        serde_json::json!({}),
        serde_json::json!("text"),
        serde_json::json!({"approvals": [], "terminal_consumer_ids": [3]}),
    ] {
        let mut request = record(Some(1));
        let mut ready: Value = serde_json::from_str(&request.ready).unwrap();
        let handoff = request.handoff.as_mut().unwrap();
        let mut next: Value = serde_json::from_str(&handoff.continuation).unwrap();
        ready["continuation"] = malformed.clone();
        next["continuation"] = malformed;
        request.ready = ready.to_string();
        handoff.continuation = next.to_string();
        assert!(append(&store, &request).is_err());
    }
    let mut request = record(Some(1));
    let handoff = request.handoff.as_mut().unwrap();
    let mut next: Value = serde_json::from_str(&handoff.continuation).unwrap();
    next["source"]
        .as_object_mut()
        .unwrap()
        .remove("connection_name");
    handoff.continuation = next.to_string();
    assert!(append(&store, &request).is_err());
    assert!(lookup(&store).is_none());
}
