//! The Baken node: the composition root of the core.
//!
//! The normative text is `docs/reference/contracts/node/node-v1.md`. This crate grows into the
//! node's composition root; these are its parts that stand on their own:
//!
//! - [`clock`]: the monotonic clock for timers and the wall clock for entry timestamps.
//! - [`membership`]: the signed op log the node holds, its evaluated view, the claim judge and the
//!   carrier access query.
//! - [`wire`]: the one-shot `baken/place/1` and `baken/member/1` exchanges.
//! - [`host`]: the [`RuntimeHost`] that supervises letta-code, implemented outside the core.
//!
//! [`info`] builds node.info and the I6 runtime parity string.

pub mod clock;
pub mod host;
pub mod info;
pub mod membership;
pub mod wire;

pub use host::{AgentRuntime, AppServerEndpoint, Quiesce, RuntimeError, RuntimeHost, RuntimeInfo};
pub use info::{NodeInfo, node_info, runtime_parity};
