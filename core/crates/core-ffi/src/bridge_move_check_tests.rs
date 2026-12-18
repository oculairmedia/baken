//! The read-only move check across the FFI (placement-v1 A2, ffi-v1 F-8c).

use super::{default_profile, eventually, move_pair};
use crate::{CoreError, NodeBindings};

/// The holder reads each member's answer: a refusal with its P-31 code and detail, then an accept once the binding
/// exists. A replica that is not the holder is refused `not_holder`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_holder_reads_a_members_refusal_and_its_answer_once_fixed() {
    const AGENT: &str = "agent-profile";
    for bound in [false, true] {
        let bindings = NodeBindings {
            model_profiles: bound.then(default_profile).into_iter().collect(),
            ..NodeBindings::default()
        };
        let pair = move_pair(AGENT, Some(bindings)).await;
        eventually("A to see B online", || async {
            pair.a
                .presence()
                .is_ok_and(|peers| peers.iter().any(|p| p.node_id == pair.id_b && p.online))
        })
        .await;
        let checks = pair
            .a
            .move_check(AGENT.into(), vec![pair.id_b.clone()])
            .await
            .expect("holder");
        let check = &checks[0];
        assert!(check.answered, "{check:?}");
        if bound {
            assert_eq!(
                (check.reason.as_deref(), check.detail.is_empty()),
                (None, true)
            );
        } else {
            assert_eq!(check.reason.as_deref(), Some("missing_profiles"));
            assert_eq!(check.detail, ["profile/default"]);
        }
        let refused = pair
            .b
            .move_check(AGENT.into(), vec![pair.id_a.clone()])
            .await;
        assert!(
            matches!(refused, Err(CoreError::Refused { ref reason }) if reason == "not_holder"),
            "{refused:?}"
        );
        pair.a.stop().await.expect("stop a");
        pair.b.stop().await.expect("stop b");
    }
}
