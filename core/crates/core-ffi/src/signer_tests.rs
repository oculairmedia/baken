//! Tests: the membership signers against `ffi/ffi-v1-signers.json`. Each call returns exactly the
//! op id and envelope of the `membership/membership-ops-v1.json` vector it names, and the signed
//! ops, evaluated by core-membership, take effect with no rejection. Bad input fails
//! `InvalidArgument`.

use std::collections::BTreeMap;

use core_membership::{MemberStatus, MembershipLog, OpId, SignedOp};
use core_testkit::{decode_hex, load_value};
use serde_json::Value;

use crate::{
    AddMemberRequest, CoreError, GenesisRequest, GrantRequest, MemberPreset, RevokeRequest,
    RotateRequest, SignedMembershipOp, sign_add_member_op, sign_genesis_op, sign_grant,
    sign_revoke, sign_rotate,
};

const SIGNERS: &str = "ffi/ffi-v1-signers.json";

/// The ops fixture: test keys by name, and the signed vectors by name.
struct Vectors {
    seeds: BTreeMap<String, Vec<u8>>,
    publics: BTreeMap<String, String>,
    ops: BTreeMap<String, SignedMembershipOp>,
    constellation: String,
}

fn text(value: &Value, field: &str) -> String {
    value[field]
        .as_str()
        .unwrap_or_else(|| panic!("{field} is text"))
        .to_owned()
}

fn optional_text(value: &Value, field: &str) -> Option<String> {
    value.get(field).and_then(Value::as_str).map(str::to_owned)
}

fn texts(value: &Value, field: &str) -> Vec<String> {
    value[field]
        .as_array()
        .unwrap_or_else(|| panic!("{field} is a list"))
        .iter()
        .map(|item| item.as_str().expect("a text item").to_owned())
        .collect()
}

fn unhex(text: &str) -> Vec<u8> {
    decode_hex(text).expect("hex")
}

impl Vectors {
    fn load(relative: &str) -> Self {
        let fixture = load_value(relative).expect("ops fixture loads");
        let keys = fixture["keys"].as_array().expect("keys");
        let seeds = keys
            .iter()
            .map(|key| (text(key, "name"), unhex(&text(key, "seed"))))
            .collect();
        let publics = keys
            .iter()
            .map(|key| (text(key, "name"), text(key, "public")))
            .collect();
        let ops = fixture["vectors"]
            .as_array()
            .expect("vectors")
            .iter()
            .map(|vector| {
                let op = SignedMembershipOp {
                    op_id: text(vector, "op_id"),
                    envelope: unhex(&text(vector, "envelope")),
                };
                (text(vector, "name"), op)
            })
            .collect();
        Self {
            seeds,
            publics,
            ops,
            constellation: text(&fixture, "constellation"),
        }
    }

    fn seed(&self, call: &Value, field: &str) -> Vec<u8> {
        self.seeds[&text(call, field)].clone()
    }

    fn node(&self, request: &Value) -> String {
        self.publics[&text(request, "subject")].clone()
    }

    fn parents(&self, request: &Value) -> Vec<String> {
        texts(request, "parents")
            .iter()
            .map(|name| self.ops[name].op_id.clone())
            .collect()
    }
}

fn preset(name: &str) -> MemberPreset {
    match name {
        "desktop_node" => MemberPreset::DesktopNode,
        "always_on_linux" => MemberPreset::AlwaysOnLinux,
        "read_only" => MemberPreset::ReadOnly,
        "phone" => MemberPreset::Phone { execution: false },
        "phone_execution" => MemberPreset::Phone { execution: true },
        other => panic!("unknown preset {other}"),
    }
}

fn ts(request: &Value) -> u64 {
    request["ts_ms"].as_u64().expect("ts_ms")
}

/// Calls the signer `call` names with its request.
fn sign(call: &Value, vectors: &Vectors) -> Result<SignedMembershipOp, CoreError> {
    let request = &call["request"];
    let issuer = vectors.seed(call, "issuer");
    let constellation = vectors.constellation.clone();
    match text(call, "signer").as_str() {
        "sign_genesis_op" => sign_genesis_op(
            issuer,
            GenesisRequest {
                node_name: optional_text(request, "node_name"),
                label: optional_text(request, "label"),
                catalog_root: unhex(&text(request, "catalog_root")),
                ts_ms: ts(request),
            },
        ),
        "sign_add_member_op" => sign_add_member_op(
            issuer,
            AddMemberRequest {
                constellation,
                parents: vectors.parents(request),
                subject: vectors.node(request),
                preset: preset(&text(request, "preset")),
                name: optional_text(request, "name"),
                ts_ms: ts(request),
            },
        ),
        "sign_grant" => sign_grant(
            issuer,
            GrantRequest {
                constellation,
                parents: vectors.parents(request),
                subject: vectors.node(request),
                caps_add: texts(request, "caps_add"),
                caps_remove: texts(request, "caps_remove"),
                ts_ms: ts(request),
            },
        ),
        "sign_revoke" => sign_revoke(
            issuer,
            RevokeRequest {
                constellation,
                parents: vectors.parents(request),
                subject: vectors.node(request),
                reason: optional_text(request, "reason"),
                ts_ms: ts(request),
            },
        ),
        "sign_rotate" => sign_rotate(
            issuer,
            vectors.seed(call, "new_key"),
            RotateRequest {
                constellation,
                parents: vectors.parents(request),
                ts_ms: ts(request),
            },
        ),
        other => panic!("unknown signer {other}"),
    }
}

#[test]
fn every_signer_reproduces_its_ops_vector_and_the_ops_take_effect() {
    let fixture = load_value(SIGNERS).expect("signer fixture loads");
    let vectors = Vectors::load(&text(&fixture, "ops_fixture"));
    let mut signed = Vec::new();
    for call in fixture["calls"].as_array().expect("calls") {
        let op = sign(call, &vectors).unwrap_or_else(|error| panic!("{call}: {error}"));
        let expected = &vectors.ops[&text(call, "vector")];
        assert_eq!(
            &op,
            expected,
            "{} reproduces its vector",
            text(call, "signer")
        );
        signed.push(op);
    }
    let signers: Vec<String> = fixture["calls"]
        .as_array()
        .expect("calls")
        .iter()
        .map(|call| text(call, "signer"))
        .collect();
    for exported in ["sign_revoke", "sign_grant", "sign_rotate"] {
        assert!(
            signers.iter().any(|name| name == exported),
            "{exported} is covered"
        );
    }

    let constellation = OpId::from_bytes(
        unhex(&vectors.constellation)
            .try_into()
            .expect("32-byte constellation"),
    );
    let mut log = MembershipLog::new(constellation);
    for op in &signed {
        let op = SignedOp::decode_envelope(&op.envelope).expect("the envelope decodes");
        log.insert(op).expect("the op is accepted into the log");
    }
    let evaluation = log.evaluate();
    assert!(
        evaluation.rejections.is_empty(),
        "{:?}",
        evaluation.rejections
    );
    assert_eq!(evaluation.valid.len(), signed.len());
    let view = &evaluation.view;
    let node = |name: &str| vectors.publics[name].parse().expect("node id");
    assert_eq!(view.status(&node("N3")), Some(MemberStatus::Revoked));
    assert_eq!(
        view.status(&node("N2")),
        Some(MemberStatus::Rotated { to: node("N4") })
    );
    assert!(view.has_capability(&node("N4"), "node.execute"));
    assert!(!view.has_capability(&node("N4"), "approve"));
}

fn invalid(result: Result<SignedMembershipOp, CoreError>) -> bool {
    matches!(result, Err(CoreError::InvalidArgument { .. }))
}

#[test]
fn signers_refuse_bad_input_as_invalid_arguments() {
    let vectors = Vectors::load("membership/membership-ops-v1.json");
    let admin = vectors.seeds["N1"].clone();
    let revoke = RevokeRequest {
        constellation: vectors.constellation.clone(),
        parents: vec![vectors.ops["grant"].op_id.clone()],
        subject: vectors.publics["N3"].clone(),
        reason: None,
        ts_ms: 0,
    };
    assert!(sign_revoke(admin.clone(), revoke.clone()).is_ok());
    assert!(invalid(sign_revoke(
        admin.clone(),
        RevokeRequest {
            reason: Some("x".repeat(257)),
            ..revoke.clone()
        }
    )));
    assert!(invalid(sign_revoke(
        admin.clone(),
        RevokeRequest {
            subject: "not a node".into(),
            ..revoke.clone()
        }
    )));
    assert!(invalid(sign_revoke(
        admin.clone(),
        RevokeRequest {
            parents: vec!["00".into()],
            ..revoke.clone()
        }
    )));
    assert!(invalid(sign_revoke(vec![1; 31], revoke.clone())));

    let grant = GrantRequest {
        constellation: vectors.constellation.clone(),
        parents: revoke.parents.clone(),
        subject: vectors.publics["N2"].clone(),
        caps_add: vec!["Admin".into()],
        caps_remove: Vec::new(),
        ts_ms: 0,
    };
    assert!(invalid(sign_grant(admin.clone(), grant)));

    let rotate = RotateRequest {
        constellation: vectors.constellation.clone(),
        parents: revoke.parents,
        ts_ms: 0,
    };
    assert!(invalid(sign_rotate(
        admin.clone(),
        vec![4; 31],
        rotate.clone()
    )));
    assert!(invalid(sign_rotate(
        admin,
        vec![4; 32],
        RotateRequest {
            constellation: "beef".into(),
            ..rotate
        }
    )));
}
