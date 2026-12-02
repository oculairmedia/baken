//! catalog-v1 document fixtures (§8.1), loaded back: every committed `docs/<case>.automerge` gives
//! the committed canonical JSON and typed view, a re-save keeps its heads, and no string in it is a
//! host path or a secret. The views also apply the conflict rules of §5.

mod common;

use automerge::AutoCommit;
use common::{Constellation, fixture_doc_id, fixture_path, node, read_json};
use core_catalog::canonical::canonical_view;
use core_catalog::ids::{DocClass, DocUrl};
use core_catalog::secrets;
use core_catalog::view::{ViewContext, view};
use core_log::{DivergenceInputs, Pos};
use core_membership::{MembershipView, Preset};
use core_proto::{AgentId, ConversationId, Epoch};
use core_store::EntryHash;
use serde_json::Value;

const AGENT: &str = "agent-a";

struct Case {
    name: String,
    class: DocClass,
    doc: AutoCommit,
    meta: Value,
    membership: Option<MembershipView>,
}

/// Every case `docs/index.json` lists, loaded from its committed binary. When the meta says the
/// membership comes from the document's ops, the view gets the constellation those ops were signed
/// in.
fn committed() -> Vec<Case> {
    let index = read_json("docs/index.json");
    index["cases"]
        .as_array()
        .expect("cases")
        .iter()
        .map(|entry| {
            let name = entry["case"].as_str().expect("case").to_owned();
            let class = DocClass::parse(entry["class"].as_str().expect("class")).expect("class");
            let bytes = std::fs::read(fixture_path(&format!("docs/{name}.automerge")))
                .unwrap_or_else(|e| panic!("{name}: {e}"));
            let doc = AutoCommit::load(&bytes).expect("loads");
            let meta = read_json(&format!("docs/{name}.meta.json"));
            let membership = (meta["context"]["membershipFromDocOps"] == true).then(|| {
                Constellation::new(
                    &[(2, Preset::DesktopNode)],
                    fixture_doc_id("genesis_constellation"),
                )
                .view
            });
            Case {
                name,
                class,
                doc,
                meta,
                membership,
            }
        })
        .collect()
}

fn inputs() -> DivergenceInputs {
    let epoch = |n: u64, k: u8| Epoch {
        n,
        claimant: node(k),
    };
    DivergenceInputs {
        log_id: core_log::hashes::log_id(&AgentId::new(AGENT)),
        agent_id: AgentId::new(AGENT),
        fork_epoch: epoch(1, 1),
        fork: Pos {
            seq: 4,
            hash: EntryHash::from_bytes([4; 32]),
        },
        competing: [
            EntryHash::from_bytes([5; 32]),
            EntryHash::from_bytes([6; 32]),
        ],
        stranded_epoch: epoch(2, 2),
        winning_epoch: epoch(2, 3),
        equivocation: false,
    }
}

fn heads_hex(doc: &mut AutoCommit) -> Vec<String> {
    let mut heads: Vec<String> = doc.get_heads().iter().map(ToString::to_string).collect();
    heads.sort();
    heads
}

#[test]
fn committed_documents_load_back_with_their_canonical_json_and_view() {
    let cases = committed();
    assert!(!cases.is_empty());
    for mut case in cases {
        let name = case.name.clone();
        let ctx = ViewContext {
            membership: case.membership.as_ref(),
            placement_hwm: None,
        };
        let canonical = canonical_view(&case.doc);
        assert_eq!(canonical, read_json(&format!("docs/{name}.json")), "{name}");
        assert_eq!(case.meta["class"], case.class.as_str(), "{name}");
        assert_eq!(
            case.meta["documentId"],
            DocUrl::new(fixture_doc_id(&name)).bs58(),
            "{name}"
        );
        assert_eq!(
            serde_json::to_value(heads_hex(&mut case.doc)).expect("json"),
            case.meta["heads"],
            "{name}"
        );
        let mut resaved = AutoCommit::load(&case.doc.save()).expect("reloads");
        assert_eq!(heads_hex(&mut resaved), heads_hex(&mut case.doc), "{name}");
        let typed = view(case.class, &canonical, &ctx);
        assert_eq!(
            serde_json::to_value(&typed).expect("json"),
            case.meta["expectedView"],
            "{name}"
        );
        assert_eq!(
            serde_json::to_value(typed.violations()).expect("json"),
            case.meta["expectedViolations"],
            "{name}"
        );

        // M3 acceptance: no host path and no secret anywhere in a catalog document.
        let findings = secrets::scan(&canonical);
        assert!(findings.is_empty(), "{name}: {findings:?}");
    }
}

#[test]
fn the_views_apply_the_conflict_rules() {
    let cases = committed();
    let get = |name: &str| {
        let case = cases.iter().find(|c| c.name == name).expect("case");
        let ctx = ViewContext {
            membership: case.membership.as_ref(),
            placement_hwm: None,
        };
        serde_json::to_value(view(case.class, &canonical_view(&case.doc), &ctx)).expect("json")
    };
    let tree = get("agent_tree");
    let nodes = &tree["conversations"];
    assert_eq!(nodes.as_object().expect("nodes").len(), 7);
    assert_eq!(nodes["conv-sub"]["status"], "done");
    let divergence_id =
        core_log::hashes::uuid_text(&inputs().catalog_node_id(&ConversationId::new("conv-root")));
    assert_eq!(nodes[&divergence_id]["kind"], "divergence");
    assert_eq!(nodes[&divergence_id]["resolution"]["state"], "open");

    let memdiv = get("memory_divergence");
    let record = memdiv["memoryDivergences"]
        .as_object()
        .expect("records")
        .values()
        .next()
        .expect("one");
    assert_eq!(
        record["memfsBranch"],
        format!("divergence/2-{}/main", &node(2).to_hex()[..8])
    );

    assert_eq!(get("placement_verified")["placement"]["verified"], true);
    assert_eq!(get("placement_forged")["placement"]["verified"], false);
    let conflict = get("placement_conflict");
    assert_eq!(
        conflict["placement"]["epochN"], 2,
        "the higher verified epoch wins"
    );

    let races = get("shell_races");
    assert_eq!(races["docRev"], 2, "counters sum across writers");
    assert_eq!(races["pins"][0]["agentId"], AGENT, "pin beats unpin");
    assert!(
        races["archived"].get("conv-x").is_some(),
        "archive beats unarchive"
    );
    assert_eq!(
        get("shell_pin_cap")["pins"].as_array().expect("pins").len(),
        200
    );

    let dir = get("constellation_docurl_conflict");
    assert_eq!(
        dir["agents"][AGENT]["docUrl"],
        DocUrl::new(core_store::DocId::from_bytes([0x10; 16])).to_string()
    );
    let roster = get("constellation_members");
    assert!(roster["violations"].to_string().contains("unverified_op"));
    assert!(
        roster["violations"]
            .to_string()
            .contains("stale_member_row")
    );
    assert_eq!(roster["membershipOps"].as_object().expect("ops").len(), 2);

    let future = get("forward_compat");
    assert_eq!(future["header"]["writable"], false);
    assert_eq!(future["conversations"]["conv-fork"]["kind"], "unknown");
    assert_eq!(get("unknown_major")["status"], "unavailable");

    let union = get("container_union");
    assert_eq!(union["conversations"].as_object().expect("nodes").len(), 2);
    assert!(
        get("container_deleted")["violations"]
            .to_string()
            .contains("missing_container")
    );
    assert_eq!(
        get("container_repaired")["conversations"]
            .as_object()
            .expect("nodes")
            .len(),
        7
    );

    let cyclic = get("cycle_orphan");
    assert!(cyclic["conversations"]["conv-a"]["parentId"].is_null());
    assert_eq!(cyclic["conversations"]["conv-c"]["orphan"], true);

    let old = get("rollover_old");
    assert!(old["header"]["supersededBy"].is_string());
    let new = get("rollover_new");
    let conversations = new["conversations"].as_object().expect("nodes");
    assert!(
        conversations.contains_key("conv-late"),
        "the sweep copied the late node"
    );
    assert!(
        !conversations.contains_key("conv-1"),
        "deleted leaves fold into tombstones"
    );
    let deleted = new["deleted"].as_object().expect("deleted");
    assert!(deleted.contains_key("conv-1") && deleted.contains_key("conv-2"));
    assert!(!deleted.contains_key("conv-3") && !deleted.contains_key("conv-ancient"));
}
