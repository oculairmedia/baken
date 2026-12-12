//! I6 runtime parity matching (P-31a): which parity strings name a runtime, and when two match.
//!
//! A parity is `letta-code@<version>+lcp:<digest>` (node-v1 N-21), with [`UNKNOWN`] for a part the
//! host cannot see. Equal strings are not enough: two nodes that both report `unknown` know nothing
//! about each other's runtime, so a parity with an unknown part matches nothing, itself included.

/// What a parity carries for a part the host cannot see.
pub const UNKNOWN: &str = "unknown";

const PREFIX: &str = "letta-code@";
const SEPARATOR: &str = "+lcp:";

/// Whether `parity` names a runtime: it has the N-21 shape and neither its version nor its patch
/// digest is empty or [`UNKNOWN`].
#[must_use]
pub fn is_known(parity: &str) -> bool {
    let Some(rest) = parity.strip_prefix(PREFIX) else {
        return false;
    };
    let Some((version, digest)) = rest.split_once(SEPARATOR) else {
        return false;
    };
    [version, digest]
        .iter()
        .all(|part| !part.is_empty() && *part != UNKNOWN)
}

/// Whether two parities name the same known runtime (P-31a).
#[must_use]
pub fn same_runtime(a: &str, b: &str) -> bool {
    a == b && is_known(a)
}

/// The failover evaluator's `runtime_parity_matches` (P-42): whether `mine` matches the parity of
/// the latest checkpoint on the canonical line. A line with no checkpoint matches nothing.
#[must_use]
pub fn matches_latest_checkpoint(latest_checkpoint: Option<&str>, mine: &str) -> bool {
    latest_checkpoint.is_some_and(|parity| same_runtime(parity, mine))
}
