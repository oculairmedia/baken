//! The runtime host: how a node supervises letta-code. Kotlin implements it on phones and the
//! desktop app; a Rust process supervisor can implement it on headless nodes. The node never talks
//! to letta-code's internals: it starts and stops the runtime for an agent, asks it to quiesce and
//! to confirm it is settled before a checkpoint, and reads its files through the projection
//! (runtime-host-v1).

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::time::Duration;

use async_trait::async_trait;
use core_proto::AgentId;
use core_store::BindingKey;
use thiserror::Error;

/// Where letta-code's App Server listens for this node's shells.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AppServerEndpoint {
    /// The App Server URL (for example `ws://127.0.0.1:8283`).
    pub url: String,
}

/// What the runtime is, for node.info and I6 parity.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct RuntimeInfo {
    /// letta-code's version, or `None` before the App Server reported it.
    pub letta_code_version: Option<String>,
    /// The lcp runtime patch ids applied, when the host can see them.
    pub patch_ids: Option<Vec<String>>,
    /// `lcp-patches applied=N skipped=M`, when the host read the boot line.
    pub patches_applied: Option<(u32, u32)>,
    /// The model handles `model.list` shows by default.
    pub models: Vec<String>,
    /// The boot summary's `ids_sha256`, for a host that sees the loader's digest but not the ids.
    pub patch_ids_sha256: Option<String>,
    /// True when the host read the patch summary from a status file instead of server output.
    pub patches_from_file: bool,
}

/// Starting the runtime for one agent.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AgentRuntime {
    /// The agent (the tree agent; its subagents run in the same runtime).
    pub agent_id: AgentId,
    /// The letta-code local backend directory (`LETTA_LOCAL_BACKEND_DIR`).
    pub backend_dir: PathBuf,
    /// The node's hooks directory for memfs (`core.hooksPath`, I3).
    pub hooks_dir: PathBuf,
    /// Node-local environment from the bindings (I2, I5): never replicated. Built by
    /// [`runtime_env`] (runtime-host-v1 RH-12).
    pub env: BTreeMap<String, String>,
}

/// The variable naming letta-code's local backend directory.
pub const ENV_BACKEND_DIR: &str = "LETTA_LOCAL_BACKEND_DIR";
/// The variable carrying the node's model-profile bindings in letta-code's bindings-file format.
pub const ENV_MODEL_PROFILE_BINDINGS: &str = "BAKEN_MODEL_PROFILE_BINDINGS";
/// The variable carrying the node's workspace paths by workspace id.
pub const ENV_WORKSPACE_PATHS: &str = "BAKEN_WORKSPACE_PATHS";

const PROFILE_PREFIX: &str = "profile/";

/// The environment the runtime must have to serve an agent on this node (runtime-host-v1 RH-12):
/// the backend directory always, and the model-profile and workspace bindings as compact JSON
/// objects with sorted keys when there are any. The hooks directory travels as
/// [`AgentRuntime::hooks_dir`].
#[must_use]
pub fn runtime_env(
    backend_dir: &Path,
    bindings: &[(BindingKey, String)],
) -> BTreeMap<String, String> {
    let mut profiles = BTreeMap::new();
    let mut workspaces = BTreeMap::new();
    for (key, value) in bindings {
        match key {
            BindingKey::ModelProfile(name) => {
                let id = name.strip_prefix(PROFILE_PREFIX).unwrap_or(name);
                profiles.insert(id.to_owned(), serde_json::json!({ "handle": value }));
            }
            BindingKey::WorkspacePath(id) => {
                workspaces.insert(id.clone(), serde_json::Value::String(value.clone()));
            }
            BindingKey::HooksDir => {}
        }
    }
    let mut env = BTreeMap::from([(
        ENV_BACKEND_DIR.to_owned(),
        backend_dir.to_string_lossy().into_owned(),
    )]);
    expose_bindings(&mut env, ENV_MODEL_PROFILE_BINDINGS, profiles);
    expose_bindings(&mut env, ENV_WORKSPACE_PATHS, workspaces);
    env
}

fn expose_bindings(
    env: &mut BTreeMap<String, String>,
    name: &str,
    entries: BTreeMap<String, serde_json::Value>,
) {
    if !entries.is_empty() {
        env.insert(
            name.to_owned(),
            serde_json::Value::Object(entries.into_iter().collect()).to_string(),
        );
    }
}

/// The outcome of a quiesce request.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Quiesce {
    /// No turn is running and none will start (the gate is shut).
    Idle,
    /// A turn is still running when the timeout passed.
    Busy,
}

/// A runtime host call failed.
#[derive(Clone, Debug, Error, PartialEq, Eq)]
pub enum RuntimeError {
    /// The runtime is not running for this agent.
    #[error("not running")]
    NotRunning,
    /// The runtime failed.
    #[error("runtime: {0}")]
    Failed(String),
}

/// Supervises letta-code for a node.
#[async_trait]
pub trait RuntimeHost: Send + Sync + 'static {
    /// The runtime's version, patch set and models.
    fn info(&self) -> RuntimeInfo;

    /// Starts (or attaches to) the runtime for an agent the node now holds, after its store was
    /// materialized. Returns the App Server endpoint.
    ///
    /// # Errors
    ///
    /// [`RuntimeError`] when it cannot start.
    async fn start(&self, spec: &AgentRuntime) -> Result<AppServerEndpoint, RuntimeError>;

    /// Stops the runtime for an agent the node no longer holds.
    ///
    /// # Errors
    ///
    /// [`RuntimeError`].
    async fn stop(&self, agent: &AgentId) -> Result<(), RuntimeError>;

    /// Waits up to `timeout` for the agent's in-flight turn to finish (the node already refuses new
    /// input).
    ///
    /// # Errors
    ///
    /// [`RuntimeError`].
    async fn quiesce(&self, agent: &AgentId, timeout: Duration) -> Result<Quiesce, RuntimeError>;

    /// Confirms the runtime has nothing left to write for the agent, so the next export is
    /// complete (runtime-host-v1 RH-7a): letta-code 0.34.x has no flush command and writes its
    /// files while a turn runs, so a host fails this while any turn of the agent is in flight.
    ///
    /// # Errors
    ///
    /// [`RuntimeError`], when a turn is in flight or the host cannot tell.
    async fn checkpoint(&self, agent: &AgentId) -> Result<(), RuntimeError>;

    /// Aborts the agent's in-flight turn (fencing, or "stop the turn and move").
    ///
    /// # Errors
    ///
    /// [`RuntimeError`].
    async fn abort_turn(&self, agent: &AgentId) -> Result<(), RuntimeError>;

    /// The App Server endpoint, while the runtime runs.
    fn endpoint(&self) -> Option<AppServerEndpoint>;
}
