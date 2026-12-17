use super::{
    AGENT, AutoCommit, ConversationId, DAY, DocClass, NOW, ViewContext, actor, canonical_view,
    genesis_doc, inputs, node, placement_copy, rollover, view, write,
};
use automerge::transaction::Transactable;
use core_catalog::model::NewNode;
use core_catalog::view::CatalogView;

fn fork(name: &str) -> NewNode {
    write::divergence_node(
        &inputs(),
        &ConversationId::new(name),
        None,
        (NOW, &node(3).to_hex()),
    )
}

fn roll(doc: &AutoCommit, writer: u8, at: i64) -> AutoCommit {
    rollover::successor(DocClass::Agent, doc, actor(writer), at).expect("rollover")
}

fn legacy() -> AutoCommit {
    let mut original = genesis_doc(DocClass::Agent, 1);
    write::put_placement(&mut original, &placement_copy(2, 3, false)).expect("placement");
    let leaf = fork("leaf");
    write::put_node(&mut original, &leaf).expect("recorded fork");
    let expired = NOW - rollover::TOMBSTONE_KEEP_MS;
    write::set_node_field(&mut original, &leaf.id, "deletedAtMs", &expired.into()).expect("delete");
    write::tombstone(&mut original, &fork("unseen").id, expired - DAY).expect("early delete");
    write::tombstone(&mut original, "ordinary", expired - DAY).expect("ordinary");
    write::tombstone(&mut original, "recent", NOW - DAY).expect("recent");
    original.commit();
    original
}

#[test]
fn receipts_outlive_tombstones_and_replay_under_another_writer() {
    let original = legacy();
    let first = roll(&original, 2, NOW);
    let root = canonical_view(&first);
    assert_eq!(root["v"], 2);
    // The published minor-1 writer gate compares the header with this ceiling.
    assert!(root["v"].as_i64().expect("minor") > core_catalog::view::KNOWN_MINOR);
    assert_eq!(root["deleted"], serde_json::json!({"recent": NOW - DAY}));
    assert_eq!(root["deletedForks"].as_object().expect("receipts").len(), 2);
    let mut second = roll(&first, 3, NOW + 365 * DAY);
    let mut remote = AutoCommit::load(&second.save()).expect("another replica");
    let newer = placement_copy(3, 4, false);
    write::advance_placement(&mut remote, &newer).expect("advance");
    let epoch = newer.verify(AGENT).expect("epoch");
    let retired = [fork("leaf"), fork("unseen")];
    let heads = remote.get_heads();
    write::insert_divergences(&mut remote, AGENT, epoch, &retired).expect("ignore retired");
    assert_eq!(remote.get_heads(), heads);
    let fresh = fork("new");
    write::insert_divergences(&mut remote, AGENT, epoch, std::slice::from_ref(&fresh))
        .expect("new");
    let after = canonical_view(&remote);
    let rows = after["conversations"].as_object().expect("tree");
    assert_eq!(rows.len(), 1);
    assert!(rows.contains_key(&fresh.id));
    assert_eq!(after["deletedForks"], root["deletedForks"]);
}

#[test]
fn late_sweep_cannot_restore_a_retired_id() {
    let mut original = legacy();
    let at = original.get_heads();
    let mut new = roll(&original, 2, NOW);
    write::put_node(&mut original, &fork("unseen")).expect("late projection on old copy");
    original.commit();
    assert_eq!(
        rollover::sweep(DocClass::Agent, &original, &at, &mut new).expect("sweep"),
        0
    );
    assert!(write::put_node(&mut new, &fork("leaf")).is_err());
    assert!(
        canonical_view(&new)["conversations"]
            .as_object()
            .expect("tree")
            .is_empty()
    );
}

fn writable(doc: &AutoCommit) -> bool {
    let ctx = ViewContext {
        membership: None,
        placement_hwm: None,
    };
    let CatalogView::Agent(agent) = view(DocClass::Agent, &canonical_view(doc), &ctx) else {
        panic!("the known major stays readable");
    };
    agent.header.writable
}

#[test]
fn legacy_documents_keep_their_bytes_and_heads() {
    let mut doc = legacy();
    let bytes = doc.save();
    let heads = doc.get_heads();
    let mut loaded = AutoCommit::load(&bytes).expect("legacy");
    assert!(writable(&loaded));
    write::ensure_live(&loaded).expect("legacy edits remain compatible");
    assert!(writable(&roll(&loaded, 2, NOW)));
    assert_eq!(loaded.get_heads(), heads);
    assert_eq!(loaded.save(), bytes);
    assert!(canonical_view(&loaded).get("deletedForks").is_none());
}

#[test]
fn an_unknown_or_damaged_minor_is_read_only_even_for_rollover_and_repair() {
    for damage in ["future", "missing", "invalid", "downgrade"] {
        let mut doc = roll(&legacy(), 2, NOW);
        match damage {
            "future" => doc.put(automerge::ROOT, "v", 3).expect("future"),
            "missing" => doc.delete(automerge::ROOT, "deletedForks").expect("remove"),
            "invalid" => {
                let ids = write::container(&doc, "deletedForks").expect("ids");
                doc.put(&ids, fork("unseen").id, false)
                    .expect("corrupt flag");
            }
            _ => doc.put(automerge::ROOT, "v", 1).expect("downgrade"),
        }
        let heads = doc.get_heads();
        assert!(!writable(&doc), "{damage}");
        assert!(write::tombstone(&mut doc, "blocked", NOW).is_err());
        assert!(rollover::successor(DocClass::Agent, &doc, actor(4), NOW).is_err());
        assert!(rollover::repair(DocClass::Agent, &mut doc).is_err());
        assert_eq!(doc.get_heads(), heads);
    }
}
