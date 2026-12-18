//! catalog-v1 §6.5: the shell-state v1 and pins v1 wire over the shell document, from the shared
//! `shell/v1_wire.json` fixture the Kotlin host also runs against both of its backends, plus the
//! limits and the secrets check the writer keeps.

mod common;

use automerge::AutoCommit;
use common::{doc, fixture_path, node};
use core_catalog::shell_v1::{self, Asker, PinsRequest, Proposal, Refusal};
use core_catalog::write::{self, Genesis};
use core_catalog::{CatalogError, DocClass};
use serde_json::{Value, json};

fn fixture() -> Value {
    let text = std::fs::read_to_string(fixture_path("shell/v1_wire.json")).expect("fixture");
    serde_json::from_str(&text).expect("json")
}

fn shell_doc() -> AutoCommit {
    let mut d = doc(1);
    write::genesis(
        &mut d,
        DocClass::Shell,
        &Genesis {
            constellation_id: "c".repeat(64),
            created_at_ms: 0,
            agent_id: None,
            name: None,
        },
    )
    .expect("genesis");
    d.commit();
    d
}

fn asker(client: &str) -> Asker {
    Asker {
        node_id: node(1).to_hex(),
        client_id: client.to_owned(),
        at_ms: 1_700_000_000_000,
    }
}

/// The step's answer as the fixture writes it: `{error}` or `{changed, document}` without clocks.
fn answer(result: Result<(Value, bool), CatalogError>) -> Value {
    match result {
        Ok((mut document, changed)) => {
            if let Some(entries) = document.get_mut("entries").and_then(Value::as_object_mut) {
                for entry in entries.values_mut() {
                    entry
                        .as_object_mut()
                        .expect("entry")
                        .remove("updated_at_ms");
                }
            }
            json!({ "changed": changed, "document": document })
        }
        Err(error) => {
            let refusal =
                Refusal::of(&error).unwrap_or_else(|| panic!("not a v1 refusal: {error}"));
            json!({ "error": refusal.code() })
        }
    }
}

fn run(d: &mut AutoCommit, step: &Value) -> Value {
    let params = step["params"].clone();
    let result = match step["op"].as_str() {
        Some("propose") => match serde_json::from_value::<Proposal>(params) {
            Ok(proposal) => shell_v1::propose(
                d,
                &proposal,
                &asker(step["client_id"].as_str().expect("client")),
            ),
            Err(_) => Err(CatalogError::Schema("shell v1: invalid_request".into())),
        },
        Some("set_pins") => match serde_json::from_value::<PinsRequest>(params) {
            Ok(request) => shell_v1::set_pins(d, &request, &asker("endpoint-a")),
            Err(_) => Err(CatalogError::Schema("shell v1: invalid_request".into())),
        },
        other => panic!("unknown op {other:?}"),
    };
    d.commit();
    answer(result)
}

#[test]
fn every_fixture_step_answers_as_the_v1_wire() {
    let fixture = fixture();
    let mut d = shell_doc();
    let answers: Vec<(String, Value)> = fixture["steps"]
        .as_array()
        .expect("steps")
        .iter()
        .map(|step| {
            (
                step["name"].as_str().expect("name").to_owned(),
                run(&mut d, step),
            )
        })
        .collect();
    let expected: Vec<(String, Value)> = fixture["steps"]
        .as_array()
        .expect("steps")
        .iter()
        .map(|step| {
            (
                step["name"].as_str().expect("name").to_owned(),
                step["expect"].clone(),
            )
        })
        .collect();
    assert_eq!(answers, expected);
}

#[test]
fn the_limits_match_the_v1_wire() {
    let limits = &fixture()["limits"];
    let ours = json!({
        "maxEntries": shell_v1::MAX_ENTRIES, "maxDocumentBytes": shell_v1::MAX_DOCUMENT_BYTES,
        "maxValueBytes": shell_v1::MAX_VALUE_BYTES, "maxChanges": shell_v1::MAX_CHANGES,
        "maxKeyChars": shell_v1::MAX_KEY_CHARS, "maxPins": shell_v1::MAX_PINS,
        "maxAgentIdChars": shell_v1::MAX_AGENT_ID_CHARS,
    });
    assert_eq!(&ours, limits);
    assert_eq!(json!(shell_v1::KEY_NAMESPACES), fixture()["keyNamespaces"]);
}

/// Over 512 entries, or a document over 256 KiB, refuses `too_large` and writes nothing.
#[test]
fn the_entry_and_document_caps_refuse_too_large_and_write_nothing() {
    let mut d = shell_doc();
    let fill = |from: usize, count: usize, value: &str| Proposal {
        changes: (from..from + count)
            .map(|i| shell_v1::Change {
                key: format!("composer_draft.c{i}"),
                value: Some(json!(value)),
                expected_revision: 0,
            })
            .collect(),
    };
    for batch in 0..8 {
        shell_v1::propose(&mut d, &fill(batch * 64, 64, "x"), &asker("e")).expect("fill");
    }
    let over_count = shell_v1::propose(&mut d, &fill(512, 1, "x"), &asker("e"));
    let mut big = shell_doc();
    let wide = "y".repeat(8000);
    let mut over_bytes = Ok((Value::Null, false));
    for batch in 0..40 {
        over_bytes = shell_v1::propose(&mut big, &fill(batch * 2, 2, &wide), &asker("e"));
        if over_bytes.is_err() {
            break;
        }
    }
    let codes = [over_count, over_bytes].map(|r| r.err().and_then(|e| Refusal::of(&e)));
    assert_eq!(codes, [Some(Refusal::TooLarge), Some(Refusal::TooLarge)]);
}

/// A secret-shaped value in an allowed key is refused by the catalog's check, and nothing is written.
#[test]
fn a_secret_value_is_refused_and_the_revision_stays() {
    let mut d = shell_doc();
    let proposal = Proposal {
        changes: vec![shell_v1::Change {
            key: "composer_draft.c1".into(),
            value: Some(json!("my key is sk-abcdefghijklmnop")),
            expected_revision: 0,
        }],
    };
    let refused = shell_v1::propose(&mut d, &proposal, &asker("e"));
    let after = shell_v1::shell_state_document(&shell_view(&d));
    assert_eq!(
        (
            matches!(refused, Err(CatalogError::Refused { .. })),
            after["document_revision"].clone()
        ),
        (true, json!(0))
    );
}

fn shell_view(d: &AutoCommit) -> core_catalog::view::ShellView {
    let root = core_catalog::canonical::canonical_view(d);
    match core_catalog::view(
        DocClass::Shell,
        &root,
        &core_catalog::ViewContext::default(),
    ) {
        core_catalog::CatalogView::Shell(view) => view,
        other => panic!("not a shell view: {other:?}"),
    }
}

/// catalog-v1 §4: only the genesis node may write the shell document; another member with
/// `catalog.write` reads it, and keeps write access to the other catalog classes.
#[test]
fn the_shell_has_one_writer_and_every_other_member_reads_it() {
    use core_catalog::{Access, CatalogPolicy, DocPolicy};
    use core_membership::Preset;
    use core_store::{CatalogDoc, DocState};
    let shell = common::fixture_doc_id("shell-writer");
    let agent = common::fixture_doc_id("agent-writer");
    let members =
        common::Constellation::new(&[(2, Preset::DesktopNode)], common::fixture_doc_id("root"));
    let registry =
        [(shell, DocClass::Shell), (agent, DocClass::Agent)].map(|(doc_id, class)| CatalogDoc {
            doc_id,
            class: class.as_str().to_owned(),
            agent_id: None,
            state: DocState::Live,
            registered_at_ms: 0,
        });
    let policy = CatalogPolicy::new(members.view, &registry, std::collections::BTreeMap::new());
    let access = [(1, shell), (2, shell), (2, agent)].map(|(n, doc)| policy.may(&node(n), &doc));
    assert_eq!(access, [Access::Write, Access::Read, Access::Write]);
}
