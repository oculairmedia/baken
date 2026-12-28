//! The records and enums that cross the boundary, and their conversions from the core's types.
//! Ids cross as lowercase hex strings, agent ids as their text.

use core_store::BindingKey;
use std::collections::{BTreeMap, HashMap};
use std::net::SocketAddr;

use core_carrier::NodeAddr;
use core_proto::NodeId;

use crate::error::CoreError;

/// What `add_membership_op_at_head` did.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum MembershipHeadInsert {
    /// The op is held now and is the single head.
    Applied,
    /// The op already was the single head, for example after a retry.
    AlreadyApplied,
    /// Another op came first, or the op does not follow the expected head. Nothing changed.
    Conflict,
}

impl From<core_node::membership::HeadInsert> for MembershipHeadInsert {
    fn from(outcome: core_node::membership::HeadInsert) -> Self {
        use core_node::membership::HeadInsert;
        match outcome {
            HeadInsert::Applied => Self::Applied,
            HeadInsert::AlreadyApplied => Self::AlreadyApplied,
            HeadInsert::Conflict => Self::Conflict,
        }
    }
}

/// A node's class, as node.info reports it (failover ranks always-on over desktop over phone).
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum NodeClass {
    /// An always-on node (a server).
    AlwaysOn,
    /// A desktop.
    Desktop,
    /// A phone.
    Phone,
}

impl From<NodeClass> for core_placement::NodeClass {
    fn from(class: NodeClass) -> Self {
        match class {
            NodeClass::AlwaysOn => Self::AlwaysOn,
            NodeClass::Desktop => Self::Desktop,
            NodeClass::Phone => Self::Phone,
        }
    }
}

/// The local provider handle for a replicated model profile.
#[derive(Clone, Debug, uniffi::Record)]
pub struct ModelProfileBinding {
    /// The qualified name, for example profile/default.
    pub profile: String,
    /// A provider handle, never a credential.
    pub handle: String,
}

/// The local directory for a replicated workspace id.
#[derive(Clone, Debug, uniffi::Record)]
pub struct WorkspacePathBinding {
    /// The workspace id.
    pub id: String,
    /// The path on this node.
    pub path: String,
}

/// A complete replacement for the node-local bindings at start (RH-11).
#[derive(Clone, Debug, Default, uniffi::Record)]
pub struct NodeBindings {
    /// Model profiles that can run on this node.
    pub model_profiles: Vec<ModelProfileBinding>,
    /// Workspace directories available here.
    pub workspace_paths: Vec<WorkspacePathBinding>,
    /// Local hooks directory, when configured.
    pub hooks_dir: Option<String>,
}

fn insert_binding(
    result: &mut BTreeMap<BindingKey, String>,
    key: BindingKey,
    value: &str,
) -> Result<(), CoreError> {
    key.encode()
        .map_err(|_| CoreError::invalid("invalid binding name"))?;
    if value.trim().is_empty() || value.contains(char::is_control) {
        return Err(CoreError::invalid("invalid binding value"));
    }
    if result.insert(key, value.to_owned()).is_some() {
        return Err(CoreError::invalid("duplicate binding"));
    }
    Ok(())
}

impl ModelProfileBinding {
    fn is_local_provider(&self) -> bool {
        self.profile
            .strip_prefix("profile/")
            .is_some_and(|id| !id.trim().is_empty())
            && !self.handle.starts_with("profile/")
    }
}

impl NodeBindings {
    pub(crate) fn to_core(&self) -> Result<BTreeMap<BindingKey, String>, CoreError> {
        let mut result = BTreeMap::new();
        for item in &self.model_profiles {
            if !item.is_local_provider() {
                return Err(CoreError::invalid(
                    "expected a profile name and a provider handle",
                ));
            }
            insert_binding(
                &mut result,
                BindingKey::ModelProfile(item.profile.clone()),
                &item.handle,
            )?;
        }
        for item in &self.workspace_paths {
            insert_binding(
                &mut result,
                BindingKey::WorkspacePath(item.id.clone()),
                &item.path,
            )?;
        }
        if let Some(path) = &self.hooks_dir {
            insert_binding(&mut result, BindingKey::HooksDir, path)?;
        }
        Ok(result)
    }
}

/// The canonical position after flushing or checkpointing a held agent.
#[derive(Clone, Debug, uniffi::Record)]
pub struct LogPosition {
    /// Sequence in the agent's log.
    pub seq: u64,
    /// Hash of the signed entry, hex.
    pub hash: String,
}

/// One conversation feed entry. The actor assigns its sequence and maintains the journal index.
#[derive(Clone, Debug, uniffi::Record)]
pub struct FeedAppendRequest {
    /// Conversation whose journal receives this entry.
    pub conversation_id: String,
    /// Turn identifier.
    pub turn: String,
    /// Feed v1 entry kind.
    pub kind: String,
    /// Original JSON bytes.
    pub entry: Vec<u8>,
    /// Earlier cumulative snapshot this entry replaces, when present.
    pub replaces_feed_seq: Option<u64>,
}

impl FeedAppendRequest {
    fn is_well_formed(&self) -> bool {
        let identified = !self.conversation_id.trim().is_empty() && !self.kind.trim().is_empty();
        identified
            && matches!(
                serde_json::from_slice::<serde_json::Value>(&self.entry),
                Ok(serde_json::Value::Object(_))
            )
    }
}

impl TryFrom<FeedAppendRequest> for core_node::FeedEntry {
    type Error = CoreError;

    fn try_from(request: FeedAppendRequest) -> Result<Self, Self::Error> {
        if !request.is_well_formed() {
            return Err(CoreError::invalid(
                "expected a conversation, feed kind and JSON object",
            ));
        }
        Ok(Self {
            conversation_id: core_proto::ConversationId::new(request.conversation_id),
            turn: request.turn,
            kind: request.kind,
            entry: request.entry,
            replaces_feed_seq: request.replaces_feed_seq,
        })
    }
}

/// How a node is set up. The node key is not here: [`crate::PlatformHooks`] supplies it at start.
#[derive(Clone, Debug, uniffi::Record)]
pub struct NodeOptions {
    /// letta-code's local backend directory.
    pub backend_dir: String,
    /// The node's own data directory: its SQLite store (`node.sqlite`), staging and hooks.
    pub data_dir: String,
    /// The node's class.
    pub class: NodeClass,
    /// The Baken build, for node.info.
    pub app_version: String,
    /// Tokio worker threads for the node's runtime (2 on phones, 4 on desktop).
    pub worker_threads: u32,
    /// The constellation id (the genesis op id), hex.
    pub constellation: String,
    /// The membership op envelopes the node holds at start.
    pub membership_ops: Vec<Vec<u8>>,
    /// The agent actors' tick in milliseconds (move deadlines, failover, checkpoints).
    pub tick_ms: u64,
    /// The backend watcher's debounce in milliseconds.
    pub watch_debounce_ms: u64,
    /// Replace the complete binding table at start. Omission preserves stored bindings.
    #[uniffi(default = None)]
    pub bindings: Option<NodeBindings>,
}

/// Where a node can be dialled.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PeerAddress {
    /// The node id, hex.
    pub node_id: String,
    /// Direct socket addresses (`ip:port`), possibly none.
    pub direct: Vec<String>,
    /// A relay URL, if the node has one.
    pub relay: Option<String>,
}

impl PeerAddress {
    pub(crate) fn to_core(&self) -> Result<NodeAddr, CoreError> {
        let mut addr = NodeAddr::new(parse_node_id(&self.node_id)?);
        for direct in &self.direct {
            let socket: SocketAddr = direct
                .parse()
                .map_err(|_| CoreError::invalid(format!("not an ip:port: {direct}")))?;
            addr = addr.with_direct(socket);
        }
        addr.relay.clone_from(&self.relay);
        Ok(addr)
    }

    pub(crate) fn from_core(addr: &NodeAddr) -> Self {
        Self {
            node_id: addr.id.to_hex(),
            direct: addr.direct.iter().map(ToString::to_string).collect(),
            relay: addr.relay.clone(),
        }
    }
}

pub(crate) fn parse_node_id(text: &str) -> Result<NodeId, CoreError> {
    text.parse()
        .map_err(|_| CoreError::invalid(format!("not a node id: {text}")))
}

pub(crate) fn parse_hex32(what: &str, text: &str) -> Result<[u8; 32], CoreError> {
    let bytes = hex::decode(text).map_err(|_| CoreError::invalid(format!("{what} is not hex")))?;
    bytes
        .try_into()
        .map_err(|_| CoreError::invalid(format!("{what} is not 32 bytes")))
}

/// `store_format {major, minor}`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct StoreFormat {
    /// A different major blocks `execute` and `store`.
    pub major: u64,
    /// Additive revisions.
    pub minor: u64,
}

/// `runtime_patches`.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct RuntimePatches {
    /// `boot_line` for server output, `status_file` for a saved summary, or `unknown` without counts.
    pub source: String,
    /// Patches applied, if known.
    pub applied: Option<u32>,
    /// Patches skipped, if known.
    pub skipped: Option<u32>,
    /// SHA-256 of the sorted patch-id list, if known.
    pub patch_ids_sha256: Option<String>,
}

/// A local snapshot for one binding of the core's network endpoint.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct EndpointCounters {
    /// The core endpoint's public node id as lowercase hex.
    pub node_id: String,
    /// A new lowercase, hyphenated UUIDv4 on every successful bind.
    pub startup_id: String,
    /// Cumulative direct and relay datagram bytes submitted by this endpoint.
    pub bytes_sent: u64,
}

impl From<core_carrier::EndpointCounters> for EndpointCounters {
    fn from(counters: core_carrier::EndpointCounters) -> Self {
        Self {
            node_id: counters.node_id.to_hex(),
            startup_id: counters.startup_id,
            bytes_sent: counters.bytes_sent,
        }
    }
}

/// node.info v1's core binding (info-v1 "Core binding"): the core's node id and its Ed25519
/// signature binding that id to one shell endpoint. Hex, lowercase.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct CoreBinding {
    /// The core's node id.
    pub core_node_id: String,
    /// The 64-byte signature as 128 hex characters.
    pub signature: String,
}

impl From<core_node::binding::CoreBinding> for CoreBinding {
    fn from(binding: core_node::binding::CoreBinding) -> Self {
        Self {
            core_node_id: binding.core_node_id.to_hex(),
            signature: hex::encode(binding.signature.as_bytes()),
        }
    }
}

/// Local `node.info` v1 with optional transport accounting.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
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
    /// Available locally for a measured transport. Absent on in-process nodes.
    #[uniffi(default = None)]
    pub endpoint_counters: Option<EndpointCounters>,
}

impl From<core_node::NodeInfo> for NodeInfo {
    fn from(info: core_node::NodeInfo) -> Self {
        Self {
            schema: info.schema,
            os: info.os,
            app_version: info.app_version,
            letta_code_version: info.letta_code_version,
            store_format: StoreFormat {
                major: info.store_format.major,
                minor: info.store_format.minor,
            },
            capabilities: info.capabilities,
            models: info.models,
            runtime_patches: RuntimePatches {
                source: info.runtime_patches.source,
                applied: info.runtime_patches.applied,
                skipped: info.runtime_patches.skipped,
                patch_ids_sha256: info.runtime_patches.patch_ids_sha256,
            },
            endpoint_counters: None,
        }
    }
}

/// A member's status.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum MemberStatus {
    /// An active member.
    Active,
    /// Revoked for good.
    Revoked,
    /// Moved to a new key ([`Member::rotated_to`]).
    Rotated,
}

/// One id the membership log names.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct Member {
    /// The node id, hex.
    pub node_id: String,
    /// Its status.
    pub status: MemberStatus,
    /// The key it rotated to, hex, when rotated.
    pub rotated_to: Option<String>,
    /// Its display name.
    pub name: Option<String>,
    /// Its capabilities (empty unless active).
    pub capabilities: Vec<String>,
}

/// The membership view a node evaluated from the ops it holds. A snapshot: membership is small, so
/// every change delivers the whole view.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct MembershipView {
    /// The constellation id, hex.
    pub constellation: String,
    /// The constellation's display name.
    pub label: Option<String>,
    /// Whether no active admin is left.
    pub locked: bool,
    /// The op DAG heads the view was evaluated at, hex.
    pub heads: Vec<String>,
    /// Every id with a status, ordered by id.
    pub members: Vec<Member>,
}

impl From<&core_membership::MembershipView> for MembershipView {
    fn from(view: &core_membership::MembershipView) -> Self {
        let members = view
            .statuses()
            .iter()
            .map(|(node, status)| {
                let (status, rotated_to) = match status {
                    core_membership::MemberStatus::Active => (MemberStatus::Active, None),
                    core_membership::MemberStatus::Revoked => (MemberStatus::Revoked, None),
                    core_membership::MemberStatus::Rotated { to } => {
                        (MemberStatus::Rotated, Some(to.to_hex()))
                    }
                };
                Member {
                    node_id: node.to_hex(),
                    status,
                    rotated_to,
                    name: view.name_of(node).map(str::to_owned),
                    capabilities: view
                        .capabilities_of(node)
                        .iter()
                        .map(|cap| cap.as_str().to_owned())
                        .collect(),
                }
            })
            .collect();
        Self {
            constellation: hex::encode(view.constellation().as_bytes()),
            label: view.label().map(str::to_owned),
            locked: view.is_locked(),
            heads: view
                .heads()
                .iter()
                .map(|head| hex::encode(head.as_bytes()))
                .collect(),
            members,
        }
    }
}

/// One peer's presence as this node observes it (presence-v1): online while a log session with it
/// runs; `last_seen_ms` is the wall-clock time of its last online/offline transition.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PeerPresence {
    /// The peer, hex.
    pub node_id: String,
    /// Whether a log session with it runs now.
    pub online: bool,
    /// Wall-clock ms (Unix epoch) of its last transition; always set in v1 (PR-7).
    pub last_seen_ms: Option<u64>,
}

impl From<&core_node::presence::PeerPresence> for PeerPresence {
    fn from(peer: &core_node::presence::PeerPresence) -> Self {
        Self {
            node_id: peer.node.to_hex(),
            online: peer.online,
            last_seen_ms: Some(peer.last_seen_ms),
        }
    }
}

/// The presence view as it crosses the boundary: every peer, ordered by id (PR-6).
pub(crate) fn presence_view(view: &core_node::presence::PresenceView) -> Vec<PeerPresence> {
    view.iter().map(PeerPresence::from).collect()
}

/// One agent the catalog directory lists, and the member that holds it (held-agents-v1 HA-9).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct CatalogHolding {
    /// The agent.
    pub agent_id: String,
    /// The directory's name for it, or its id when blank.
    pub name: String,
    /// The claimant of its effective epoch, hex; none while nothing verified names one.
    pub holder_node_id: Option<String>,
    /// That epoch's number.
    pub epoch_n: Option<u64>,
}

impl From<&core_node::Holding> for CatalogHolding {
    fn from(holding: &core_node::Holding) -> Self {
        Self {
            agent_id: holding.agent_id.as_str().to_owned(),
            name: holding.name.clone(),
            holder_node_id: holding.holder.map(|node| node.to_hex()),
            epoch_n: holding.epoch_n,
        }
    }
}

/// The held-agents view as it crosses the boundary, ordered by agent id (HA-1).
pub(crate) fn held_view(view: &[core_node::Holding]) -> Vec<CatalogHolding> {
    view.iter().map(CatalogHolding::from).collect()
}

/// How current this node's copy of an agent's log is (replication-v1 R-6).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct ReplicationStatus {
    /// The agent.
    pub agent_id: String,
    /// The node that holds the agent or is receiving it, hex; none when nobody does.
    pub holder: Option<String>,
    /// `active`, `moving`, `placeless` or `superseded_unknown` (placement-v1 P-63).
    pub state: String,
    /// The canonical epoch's number in this node's copy.
    pub epoch: u64,
    /// The seq of this node's canonical tip.
    pub local_tip_seq: u64,
    /// How many entries this node lacks behind the highest head a member that may hold a copy
    /// announced at or above the canonical epoch (R-4); zero when it is current.
    pub behind: u64,
    /// Local recovery folders for changes discovered after sealing a move.
    #[uniffi(default = [])]
    pub late_write_folders: Vec<String>,
    /// Source recovery is incomplete. Repair local storage and retry the move.
    #[uniffi(default = false)]
    pub late_write_scan_failed: bool,
}

impl ReplicationStatus {
    pub(crate) fn of(agent_id: &str, status: core_node::replication::ReplicationStatus) -> Self {
        Self {
            agent_id: agent_id.to_owned(),
            holder: status.holder.map(|node| node.to_hex()),
            state: status.state,
            epoch: status.epoch_n,
            local_tip_seq: status.local_tip_seq,
            behind: status.behind,
            late_write_folders: status.late_write_folders,
            late_write_scan_failed: status.late_write_scan_failed,
        }
    }
}
/// Where an agent lives, from this node's copy of its log, and this node's input gate for it.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PlacementStatus {
    /// The agent.
    pub agent_id: String,
    /// The holder, hex, or none.
    pub holder_node_id: Option<String>,
    /// The canonical epoch number.
    pub epoch_n: u64,
    /// The canonical epoch's claimant, hex.
    pub epoch_claimant: String,
    /// `active`, `moving`, `placeless` or `superseded_unknown`.
    pub state: String,
    /// Present only for `moving`.
    pub retry_after_ms: Option<u64>,
    /// This node's gate: `active`, `moving`, `not_holder`, `placeless` or `superseded_unknown`.
    pub gate: String,
    /// The canonical tip's seq.
    pub tip_seq: u64,
}

impl PlacementStatus {
    pub(crate) fn of(record: &core_placement::PlacementRecord, gate: core_placement::Gate) -> Self {
        let placement =
            core_placement::feed::PlacementJson::of(record, gate == core_placement::Gate::Moving);
        Self {
            agent_id: placement.agent_id,
            holder_node_id: placement.holder_node_id,
            epoch_n: placement.epoch.n,
            epoch_claimant: placement.epoch.claimant,
            state: placement.state,
            retry_after_ms: placement.retry_after_ms,
            gate: gate.name().to_owned(),
            tip_seq: record.tip.seq,
        }
    }
}

/// One locally stored log and its currently valid placement, if any.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct LocalPlacement {
    /// Stored log id, hex.
    pub log_id: String,
    /// Agent id from the valid genesis, not the catalog.
    pub agent_id: Option<String>,
    /// Current holder or designated recipient, hex.
    pub holder_node_id: Option<String>,
    /// Canonical epoch number.
    pub epoch_n: Option<u64>,
    /// Canonical epoch claimant, hex.
    pub epoch_claimant: Option<String>,
    /// `active`, `sealed_to`, `placeless`, `superseded_unknown`, or `unknown`.
    pub state: String,
    /// The epoch number designated by the seal, if any.
    pub sealed_to_epoch_n: Option<u64>,
    /// This node's input gate; absent when no placement can be derived.
    pub gate: Option<String>,
    /// A move of this log is in progress on this node.
    pub move_in_progress: bool,
    /// Startup or claim installation is still being reconciled.
    pub recovering: bool,
}

impl From<core_node::LocalPlacement> for LocalPlacement {
    fn from(row: core_node::LocalPlacement) -> Self {
        use core_store::PlacementState;

        let record = row.record.as_ref();
        let state = record.map(|record| record.state);
        Self {
            log_id: hex::encode(row.log_id.as_bytes()),
            agent_id: record.map(|record| record.agent_id.as_str().to_owned()),
            holder_node_id: record
                .and_then(core_placement::PlacementRecord::holder)
                .map(|node| node.to_hex()),
            epoch_n: record.map(|record| record.epoch.n),
            epoch_claimant: record.map(|record| record.epoch.claimant.to_hex()),
            state: match state {
                Some(PlacementState::Active) => "active",
                Some(PlacementState::SealedTo(_)) => "sealed_to",
                Some(PlacementState::Placeless) => "placeless",
                Some(PlacementState::SupersededUnknown) => "superseded_unknown",
                None => "unknown",
            }
            .to_owned(),
            sealed_to_epoch_n: match state {
                Some(PlacementState::SealedTo(epoch)) => Some(epoch.n),
                _ => None,
            },
            gate: row.gate.map(|gate| gate.name().to_owned()),
            move_in_progress: row.move_in_progress,
            recovering: row.recovering,
        }
    }
}

/// What happens when the node holding an agent goes away (placement-v1 P-46).
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum FailoverSetting {
    /// A candidate takes the agent over by itself after the holder has been unreachable this long.
    Automatic {
        /// The unreachable window in milliseconds.
        after_ms: u64,
    },
    /// Only a user takes the agent over, with `take_over_agent`.
    Manual,
}

impl From<core_placement::FailoverSetting> for FailoverSetting {
    fn from(setting: core_placement::FailoverSetting) -> Self {
        match setting {
            core_placement::FailoverSetting::Automatic { after_ms } => Self::Automatic { after_ms },
            core_placement::FailoverSetting::Manual => Self::Manual,
        }
    }
}

impl From<FailoverSetting> for core_placement::FailoverSetting {
    fn from(setting: FailoverSetting) -> Self {
        match setting {
            FailoverSetting::Automatic { after_ms } => Self::Automatic { after_ms },
            FailoverSetting::Manual => Self::Manual,
        }
    }
}

/// A tool call the old holder started and never reported finished. After a takeover it may or may
/// not have taken effect, so the user is told it may run again.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct UncertainAction {
    /// The idempotency key the call carried.
    pub idempotency_key: String,
    /// The tool call.
    pub tool_call_id: String,
    /// The conversation it ran in.
    pub conversation_id: String,
}

/// What a manual takeover opened.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TakeoverOutcome {
    /// The epoch number the takeover opened.
    pub epoch_n: u64,
    /// The new holder of that epoch (this node), hex.
    pub epoch_claimant: String,
    /// Calls that may or may not have taken effect, ordered by idempotency key.
    pub uncertain: Vec<UncertainAction>,
}

impl From<&core_node::TakenOver> for TakeoverOutcome {
    fn from(taken: &core_node::TakenOver) -> Self {
        Self {
            epoch_n: taken.epoch.n,
            epoch_claimant: taken.epoch.claimant.to_hex(),
            uncertain: taken
                .uncertain
                .iter()
                .map(|action| UncertainAction {
                    idempotency_key: action.idempotency_key.clone(),
                    tool_call_id: action.tool_call_id.clone(),
                    conversation_id: action.conversation_id.as_str().to_owned(),
                })
                .collect(),
        }
    }
}

/// One document the node's catalog registry lists.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct CatalogDocument {
    /// The `automerge:` URL.
    pub url: String,
    /// The class: `constellation`, `shell`, `agent`, `notebook`, ...
    pub class: String,
    /// The agent an agent document belongs to.
    pub agent_id: Option<String>,
    /// `live`, `superseded` or `retired`.
    pub state: String,
    /// When this node registered it.
    pub registered_at_ms: u64,
}

impl From<core_store::CatalogDoc> for CatalogDocument {
    fn from(doc: core_store::CatalogDoc) -> Self {
        Self {
            url: core_catalog::DocUrl::new(doc.doc_id).to_string(),
            class: doc.class,
            agent_id: doc.agent_id.map(|agent| agent.as_str().to_owned()),
            state: doc.state.as_str().to_owned(),
            registered_at_ms: doc.registered_at_ms,
        }
    }
}

/// Something that happened to the node itself.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum NodeEvent {
    /// The node is stopping; every stream of it ends.
    Stopping,
    /// The platform reported the app moving to or from the foreground.
    ForegroundChanged {
        /// Whether the app is now in the foreground.
        foreground: bool,
    },
    /// The platform reported a network change (the transport was told to re-probe).
    NetworkChanged,
}

/// What the runtime is, for node.info and I6 parity.
#[derive(Clone, Debug, Default, PartialEq, Eq, uniffi::Record)]
pub struct RuntimeInfo {
    /// letta-code's version, if the App Server reported it.
    pub letta_code_version: Option<String>,
    /// The lcp runtime patch ids applied, when the host can see them.
    pub patch_ids: Option<Vec<String>>,
    /// Patches applied, from the boot line, when the host read it.
    pub patches_applied: Option<u32>,
    /// Patches skipped, from the boot line, when the host read it.
    pub patches_skipped: Option<u32>,
    /// The model handles `model.list` shows by default.
    pub models: Vec<String>,
    /// The patch loader's boot-summary digest (`ids_sha256`), for a host that sees it but not the
    /// ids (runtime-host-v1 RH-9).
    pub patch_ids_sha256: Option<String>,
    /// True when the host read the patch summary from a status file instead of server output.
    #[uniffi(default = false)]
    pub patches_from_file: bool,
}

impl From<RuntimeInfo> for core_node::RuntimeInfo {
    fn from(info: RuntimeInfo) -> Self {
        Self {
            letta_code_version: info.letta_code_version,
            patch_ids: info.patch_ids,
            patches_applied: info
                .patches_applied
                .map(|applied| (applied, info.patches_skipped.unwrap_or(0))),
            models: info.models,
            patch_ids_sha256: info.patch_ids_sha256,
            patches_from_file: info.patches_from_file,
        }
    }
}

/// Starting the runtime for one agent.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct AgentRuntimeSpec {
    /// The agent (its subagents run in the same runtime).
    pub agent_id: String,
    /// The letta-code local backend directory (`LETTA_LOCAL_BACKEND_DIR`).
    pub backend_dir: String,
    /// The node's hooks directory for memfs (`core.hooksPath`).
    pub hooks_dir: String,
    /// Node-local environment from the bindings; never replicated.
    pub env: HashMap<String, String>,
}

impl From<&core_node::AgentRuntime> for AgentRuntimeSpec {
    fn from(spec: &core_node::AgentRuntime) -> Self {
        Self {
            agent_id: spec.agent_id.as_str().to_owned(),
            backend_dir: spec.backend_dir.to_string_lossy().into_owned(),
            hooks_dir: spec.hooks_dir.to_string_lossy().into_owned(),
            env: spec
                .env
                .iter()
                .map(|(key, value)| (key.clone(), value.clone()))
                .collect(),
        }
    }
}

/// The outcome of a quiesce request.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum QuiesceOutcome {
    /// No turn is running and none will start.
    Idle,
    /// A turn was still running when the timeout passed.
    Busy,
}

impl From<QuiesceOutcome> for core_node::Quiesce {
    fn from(outcome: QuiesceOutcome) -> Self {
        match outcome {
            QuiesceOutcome::Idle => Self::Idle,
            QuiesceOutcome::Busy => Self::Busy,
        }
    }
}

/// The capability presets the UI offers when it adds a device.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum MemberPreset {
    /// A desktop node.
    DesktopNode,
    /// An always-on Linux node.
    AlwaysOnLinux,
    /// A read-only member.
    ReadOnly,
    /// A phone; `execution` when the user opted it into running turns.
    Phone {
        /// Whether the phone runs turns.
        execution: bool,
    },
}

impl From<MemberPreset> for core_membership::Preset {
    fn from(preset: MemberPreset) -> Self {
        match preset {
            MemberPreset::DesktopNode => Self::DesktopNode,
            MemberPreset::AlwaysOnLinux => Self::AlwaysOnLinux,
            MemberPreset::ReadOnly => Self::ReadOnly,
            MemberPreset::Phone { execution } => Self::Phone { execution },
        }
    }
}

/// A member's answer to the read-only move check (placement-v1 A2): `reason` is the first P-31 refusal code, or null
/// when it would accept a `prepare`; `detail` is that refusal's bounded list (A1-10).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct MoveCheck {
    /// The member, lowercase hex.
    pub target: String,
    /// Whether the member answered in time. False for an offline member, an older node or a timeout.
    pub answered: bool,
    /// The refusal code, or null when it would prepare (or did not answer).
    pub reason: Option<String>,
    /// The refusal's bounded list.
    pub detail: Vec<String>,
}
