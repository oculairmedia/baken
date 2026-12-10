//! The text form of a [`PeerAddress`]: one line a person can copy, paste or put in a QR code.
//!
//! `baken-peer:v1:` followed by the unpadded base64url of a JSON object
//! `{"id": <node id hex>, "direct": [<ip:port>...], "relay": <url>}` (`relay` left out when the
//! node has none). The prefix carries the version; a later form gets a new prefix and v1 text keeps
//! parsing.

use base64::Engine as _;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use serde::{Deserialize, Serialize};

use crate::error::CoreError;
use crate::records::PeerAddress;

/// The v1 text form's prefix.
const PREFIX_V1: &str = "baken-peer:v1:";

/// The JSON object inside the v1 text form, fields in this order.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct WireV1 {
    id: String,
    #[serde(default)]
    direct: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    relay: Option<String>,
}

/// The text form of `address` (`baken-peer:v1:...`): stable for the same address, safe in a URL or
/// a QR code, and read back by `peer_address_from_string`.
#[uniffi::export]
#[must_use]
pub fn peer_address_to_string(address: PeerAddress) -> String {
    let wire = WireV1 {
        id: address.node_id,
        direct: address.direct,
        relay: address.relay,
    };
    let json = serde_json::to_vec(&wire).unwrap_or_default();
    format!("{PREFIX_V1}{}", URL_SAFE_NO_PAD.encode(json))
}

/// Reads the text form `peer_address_to_string` writes. Surrounding whitespace is ignored.
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when the text is not a `baken-peer:v1:` address, does not decode,
/// or holds a bad node id or `ip:port`.
#[uniffi::export]
pub fn peer_address_from_string(text: String) -> Result<PeerAddress, CoreError> {
    let body = text
        .trim()
        .strip_prefix(PREFIX_V1)
        .ok_or_else(|| CoreError::invalid("not a baken-peer:v1: address"))?;
    let json = URL_SAFE_NO_PAD
        .decode(body)
        .map_err(|error| CoreError::invalid(format!("peer address: {error}")))?;
    let wire: WireV1 = serde_json::from_slice(&json)
        .map_err(|error| CoreError::invalid(format!("peer address: {error}")))?;
    let address = PeerAddress {
        node_id: wire.id,
        direct: wire.direct,
        relay: wire.relay,
    };
    address.to_core()?;
    Ok(address)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn id() -> String {
        crate::node_id_of_secret_key(vec![7; 32]).expect("id")
    }

    #[test]
    fn round_trips_with_and_without_direct_addresses_and_relay() {
        let full = PeerAddress {
            node_id: id(),
            direct: vec!["127.0.0.1:4433".into(), "[::1]:4433".into()],
            relay: Some("https://relay.example/".into()),
        };
        let bare = PeerAddress {
            node_id: id(),
            direct: Vec::new(),
            relay: None,
        };
        for address in [full, bare] {
            let text = peer_address_to_string(address.clone());
            assert!(text.starts_with("baken-peer:v1:"), "{text}");
            assert!(
                text.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"-_:".contains(&b)),
                "{text}"
            );
            assert_eq!(text, peer_address_to_string(address.clone()), "stable");
            assert_eq!(
                peer_address_from_string(format!("  {text}\n")).expect("parse"),
                address
            );
        }
    }

    #[test]
    fn rejects_other_prefixes_bad_encodings_and_bad_fields() {
        let encode = |json: &str| format!("{PREFIX_V1}{}", URL_SAFE_NO_PAD.encode(json));
        let bad = [
            String::new(),
            id(),
            format!("baken-peer:v2:{}", URL_SAFE_NO_PAD.encode("{}")),
            format!("{PREFIX_V1}not base64!"),
            encode("not json"),
            encode("{}"),
            encode(r#"{"id":"zz"}"#),
            encode(&format!(r#"{{"id":"{}","direct":["nowhere"]}}"#, id())),
            encode(&format!(r#"{{"id":"{}","extra":1}}"#, id())),
        ];
        for text in bad {
            assert!(
                matches!(
                    peer_address_from_string(text.clone()),
                    Err(CoreError::InvalidArgument { .. })
                ),
                "{text}"
            );
        }
    }
}
