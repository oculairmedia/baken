//! Manual takeover and the automatic-or-manual failover setting, from
//! `placement/placement-v1-takeover.json`, plus the uncertain actions a takeover reports.

mod common;

use std::collections::BTreeMap;

use common::{Members, agent, genesis_payload, log, named, node};
use core_log::payload::{Action, ActionState};
use core_log::{Payload, Pos};
use core_placement::failover::{NodeClass, PeerFacts};
use core_placement::takeover::{check_takeover, uncertain_actions};
use core_placement::{FailoverSetting, PlacementRecord};
use core_proto::bcbor::Value;
use core_proto::{ConversationId, Epoch};
use core_store::{EntryHash, PlacementState};
use core_testkit::load_value;
use serde_json::Value as Json;

fn fixture() -> Json {
    load_value("placement/placement-v1-takeover.json").expect("fixture loads")
}

fn members_of(case: &Json) -> Members {
    let mut members = Members::new();
    for op in case["members"].as_array().expect("members") {
        members.apply(op);
    }
    members
}

fn record_of(placement: &Json) -> PlacementRecord {
    let n = placement["n"].as_u64().expect("n");
    let state = match placement["state"].as_str().expect("state") {
        "active" => PlacementState::Active,
        "sealed_to" => PlacementState::SealedTo(Epoch {
            n: placement["next"][0].as_u64().expect("n"),
            claimant: named(placement["next"][1].as_str().expect("claimant")),
        }),
        "placeless" => PlacementState::Placeless,
        _ => PlacementState::SupersededUnknown,
    };
    PlacementRecord {
        log_id: log(),
        agent_id: agent(),
        epoch: Epoch {
            n,
            claimant: named(placement["holder"].as_str().expect("holder")),
        },
        state,
        max_n_seen: n,
        tip: Pos {
            seq: 5,
            hash: EntryHash::from_bytes([5; 32]),
        },
    }
}

#[test]
fn takeover_cases() {
    let fixture = fixture();
    let cases = fixture["takeover"].as_array().expect("takeover cases");
    assert!(cases.len() >= 10);
    for case in cases {
        let name = case["name"].as_str().expect("name");
        let view = members_of(case).view();
        let record = record_of(&case["placement"]);
        let me = named(case["me"].as_str().expect("me"));
        let got = match check_takeover(&record, &view, &me) {
            Ok(()) => serde_json::json!({"result": "ok"}),
            Err(refusal) => serde_json::json!({"result": "refused", "code": refusal.code()}),
        };
        assert_eq!(got, case["expect"], "{name}");
    }
}

#[test]
fn setting_cases() {
    let fixture = fixture();
    let cases = fixture["setting"].as_array().expect("setting cases");
    assert!(cases.len() >= 9);
    for case in cases {
        let name = case["name"].as_str().expect("name");
        let view = members_of(case).view();
        let facts = PeerFacts {
            classes: case["classes"]
                .as_object()
                .expect("classes")
                .iter()
                .map(|(k, v)| {
                    (
                        named(k),
                        NodeClass::from_name(v.as_str().expect("class")).expect("class"),
                    )
                })
                .collect(),
            complete_seq: BTreeMap::new(),
        };
        let holder = case["holder"].as_str().map(named);
        let got = match FailoverSetting::of(&view, &agent(), &facts, holder.as_ref()) {
            FailoverSetting::Manual => serde_json::json!({"setting": "manual"}),
            FailoverSetting::Automatic { after_ms } => {
                serde_json::json!({"setting": "automatic", "after_ms": after_ms})
            }
        };
        assert_eq!(got, case["expect"], "{name}");
    }
}

#[test]
fn a_setting_round_trips_through_the_policy_it_writes() {
    use core_membership::policy::FailoverPolicy;

    for setting in [
        FailoverSetting::Manual,
        FailoverSetting::Automatic { after_ms: 60_000 },
    ] {
        let policy = FailoverPolicy::from_value(&setting.policy_value()).expect("a valid policy");
        let mut members = Members::new();
        members
            .add(2, core_membership::Preset::DesktopNode)
            .policy(setting.policy_value());
        let view = members.view();
        assert_eq!(view.policy(), &policy);
        let facts = PeerFacts {
            classes: BTreeMap::from([(node(2), NodeClass::Desktop)]),
            complete_seq: BTreeMap::new(),
        };
        assert_eq!(
            FailoverSetting::of(&view, &agent(), &facts, Some(&node(1))),
            setting
        );
    }
}

#[test]
fn a_manual_setting_is_the_only_policy_key_zero_and_nothing_else() {
    let Value::Map(manual) = FailoverSetting::Manual.policy_value() else {
        panic!("a policy is a map");
    };
    assert_eq!(manual.keys().copied().collect::<Vec<_>>(), vec![0]);
    let Value::Map(auto) = (FailoverSetting::Automatic { after_ms: 7 }).policy_value() else {
        panic!("a policy is a map");
    };
    assert_eq!(auto.keys().copied().collect::<Vec<_>>(), vec![0, 1]);
}

fn status(key: &str, call: &str, state: ActionState) -> Payload {
    Payload::ActionStatus {
        idempotency_key: key.into(),
        tool_call_id: call.into(),
        conversation_id: ConversationId::new("conv-1"),
        state,
    }
}

fn at(seq: u64) -> Pos {
    Pos {
        seq,
        hash: EntryHash::from_bytes([u8::try_from(seq).expect("small"); 32]),
    }
}

#[test]
fn an_action_started_and_never_finished_is_uncertain() {
    let line = vec![
        (at(0), genesis_payload()),
        (at(1), status("k-b", "call-b", ActionState::Started)),
        (at(2), status("k-a", "call-a", ActionState::Started)),
        (at(3), status("k-a", "call-a", ActionState::Finished)),
        (at(4), status("k-c", "call-c", ActionState::Started)),
        (at(5), status("k-c", "call-c", ActionState::Failed)),
    ];
    let got = uncertain_actions(&line);
    assert_eq!(
        got,
        vec![Action {
            idempotency_key: "k-b".into(),
            tool_call_id: "call-b".into(),
            conversation_id: ConversationId::new("conv-1"),
            started_at: at(1),
        }]
    );
}

#[test]
fn an_acknowledged_action_is_no_longer_uncertain_and_the_list_is_ordered_by_key() {
    let line = vec![
        (at(0), genesis_payload()),
        (at(1), status("k-z", "call-z", ActionState::Started)),
        (at(2), status("k-a", "call-a", ActionState::Started)),
        (at(3), status("k-m", "call-m", ActionState::Started)),
        (
            at(4),
            status("k-m", "call-m", ActionState::AcknowledgedUncertain),
        ),
    ];
    let keys: Vec<_> = uncertain_actions(&line)
        .into_iter()
        .map(|a| a.idempotency_key)
        .collect();
    assert_eq!(keys, vec!["k-a".to_owned(), "k-z".to_owned()]);
}

#[test]
fn a_line_without_actions_has_nothing_uncertain() {
    assert!(uncertain_actions(&[(at(0), genesis_payload())]).is_empty());
}
