//! RH-3 and RH-10 use the same examples on the host and in the placement engine.

mod common;

use core_log::Pos;
use core_placement::feed::{PlacementJson, Refusal};
use core_placement::{PlacementRecord, parity};
use core_proto::{Epoch, NodeId};
use core_store::{EntryHash, PlacementState};
use core_testkit::load_value;
use serde_json::{Value, json};

fn rows(section: &str) -> Vec<Value> {
    let fixture = load_value("node/runtime-host-v1.json").expect("runtime host fixture");
    fixture[section].as_array().expect(section).clone()
}

fn decision(name: &str) -> Value {
    let here = NodeId::from_bytes([0xaa; 32]);
    let away = NodeId::from_bytes([0xbb; 32]);
    let (claimant, state) = match name {
        "ungoverned" => {
            return json!({"gate": name, "placement": null, "refusal": null, "decision": "admit"});
        }
        "active" | "moving" => (here, PlacementState::Active),
        "not_holder" => (away, PlacementState::Active),
        "placeless" => (here, PlacementState::Placeless),
        "superseded_unknown" => (here, PlacementState::SupersededUnknown),
        _ => panic!("unexpected gate {name}"),
    };
    let record = PlacementRecord {
        log_id: common::log(),
        agent_id: common::agent(),
        epoch: Epoch { n: 1, claimant },
        state,
        max_n_seen: 1,
        tip: Pos {
            seq: 7,
            hash: EntryHash::from_bytes([7; 32]),
        },
    };
    let moving = name == "moving";
    let gate = record.gate(&here, moving);
    let refusal = (!gate.accepts()).then(|| Refusal::not_holder(&record, moving));
    let decision = if gate.accepts() { "admit" } else { "refuse" };
    json!({
        "gate": gate.name(),
        "placement": PlacementJson::of(&record, moving),
        "refusal": refusal,
        "decision": decision,
    })
}

#[test]
fn the_host_sees_the_exact_gate_and_refusal() {
    let cases = rows("gate_decisions");
    assert_eq!(cases.len(), 6);
    for row in cases {
        let name = row["gate"].as_str().expect("gate");
        let actual = decision(name);
        assert_eq!(actual, row, "{name}");
        let mut altered = row.clone();
        altered["refusal"] = json!({"error": "incorrect"});
        assert_ne!(actual, altered);
    }
}

#[test]
fn unknown_runtime_identity_never_matches() {
    let cases = rows("parity");
    assert!(!cases.is_empty());
    for row in cases {
        let source = row["source"].as_str().expect("source");
        let target = row["target"].as_str().expect("target");
        assert_eq!(
            parity::same_runtime(source, target),
            row["compatible"].as_bool().expect("compatible")
        );
    }
}
