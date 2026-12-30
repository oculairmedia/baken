//! The Baken core's foreign-function boundary (`baken_core`).
//!
//! The normative text is `docs/reference/contracts/ffi/ffi-v1.md`. This crate is UniFFI glue and
//! nothing else: every exported call converts its arguments, hops onto the node's tokio runtime,
//! calls core-node (or the crate core-node composes), and converts the result back. Behaviour lives
//! in the crates below; if a call here needs a decision, that decision belongs in one of them.
//!
//! - [`CoreNode`]: create, start, stop, connect, node.info, the membership view, catalog views,
//!   shell writes, feed appends, flushes, checkpoints and placement status; membership ops added at runtime, agent creation and moves.
//! - A peer address's copyable text form (`baken-peer:v1:...`).
//! - Streams: `subscribe_*` takes a listener (a foreign trait) and returns a [`TaskHandle`] whose
//!   `cancel()` ends the stream (the matrix-rust-sdk pattern). Dropping the handle cancels too.
//! - Foreign traits the platform implements: [`RuntimeHost`] (supervising letta-code) and
//!   [`PlatformHooks`] (the node key, foreground/background, network changes).
//! - Errors cross as [`CoreError`]; a foreign implementation fails with [`HostError`].
//!
//! The crate builds as one cdylib that links every core crate (the combined library), so std, the
//! allocator, tokio, iroh, automerge and SQLite exist once per process.

#![allow(
    clippy::needless_pass_by_value,
    reason = "UniFFI hands every exported argument over by value"
)]

mod address;
#[cfg(test)]
mod bridge_tests;
mod carrier;
mod error;
mod hooks;
mod node;
mod ops;
mod records;
#[cfg(test)]
mod signer_tests;
mod stream;
mod transport;

pub use address::{peer_address_from_string, peer_address_to_string};
pub use carrier::{
    CarrierCall, CarrierClosure, CarrierEndpoint, CarrierFailure, CarrierIncomingLink, CarrierLink,
    CarrierListener,
};
pub use error::{CoreError, HostError};
pub use hooks::{PlatformEvents, PlatformHooks, RuntimeHost};
pub use node::CoreNode;
pub use ops::{
    AddMemberRequest, FailoverPolicyRequest, GenesisRequest, GrantRequest, RevokeRequest,
    RotateRequest, SignedMembershipOp, node_id_of_secret_key, sign_add_member_op,
    sign_failover_policy, sign_genesis_op, sign_grant, sign_revoke, sign_rotate,
};
pub use records::{
    AgentRuntimeSpec, CatalogDocument, CatalogHolding, CoreBinding, EndpointCounters,
    FailoverSetting, FeedAppendRequest, LocalPlacement, LogPosition, Member, MemberPreset,
    MemberStatus, MembershipView, ModelProfileBinding, NodeBindings, NodeClass, NodeEvent,
    NodeInfo, NodeOptions, PeerAddress, PeerPresence, PlacementStatus, QuiesceOutcome,
    ReplicationStatus, RuntimeInfo, RuntimePatches, StoreFormat, TakeoverOutcome, UncertainAction,
    WorkspacePathBinding,
};
pub use stream::{
    CatalogEvent, CatalogEventListener, HeldAgentsListener, LocalPlacementsListener,
    MembershipListener, NodeEventListener, PresenceListener, ReplicationListener, TaskHandle,
};
pub use transport::{InProcessNetwork, Transport};

uniffi::setup_scaffolding!("baken_core");

/// Returns 1 if this library was built with debug assertions, or 0 otherwise.
///
/// This standalone C ABI probe lets hosts check the loaded library before constructing a node,
/// without changing the generated UniFFI interface.
// SAFETY: This crate owns the `baken_core_` prefix and this symbol does not overlap UniFFI exports.
#[unsafe(no_mangle)]
pub extern "C" fn baken_core_debug_assertions() -> u8 {
    u8::from(cfg!(debug_assertions))
}
