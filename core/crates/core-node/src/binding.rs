//! The node.info core binding (`docs/reference/contracts/node.info/info-v1.md`, "Core binding"):
//! the core's signature tying its node id to the endpoint id of the shell that answers node.info,
//! so a client can tell which core each of its sessions reaches without an admin grant.
//!
//! The message is SHA-256 rather than a BLAKE3 derive-key like the core's other contexts because
//! every client verifies it, and SHA-256 is the digest the shared client code already has. The
//! domain string and the `0x00` separator keep it apart from every other signed id: the two ids
//! after it have a fixed length, so no other input yields the same bytes.

use core_log::hashes::sha256;
use core_proto::NodeId;
use core_proto::crypto::{NodeKey, Signature, verify_strict};

/// The domain of the core binding message.
pub const CORE_BINDING_DOMAIN: &str = "baken 2026-12-18 node.info core binding v1";

/// A core's signed claim that it is the core behind `endpoint`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CoreBinding {
    /// The core's node id (its public key).
    pub core_node_id: NodeId,
    /// Ed25519 by the core's key over [`core_binding_message`].
    pub signature: Signature,
}

/// The 32-byte message a core signs to bind itself to `endpoint`.
#[must_use]
pub fn core_binding_message(core: &NodeId, endpoint: &NodeId) -> [u8; 32] {
    let mut bytes = Vec::with_capacity(CORE_BINDING_DOMAIN.len() + 1 + 2 * NodeId::BYTES);
    bytes.extend_from_slice(CORE_BINDING_DOMAIN.as_bytes());
    bytes.push(0);
    bytes.extend_from_slice(core.as_bytes());
    bytes.extend_from_slice(endpoint.as_bytes());
    sha256(&bytes)
}

/// Binds the core holding `key` to the shell endpoint `endpoint`.
#[must_use]
pub fn sign_core_binding(key: &NodeKey, endpoint: &NodeId) -> CoreBinding {
    let core_node_id = key.node_id();
    CoreBinding {
        core_node_id,
        signature: key.sign(&core_binding_message(&core_node_id, endpoint)),
    }
}

/// The core node id `binding` proves for the session whose authenticated endpoint is `endpoint`,
/// or `None` when the signature does not verify strictly for exactly that pair.
#[must_use]
pub fn verify_core_binding(binding: &CoreBinding, endpoint: &NodeId) -> Option<NodeId> {
    let message = core_binding_message(&binding.core_node_id, endpoint);
    verify_strict(&binding.core_node_id, &message, &binding.signature)
        .then_some(binding.core_node_id)
}

#[cfg(test)]
mod tests {
    use core_testkit::load_value;
    use serde_json::Value;

    use super::*;

    const VECTORS: &str = "node.info/core-binding-vectors-v1.json";

    fn text<'a>(value: &'a Value, field: &str) -> &'a str {
        value[field].as_str().unwrap_or_else(|| panic!("{field}"))
    }

    fn signature(hex_text: &str) -> Option<Signature> {
        let bytes: [u8; 64] = hex::decode(hex_text).ok()?.try_into().ok()?;
        Some(Signature::from_bytes(bytes))
    }

    /// What a verifier returns for one case: `None` for anything that is not a canonical binding.
    fn verify_case(case: &Value) -> Option<String> {
        let endpoint: NodeId = text(case, "session_endpoint_id").parse().ok()?;
        let binding = case.get("core_binding").filter(|value| !value.is_null())?;
        let binding = CoreBinding {
            core_node_id: text(binding, "core_node_id").parse().ok()?,
            signature: signature(text(binding, "signature"))?,
        };
        verify_core_binding(&binding, &endpoint).map(|id| id.to_hex())
    }

    #[test]
    fn the_core_key_signs_the_vector() {
        let vectors = load_value(VECTORS).expect("vectors");
        assert_eq!(text(&vectors, "domain"), CORE_BINDING_DOMAIN);
        let seed = u8::try_from(vectors["core_seed_byte"].as_u64().expect("seed")).expect("byte");
        let endpoint: NodeId = text(&vectors, "endpoint_id").parse().expect("endpoint");
        let binding = sign_core_binding(&NodeKey::from_seed(&[seed; 32]), &endpoint);
        assert_eq!(
            binding.core_node_id.to_hex(),
            text(&vectors, "core_node_id")
        );
        assert_eq!(
            hex::encode(core_binding_message(&binding.core_node_id, &endpoint)),
            text(&vectors, "message_sha256")
        );
        assert_eq!(
            hex::encode(binding.signature.as_bytes()),
            text(&vectors, "signature")
        );
    }

    #[test]
    fn every_vector_case_verifies_as_written() {
        let vectors = load_value(VECTORS).expect("vectors");
        let cases = vectors["cases"].as_array().expect("cases");
        assert!(cases.len() >= 4);
        for case in cases {
            let expected = case["verified_core_node_id"].as_str().map(str::to_owned);
            assert_eq!(verify_case(case), expected, "{}", text(case, "name"));
        }
    }
}
