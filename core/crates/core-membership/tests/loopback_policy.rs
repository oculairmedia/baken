//! The JVM failover harness uses a test-only policy signed by its two-node fixture founder.

use core_membership::policy::FailoverMode;
use core_membership::{MembershipLog, NodeKey, SignedOp};
use serde::Deserialize;

#[derive(Deserialize)]
struct LoopbackFixture {
    constellation: String,
    ops: Vec<String>,
}

#[test]
fn the_loopback_policy_is_signed_and_applies_only_to_the_test_pair() {
    let fixture: LoopbackFixture =
        core_testkit::load_json("membership/failover-membership-v1.json")
            .expect("loopback fixture");
    let issuer = NodeKey::from_seed(&[1; 32]);
    let target = NodeKey::from_seed(&[2; 32]);
    let mut ops = Vec::new();
    for encoded in fixture.ops {
        let bytes = hex::decode(encoded).expect("hex envelope");
        let op = SignedOp::decode_envelope(&bytes).expect("signed op");
        let canonical = SignedOp::sign(op.op(), &issuer).expect("canonical encoding");
        assert_eq!(canonical.envelope(), bytes);
        ops.push(op);
    }
    assert_eq!(ops.len(), 3);
    let genesis = ops[0].id();
    assert_eq!(genesis.to_string(), fixture.constellation);
    let mut log = MembershipLog::new(genesis);
    for op in ops {
        log.insert(op).expect("membership op");
    }
    let evaluated = log.evaluate();
    assert!(evaluated.rejections.is_empty());
    let view = evaluated.view;
    assert_eq!(view.members().count(), 2);
    assert!(view.is_member(&issuer.node_id()));
    assert!(view.is_member(&target.node_id()));
    assert_eq!(view.policy().mode, FailoverMode::Auto);
    assert_eq!(view.policy().after_ms, 2_000);
    assert_eq!(view.policy().stagger_ms, 0);
}
