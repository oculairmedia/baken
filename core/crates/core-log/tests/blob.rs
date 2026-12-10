//! `baken/blob/1` (log-v1 §9.8): the checked-in wire vectors (`log/blob-v1-wire.json`, generated
//! here; set `BAKEN_REGEN_FIXTURES=1` to rewrite them), decoded and re-encoded independently, and a
//! payload fetched by hash between two stores: served only while stored, attached only when its
//! BLAKE3 hash matches, after which the segment's `complete_seq` passes it.

mod common;

use common::{Built, Replica, build, genesis_payload, log};
use core_log::blob::{
    Assembly, BlobMessage, FetchError, Step, attach, chunks, code, lookup, missing_payloads,
};
use core_log::hashes::payload_hash;
use core_log::payload::Payload;
use core_log::wire::FrameReader;
use core_log::{AgentLog, Incoming, MAX_INLINE_PAYLOAD, Received, StructuralJudge};
use core_proto::bcbor::{self, Value};
use core_store::{BlobHash, MemoryStore, PayloadState, Store, StoredEntry};
use core_testkit::{contract_path, decode_hex, encode_hex, load_value};
use serde_json::{Value as Json, json};

const WIRE: &str = "log/blob-v1-wire.json";
const GENERATOR: &str = "core/crates/core-log/tests/blob.rs (BAKEN_REGEN_FIXTURES=1 cargo test -p core-log --test blob)";

fn check_or_write(relative: &str, value: &Json) {
    let text = serde_json::to_string_pretty(value).expect("json") + "\n";
    let path = contract_path(relative);
    if std::env::var_os("BAKEN_REGEN_FIXTURES").is_some() {
        std::fs::write(&path, &text).expect("write fixture");
        return;
    }
    let on_disk = std::fs::read_to_string(&path)
        .unwrap_or_else(|e| panic!("{relative}: {e}; regenerate with BAKEN_REGEN_FIXTURES=1"))
        .replace("\r\n", "\n");
    assert!(
        on_disk == text,
        "{relative} differs from the generator; regenerate with BAKEN_REGEN_FIXTURES=1 if the change is deliberate"
    );
}

fn sample_hash() -> BlobHash {
    payload_hash(b"hello")
}

fn sample_messages() -> Vec<(&'static str, BlobMessage)> {
    vec![
        (
            "get",
            BlobMessage::Get {
                hash: sample_hash(),
            },
        ),
        (
            "blob",
            BlobMessage::Blob {
                hash: sample_hash(),
                len: 5,
            },
        ),
        ("chunk", BlobMessage::Chunk(b"hello".to_vec())),
        (
            "error_not_found",
            BlobMessage::Error {
                code: code::NOT_FOUND.into(),
            },
        ),
        (
            "error_busy",
            BlobMessage::Error {
                code: code::BUSY.into(),
            },
        ),
    ]
}

fn body(pairs: Vec<(u64, Value)>) -> String {
    encode_hex(&bcbor::encode(&Value::Map(pairs.into_iter().collect())))
}

fn invalid_bodies() -> Vec<Json> {
    let hash = Value::Bytes(sample_hash().as_bytes().to_vec());
    vec![
        json!({ "name": "unknown_type", "body_hex": body(vec![(0, Value::Uint(9))]), "error": "unknown_type" }),
        json!({ "name": "get_missing_hash", "body_hex": body(vec![(0, Value::Uint(1))]), "error": "missing_key" }),
        json!({ "name": "get_short_hash", "body_hex": body(vec![(0, Value::Uint(1)), (1, Value::Bytes(vec![0; 31]))]), "error": "wrong_type" }),
        json!({ "name": "blob_len_above_max_payload", "body_hex": body(vec![(0, Value::Uint(2)), (1, hash), (2, Value::Uint(64 * 1024 * 1024 + 1))]), "error": "invalid" }),
        json!({ "name": "chunk_empty", "body_hex": body(vec![(0, Value::Uint(3)), (1, Value::Bytes(Vec::new()))]), "error": "invalid" }),
    ]
}

fn build_wire() -> Json {
    let messages: Vec<Json> = sample_messages()
        .iter()
        .map(|(name, m)| json!({ "name": name, "frame_hex": encode_hex(&m.encode_frame()) }))
        .collect();
    json!({
        "contract": "log/blob-wire",
        "version": 1,
        "generator": GENERATOR,
        "notes": "baken/blob/1 frames: u32 BE length then a BCBOR map, key 0 the type (1 get, 2 blob, 3 chunk, 4 error). One example of every message, then invalid bodies with their error code. The sample hash is blake3(\"hello\").",
        "messages": messages,
        "invalid_bodies": invalid_bodies(),
    })
}

#[test]
fn fixtures_match_the_generator() {
    check_or_write(WIRE, &build_wire());
}

#[test]
fn wire_vectors_round_trip() {
    let v = load_value(WIRE).expect("blob wire");
    for m in v["messages"].as_array().expect("messages") {
        let name = m["name"].as_str().expect("name");
        let frame = decode_hex(m["frame_hex"].as_str().expect("hex")).expect("hex");
        let mut reader = FrameReader::new();
        reader.push(&frame);
        let body = reader.next_body().expect("frame").expect("complete");
        let message = BlobMessage::decode_body(&body).unwrap_or_else(|e| panic!("{name}: {e}"));
        assert_eq!(message.encode_frame(), frame, "{name} re-encodes");
    }
    for m in v["invalid_bodies"].as_array().expect("invalid") {
        let name = m["name"].as_str().expect("name");
        let bytes = decode_hex(m["body_hex"].as_str().expect("hex")).expect("hex");
        let err = BlobMessage::decode_body(&bytes).expect_err(name);
        assert_eq!(err.code(), m["error"], "{name}");
    }
}

/// A holder with a genesis and a `file_put` too large to travel inline, and a replica that got
/// the put by hash.
fn holder_and_replica() -> (Replica, Replica, Built) {
    let genesis = build(1, 1, None, &genesis_payload(), 1_000);
    let content = vec![0x5a_u8; MAX_INLINE_PAYLOAD + 4_096];
    let put = build(
        1,
        1,
        Some(&genesis),
        &Payload::FilePut {
            path: "conversations/conv-1/blobs/big.png".into(),
            sha256: core_log::hashes::sha256(&content),
            content,
            exec: false,
        },
        1_001,
    );
    let mut holder = Replica::new();
    holder.deliver(&genesis);
    holder.deliver(&put);
    let mut replica = Replica::new();
    replica.deliver(&genesis);
    replica.deliver_with(&put, &Incoming::ByHash);
    (holder, replica, put)
}

fn stored(store: &MemoryStore, put: &Built) -> StoredEntry {
    store
        .read(|txn| txn.entry(&put.entry.hash()))
        .expect("read")
        .expect("entry")
}

fn complete_seq(store: &MemoryStore, put: &Built) -> Option<u64> {
    store
        .read(|txn| txn.segment(&log(), &put.epoch()))
        .expect("read")
        .and_then(|segment| segment.complete_seq)
}

fn exchange(responder: &MemoryStore, entry: &StoredEntry) -> Result<Step, FetchError> {
    let mut assembly = Assembly::new(entry);
    let BlobMessage::Get { hash } = assembly.request() else {
        unreachable!("a request is a get")
    };
    let Some(bytes) = responder.read(|txn| lookup(txn, &hash)).expect("lookup") else {
        return assembly.push(BlobMessage::Error {
            code: code::NOT_FOUND.into(),
        });
    };
    let mut step = assembly.push(BlobMessage::Blob {
        hash,
        len: bytes.len() as u64,
    })?;
    for chunk in chunks(&bytes) {
        step = assembly.push(chunk)?;
    }
    Ok(step)
}

#[test]
fn a_replica_fetches_a_payload_by_hash_and_its_complete_seq_passes_it() {
    let (holder, replica, put) = holder_and_replica();
    let missing = stored(&replica.store, &put);
    assert_eq!(missing.payload_state, PayloadState::Missing);
    assert_eq!(complete_seq(&replica.store, &put), Some(0));
    let listed = replica
        .store
        .read(|txn| missing_payloads(txn, &log()))
        .expect("missing");
    assert_eq!(listed, vec![missing.clone()]);

    // The replica serves nothing it does not hold; the holder serves the stored payload.
    assert_eq!(
        exchange(&replica.store, &missing).map_err(|e| e.code()),
        Err("not_found".into())
    );
    let Ok(Step::Done(bytes)) = exchange(&holder.store, &missing) else {
        panic!("the holder serves the payload")
    };
    assert_eq!(bytes, put.payload);

    let judge = StructuralJudge;
    let received = replica
        .store
        .write(|txn| attach(&AgentLog::new(log(), &judge), txn, &missing, bytes))
        .expect("attach");
    assert_eq!(received, Received::PayloadAttached);
    assert_eq!(
        stored(&replica.store, &put).payload_state,
        PayloadState::Stored
    );
    assert_eq!(complete_seq(&replica.store, &put), Some(1));
    assert!(
        replica
            .store
            .read(|txn| missing_payloads(txn, &log()))
            .expect("missing")
            .is_empty()
    );
}

#[test]
fn a_corrupted_blob_is_served_but_never_attached() {
    let (_, replica, put) = holder_and_replica();
    let entry = stored(&replica.store, &put);
    // A responder whose blob area holds other bytes of the same length under the hash.
    let corrupt = Replica::new();
    let mut forged = put.payload.clone();
    forged[100] ^= 0xff;
    corrupt
        .store
        .write(|txn| txn.put_blob(&entry.payload_hash, &forged))
        .expect("forge");
    let genesis = build(1, 1, None, &genesis_payload(), 1_000);
    let mut corrupt = corrupt;
    corrupt.deliver(&genesis);
    corrupt.deliver(&put);
    assert_eq!(
        exchange(&corrupt.store, &entry),
        Err(FetchError::HashMismatch)
    );
    assert_eq!(
        stored(&replica.store, &put).payload_state,
        PayloadState::Missing
    );
}
