//! `node.info` v1 (the shape the Kotlin node writes, `docs/reference/contracts/node.info/info-v1.md`
//! on the N7 work) and the I6 runtime parity string.

use core_log::allowlist::STORE_FORMAT;
use core_log::hashes::sha256;
use core_membership::{Capability, MembershipView};
use core_placement::NodeClass;
use core_placement::parity::UNKNOWN;
use core_proto::NodeId;
use serde::{Deserialize, Serialize};

use crate::host::RuntimeInfo;

/// The node.info schema this build writes.
pub const NODE_INFO_SCHEMA: u32 = 1;

/// `store_format {major, minor}`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct StoreFormat {
    /// A different major blocks `execute` and `store`.
    pub major: u64,
    /// Additive revisions.
    pub minor: u64,
}

/// `runtime_patches`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct RuntimePatches {
    /// `boot_line` for server output, `status_file` for a saved summary, or `unknown` without counts.
    pub source: String,
    /// Patches applied, or null.
    pub applied: Option<u32>,
    /// Patches skipped, or null.
    pub skipped: Option<u32>,
    /// SHA-256 of the sorted patch-id list, or null.
    pub patch_ids_sha256: Option<String>,
}

/// The `node.info` result, every field present.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeInfo {
    /// The schema.
    pub schema: u32,
    /// `windows`, `linux`, `macos`, `android`, `ios` or `unknown`.
    pub os: String,
    /// The Baken build, or `unknown`.
    pub app_version: String,
    /// letta-code's version, or `unknown`.
    pub letta_code_version: String,
    /// The agent store layout this node writes.
    pub store_format: StoreFormat,
    /// Any of `ui`, `catalog`, `approve`, `execute`, `store`, `always-on`.
    pub capabilities: Vec<String>,
    /// Model handles the runtime offers.
    pub models: Vec<String>,
    /// The runtime patch set.
    pub runtime_patches: RuntimePatches,
}

/// The OS family node.info reports.
#[must_use]
pub const fn os_family() -> &'static str {
    match std::env::consts::OS.as_bytes() {
        b"windows" => "windows",
        b"linux" => "linux",
        b"macos" => "macos",
        b"android" => "android",
        b"ios" => "ios",
        _ => "unknown",
    }
}

/// SHA-256 (hex) of the sorted patch ids, one per line.
#[must_use]
pub fn patch_ids_sha256(ids: &[String]) -> String {
    let mut sorted = ids.to_vec();
    sorted.sort();
    hex::encode(sha256(sorted.join("\n").as_bytes()))
}

/// The patch-set digest the host lets the node see (runtime-host-v1 N-21): the digest of the patch
/// ids when the host reports them, else the boot summary's `ids_sha256` (the loader hashes the
/// same sorted list), else none.
#[must_use]
pub fn patch_digest(runtime: &RuntimeInfo) -> Option<String> {
    runtime
        .patch_ids
        .as_deref()
        .map(patch_ids_sha256)
        .or_else(|| runtime.patch_ids_sha256.clone())
}

/// I6 parity (E7, node-v1 N-21): `letta-code@<version>+lcp:<sha256 of the sorted patch-id list>`,
/// with `unknown` for what the host cannot see (no version or a blank one, no patch ids or digest). Such
/// a parity matches nothing ([`core_placement::parity`]).
#[must_use]
pub fn runtime_parity(runtime: &RuntimeInfo) -> String {
    format!(
        "letta-code@{}+lcp:{}",
        runtime
            .letta_code_version
            .as_deref()
            .filter(|version| !version.trim().is_empty())
            .unwrap_or(UNKNOWN),
        patch_digest(runtime).unwrap_or_else(|| UNKNOWN.to_owned())
    )
}

/// Reduces a free-text value to a version-like token (no host names or paths).
fn token(value: Option<&str>) -> String {
    value
        .map(|v| {
            v.split_whitespace()
                .next()
                .unwrap_or_default()
                .chars()
                .filter(|c| c.is_ascii_alphanumeric() || ".-+_".contains(*c))
                .take(64)
                .collect::<String>()
        })
        .filter(|v| !v.is_empty())
        .unwrap_or_else(|| "unknown".to_owned())
}

/// Builds node.info for `node`.
#[must_use]
pub fn node_info(
    node: &NodeId,
    view: Option<&MembershipView>,
    class: NodeClass,
    app_version: &str,
    runtime: &RuntimeInfo,
) -> NodeInfo {
    let mut capabilities = Vec::new();
    if let Some(view) = view {
        for (capability, name) in [
            (Capability::UI, "ui"),
            (Capability::CATALOG, "catalog"),
            (Capability::APPROVE, "approve"),
            (Capability::NODE_EXECUTE, "execute"),
            (Capability::STORE, "store"),
        ] {
            if view.has_capability(node, capability) {
                capabilities.push(name.to_owned());
            }
        }
    }
    if class == NodeClass::AlwaysOn {
        capabilities.push("always-on".to_owned());
    }
    NodeInfo {
        schema: NODE_INFO_SCHEMA,
        os: os_family().to_owned(),
        app_version: token(Some(app_version)),
        letta_code_version: token(runtime.letta_code_version.as_deref()),
        store_format: StoreFormat {
            major: STORE_FORMAT,
            minor: 0,
        },
        capabilities,
        models: runtime.models.clone(),
        runtime_patches: match runtime.patches_applied {
            Some((applied, skipped)) => RuntimePatches {
                source: if runtime.patches_from_file {
                    "status_file"
                } else {
                    "boot_line"
                }
                .to_owned(),
                applied: Some(applied),
                skipped: Some(skipped),
                patch_ids_sha256: patch_digest(runtime),
            },
            None => RuntimePatches {
                source: "unknown".to_owned(),
                applied: None,
                skipped: None,
                patch_ids_sha256: None,
            },
        },
    }
}

#[cfg(test)]
mod tests {
    use core_placement::parity::is_known;

    use super::*;

    #[test]
    fn parity_and_shape() {
        let runtime = RuntimeInfo {
            letta_code_version: Some("0.34.70".into()),
            patch_ids: Some(vec!["lcp-b".into(), "lcp-a".into()]),
            patches_applied: Some((40, 0)),
            models: vec!["profile/main".into()],
            patch_ids_sha256: None,
            patches_from_file: false,
        };
        let parity = runtime_parity(&runtime);
        assert!(parity.starts_with("letta-code@0.34.70+lcp:"));
        assert_eq!(
            patch_ids_sha256(&["lcp-a".into(), "lcp-b".into()]),
            patch_ids_sha256(&["lcp-b".into(), "lcp-a".into()])
        );
        let info = node_info(
            &NodeId::from_bytes([1; 32]),
            None,
            NodeClass::AlwaysOn,
            "1.2.3 (C:\\x)",
            &runtime,
        );
        let json = serde_json::to_value(&info).expect("json");
        for key in [
            "schema",
            "os",
            "app_version",
            "letta_code_version",
            "store_format",
            "capabilities",
            "models",
            "runtime_patches",
        ] {
            assert!(json.get(key).is_some(), "{key}");
        }
        assert_eq!(json["app_version"], "1.2.3");
        assert_eq!(json["store_format"]["major"], 1);
        assert_eq!(json["runtime_patches"]["source"], "boot_line");
        assert_eq!(json["capabilities"][0], "always-on");
        let unknown = node_info(
            &NodeId::from_bytes([1; 32]),
            None,
            NodeClass::Desktop,
            "",
            &RuntimeInfo::default(),
        );
        assert_eq!(unknown.letta_code_version, "unknown");
        assert_eq!(unknown.runtime_patches.applied, None);
        assert_eq!(
            runtime_parity(&RuntimeInfo::default()),
            "letta-code@unknown+lcp:unknown"
        );
    }

    #[test]
    fn a_bundled_status_file_reports_its_source_without_implying_execution() {
        let mut runtime = RuntimeInfo {
            patches_from_file: true,
            patches_applied: Some((46, 0)),
            patch_ids_sha256: Some("ab".repeat(32)),
            ..RuntimeInfo::default()
        };
        let describe = |runtime: &RuntimeInfo| {
            node_info(
                &NodeId::from_bytes([1; 32]),
                None,
                NodeClass::Phone,
                "1",
                runtime,
            )
        };
        let info = describe(&runtime);
        assert_eq!(info.runtime_patches.source, "status_file");
        assert_eq!(info.runtime_patches.applied, Some(46));
        assert_eq!(info.runtime_patches.skipped, Some(0));
        assert_eq!(
            info.runtime_patches.patch_ids_sha256,
            runtime.patch_ids_sha256
        );
        assert_eq!(info.letta_code_version, "unknown");
        assert!(info.models.is_empty());
        assert!(info.capabilities.is_empty());
        assert!(!is_known(&runtime_parity(&runtime)));
        runtime.patches_applied = None;
        let absent = describe(&runtime).runtime_patches;
        assert_eq!(absent.source, "unknown");
        assert_eq!(absent.patch_ids_sha256, None);
    }

    #[test]
    fn a_runtime_the_host_cannot_see_has_an_unknown_parity() {
        let seen = RuntimeInfo {
            letta_code_version: Some("0.34.70".into()),
            patch_ids: Some(Vec::new()),
            ..RuntimeInfo::default()
        };
        assert!(
            is_known(&runtime_parity(&seen)),
            "no patches is a known set"
        );
        for unseen in [
            RuntimeInfo::default(),
            RuntimeInfo {
                letta_code_version: Some("0.34.70".into()),
                ..RuntimeInfo::default()
            },
            RuntimeInfo {
                letta_code_version: Some("  ".into()),
                ..seen.clone()
            },
        ] {
            let parity = runtime_parity(&unseen);
            assert!(!is_known(&parity), "{parity}");
        }
    }
}
