//! The stable codes a move refusal crosses the FFI with (ffi-v1 F-8b, move-check-v1 NC-4).

use core_placement::pipeline::{AbortReason, RequestRefusal};

#[test]
fn a_request_refusal_has_a_stable_code() {
    let codes = [
        RequestRefusal::NotHolder,
        RequestRefusal::SameNode,
        RequestRefusal::TargetIneligible,
    ]
    .map(RequestRefusal::code);
    assert_eq!(codes, ["not_holder", "same_node", "target_ineligible"]);
}

#[test]
fn only_a_target_refusal_carries_a_refusal_code() {
    let refused = AbortReason::Refused("runtime_parity".into());
    assert_eq!(
        (refused.code(), refused.refusal()),
        ("refused", Some("runtime_parity"))
    );
    for local in [
        AbortReason::QuiesceTimeout,
        AbortReason::PeerAborted("target_unavailable".into()),
        AbortReason::Fenced,
    ] {
        assert_eq!(local.refusal(), None, "{local:?}");
    }
}
