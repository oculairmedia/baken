//! A1-9 and A1-11: a move preflights every destination before replacing any file.

use std::fs;
use std::path::Path;

use core_projection::layout::{self, ConversationKey};
use core_projection::materialize::{conflicts, disk_manifest, install};
use core_projection::{Materialized, ProjectionError};

const AGENT: &str = "agent-one";

fn conversation() -> String {
    let dir = ConversationKey::Conversation {
        id: "shared".into(),
    }
    .dir_name();
    format!("conversations/{dir}/conversation.json")
}

fn put(root: &Path, relative: &str, contents: &str) {
    let path = layout::to_native(root, relative);
    fs::create_dir_all(path.parent().expect("parent")).expect("mkdir");
    fs::write(path, contents).expect("write");
}

fn stage(root: &Path) -> Materialized {
    put(root, &layout::agent_record_path(AGENT), "{}");
    put(
        root,
        &conversation(),
        r#"{"agent_id":"agent-one","name":"new"}"#,
    );
    Materialized {
        manifest: disk_manifest(root, |_| true).expect("manifest"),
        ..Materialized::default()
    }
}

#[test]
fn install_refuses_to_replace_another_agents_file() {
    let live = tempfile::tempdir().expect("live");
    let temp = tempfile::tempdir().expect("staging");
    let staged = stage(temp.path());
    let original = r#"{"agentId":"agent-two"}"#;
    put(live.path(), &conversation(), original);
    assert_eq!(
        install(temp.path(), live.path(), &staged),
        Err(ProjectionError::PathConflict(vec![conversation()]))
    );
    assert_eq!(
        fs::read_to_string(live.path().join(conversation())).expect("live record"),
        original
    );
    assert!(!live.path().join(layout::agent_record_path(AGENT)).exists());
    assert_eq!(
        disk_manifest(temp.path(), |_| true).expect("untouched"),
        staged.manifest
    );
}

#[test]
fn install_replaces_the_same_agents_files() {
    let live = tempfile::tempdir().expect("live");
    let temp = tempfile::tempdir().expect("staging");
    let staged = stage(temp.path());
    put(live.path(), &conversation(), r#"{"agent_id":"agent-one"}"#);
    install(temp.path(), live.path(), &staged).expect("install");
    assert_eq!(
        disk_manifest(live.path(), |_| true).expect("installed"),
        staged.manifest
    );
}

#[test]
fn conflicts_lists_only_paths_owned_by_another_agent() {
    let live = tempfile::tempdir().expect("live");
    put(live.path(), &conversation(), r#"{"agent_id":"agent-two"}"#);
    let own = layout::agent_record_path(AGENT);
    let own_settings = layout::settings_paths(AGENT);
    let other_settings = layout::settings_paths("agent-two");
    let record = conversation();
    for other in &other_settings {
        let paths = [own.as_str(), &own_settings[0], other, &record];
        assert_eq!(
            conflicts(live.path(), paths).expect("scan"),
            vec![record.clone(), other.clone()]
        );
    }
}

#[test]
fn foreign_settings_are_refused_even_on_an_empty_backend() {
    let live = tempfile::tempdir().expect("live");
    let temp = tempfile::tempdir().expect("staging");
    let other = &layout::settings_paths("agent-two")[0];
    put(temp.path(), other, "{}");
    let staged = stage(temp.path());
    assert_eq!(
        install(temp.path(), live.path(), &staged),
        Err(ProjectionError::PathConflict(vec![other.clone()]))
    );
    assert!(
        disk_manifest(live.path(), |_| true)
            .expect("empty")
            .is_empty()
    );
}
