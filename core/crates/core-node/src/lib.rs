//! The Baken node: the composition root of the core.
//!
//! The normative text is `docs/reference/contracts/node/node-v1.md`. A [`Node`] owns one tokio
//! runtime (no global runtime) and on it:
//!
//! - the node store (`core_store::Store`), membership ([`membership::Membership`]) and the catalog
//!   node (`core_catalog::CatalogNode`);
//! - the carrier and the protocols the node serves ([`Node::protocols`]): the node session's
//!   control lane (`auth`, `node.info`), `baken/log/1` (core-log's replicator driver over a
//!   carrier byte stream), `baken/place/1` and `baken/member/1` ([`wire`]), `baken/blob/1` (log
//!   payloads fetched by hash), and the catalog's
//!   `meridian/automerge-repo/1`;
//! - the log hub that relays stored entries to every session;
//! - one actor per agent log ([`actor`]): the holder's exporter and checkpoints, the feed
//!   journal, the move pipeline on both sides, failover through placement's evaluator, fencing
//!   (F4) and the fenced report, and the projection's materialize-and-install on takeover;
//! - the catalog placement copy: the holder writes its `epoch_open` record into the agent's
//!   catalog document, and [`Node::catalog_placements`] lists agents with their verified holders;
//! - the [`RuntimeHost`] that supervises letta-code, implemented outside the core.
//!
//! [`info`] builds node.info and the I6 runtime parity string; [`binding`] signs and checks the
//! node.info core binding.

pub mod actor;
mod backend_lease;
pub mod binding;
mod blob;
mod catalog_copy;
pub mod clock;
mod failover_setting;
pub mod host;
pub mod info;
pub mod membership;
mod move_check;
mod node;
pub mod presence;
pub mod replication;
mod target_facts;
mod teleport;
pub mod wire;

pub use actor::{AgentHandle, FeedEntry, TakenOver};
pub use catalog_copy::{HeldView, Holding, ShellRequest, ShellWrite};
pub use core_carrier::LinkActivity;
pub use core_placement::pipeline::MoveOptions;
pub use host::{AgentRuntime, AppServerEndpoint, Quiesce, RuntimeError, RuntimeHost, RuntimeInfo};
pub use info::{NodeInfo, node_info, runtime_parity};
pub use move_check::{CHECK_TIMEOUT, MoveCheckAnswer};
pub use node::drain::{DrainRemoval, DrainRemovalRequest, DrainStatus};
pub use node::{LocalPlacement, LocalPlacementSubscription, Node, NodeConfig, NodeError};
