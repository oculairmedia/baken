//! runtime-host-v1's fixture against core-node: the parity string and node.info `runtime_patches`
//! each `runtime_info` row gives (N-21, RH-9), and the exact `AgentRuntime.env` each `runtime_env`
//! row gives (RH-12). The Kotlin side reads the same file.

use std::collections::BTreeMap;
use std::path::Path;

use core_node::host::runtime_env;
use core_node::{RuntimeInfo, node_info, runtime_parity};
use core_placement::NodeClass;
use core_proto::NodeId;
use core_store::BindingKey;
use core_testkit::load_value;
use serde_json::Value;

const FIXTURE: &str = "node/runtime-host-v1.json";

fn rows(section: &str) -> Vec<Value> {
    let fixture = load_value(FIXTURE).expect("runtime-host-v1.json");
    fixture[section].as_array().expect(section).clone()
}

fn text(value: &Value) -> Option<String> {
    value.as_str().map(str::to_owned)
}

fn count(value: &Value) -> Option<u32> {
    value.as_u64().map(|n| u32::try_from(n).expect("count"))
}

fn runtime_info(row: &Value) -> RuntimeInfo {
    let info = &row["runtime_info"];
    RuntimeInfo {
        letta_code_version: text(&info["letta_code_version"]),
        patch_ids: info["patch_ids"]
            .as_array()
            .map(|ids| ids.iter().filter_map(text).collect()),
        patches_applied: count(&info["patches_applied"])
            .map(|applied| (applied, count(&info["patches_skipped"]).unwrap_or(0))),
        models: info["models"]
            .as_array()
            .expect("models")
            .iter()
            .filter_map(text)
            .collect(),
        patch_ids_sha256: text(&info["patch_ids_sha256"]),
        patches_from_file: info["patches_from_file"].as_bool().unwrap_or(false),
    }
}

#[test]
fn every_runtime_info_row_gives_its_parity_and_runtime_patches() {
    let rows = rows("runtime_info");
    assert!(!rows.is_empty());
    for row in rows {
        let name = row["name"].as_str().expect("name");
        let runtime = runtime_info(&row);
        assert_eq!(
            runtime_parity(&runtime),
            row["parity"].as_str().expect("parity"),
            "{name}: parity"
        );
        let info = node_info(
            &NodeId::from_bytes([7; 32]),
            None,
            NodeClass::Desktop,
            "1.0.0",
            &runtime,
        );
        let patches = serde_json::to_value(&info.runtime_patches).expect("json");
        assert_eq!(patches, row["runtime_patches"], "{name}: runtime_patches");
        assert_eq!(
            serde_json::to_value(&info.models).expect("json"),
            row["runtime_info"]["models"],
            "{name}: models"
        );
    }
}

#[test]
fn every_runtime_env_row_gives_the_exact_env() {
    let rows = rows("runtime_env");
    assert!(!rows.is_empty());
    for row in rows {
        let name = row["name"].as_str().expect("name");
        let bindings: Vec<(BindingKey, String)> = row["bindings"]
            .as_array()
            .expect("bindings")
            .iter()
            .map(|b| {
                (
                    BindingKey::decode(b["key"].as_str().expect("key")).expect("binding key"),
                    b["value"].as_str().expect("value").to_owned(),
                )
            })
            .collect();
        let backend = Path::new(row["backend_dir"].as_str().expect("backend_dir"));
        let expected: BTreeMap<String, String> = row["env"]
            .as_object()
            .expect("env")
            .iter()
            .map(|(k, v)| (k.clone(), v.as_str().expect("value").to_owned()))
            .collect();
        assert_eq!(runtime_env(backend, &bindings), expected, "{name}");
    }
}
