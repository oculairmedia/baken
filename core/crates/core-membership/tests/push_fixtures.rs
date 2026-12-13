//! Runs `membership/member-push-v1.json`: each case's push is checked with [`verify_push`] against
//! the ops the receiver holds, and must add exactly the expected ops (after which the pusher is
//! active) or be refused with the expected code.

mod common;

use common::{DagBuilder, node_named, unhex};
use core_membership::{MembershipLog, PushLimits, verify_push};
use core_testkit::load_value;
use serde_json::Value as Json;

const FIXTURE: &str = "membership/member-push-v1.json";

fn labels(json: &Json) -> Vec<String> {
    json.as_array()
        .expect("a label list")
        .iter()
        .map(|label| label.as_str().expect("a label").to_owned())
        .collect()
}

fn limits_of(case: &Json) -> PushLimits {
    let defaults = PushLimits::default();
    let limit = |name: &str, default: usize| {
        case.get("limits")
            .and_then(|limits| limits.get(name))
            .and_then(Json::as_u64)
            .map_or(default, |value| {
                usize::try_from(value).expect("a limit fits usize")
            })
    };
    PushLimits {
        max_ops: limit("max_ops", defaults.max_ops),
        max_bytes: limit("max_bytes", defaults.max_bytes),
    }
}

fn envelope(builder: &DagBuilder, entry: &str) -> Vec<u8> {
    entry
        .strip_prefix("raw:")
        .map_or_else(|| builder.by_label[entry].envelope(), unhex)
}

fn check_case(builder: &DagBuilder, case: &Json) {
    let name = case["name"].as_str().expect("name");
    let constellation = builder.constellation.expect("genesis");
    let mut log = MembershipLog::new(constellation);
    for label in labels(&case["held"]) {
        log.insert(builder.by_label[&label].clone())
            .expect("held op");
    }
    let pusher = node_named(case["pusher"].as_str().expect("pusher"));
    let push: Vec<Vec<u8>> = labels(&case["push"])
        .iter()
        .map(|entry| envelope(builder, entry))
        .collect();
    let held_before = log.ops().count();
    let result = verify_push(
        &log,
        pusher,
        push.iter().map(Vec::as_slice),
        limits_of(case),
    );
    assert_eq!(
        log.ops().count(),
        held_before,
        "{name}: the log is untouched"
    );

    let expect = &case["expect"];
    if let Some(admitted) = expect.get("admitted") {
        let added = result.unwrap_or_else(|refusal| panic!("{name}: refused {refusal:?}"));
        let added_labels: Vec<String> = added.iter().map(|op| builder.label_of(&op.id())).collect();
        assert_eq!(added_labels, labels(admitted), "{name}: the ops added");
        for op in added {
            log.insert(op).expect("added op");
        }
        assert!(
            log.evaluate().view.is_member(&pusher),
            "{name}: the pusher is active once the ops are added"
        );
    } else {
        let code = expect["refused"].as_str().expect("refused code");
        assert_eq!(
            result.map_err(|refusal| refusal.code()).err(),
            Some(code),
            "{name}: the refusal"
        );
    }
}

#[test]
fn bounded_push_cases() {
    let fixture = load_value(FIXTURE).expect("fixture loads");
    let mut builder = DagBuilder::default();
    for desc in fixture["ops"].as_array().expect("ops") {
        builder.add(desc);
    }
    let cases = fixture["cases"].as_array().expect("cases");
    assert!(!cases.is_empty());
    for case in cases {
        check_case(&builder, case);
    }
}
