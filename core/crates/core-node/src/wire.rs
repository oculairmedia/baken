//! The node's own byte-stream protocols and their one-shot exchanges.
//!
//! `baken/log/1` is core-log's replicator (its driver runs over the link's stream).
//! `baken/place/1` and `baken/member/1` carry one message per stream: the dialler writes one
//! `u32 BE` length-prefixed BCBOR body and closes (C1 §5.10: one stream per exchange; replies are
//! exchanges of their own). Framing is `tokio_util`'s length-delimited codec, as for the log.

use std::collections::BTreeMap;

use bytes::Bytes;
use core_carrier::{ByteStream, Carrier, CarrierError, NodeAddr};
use core_log::MAX_FRAME;
use core_membership::{OpId, SignedOp};
use core_placement::PlaceMessage;
use core_proto::bcbor::{self, Value};
use futures::{SinkExt as _, StreamExt as _};
use tokio::io::AsyncWriteExt as _;
use tokio_util::codec::{Framed, LengthDelimitedCodec};

/// `baken/log/1`: the agent-log replicator.
pub const LOG_ALPN: &[u8] = b"baken/log/1";
/// `baken/place/1`: moves, claims and fenced reports.
pub const PLACE_ALPN: &[u8] = b"baken/place/1";
/// `baken/member/1`: membership op push (anti-entropy).
pub const MEMBER_ALPN: &[u8] = b"baken/member/1";
/// `baken/blob/1`: log payloads fetched by hash (log-v1 §9.8).
pub const BLOB_ALPN: &[u8] = b"baken/blob/1";

fn codec() -> LengthDelimitedCodec {
    LengthDelimitedCodec::builder()
        .length_field_length(4)
        .big_endian()
        .max_frame_length(MAX_FRAME)
        .new_codec()
}

/// Dials `target` on `alpn`, writes one framed body and closes the stream.
/// Placement responses travel separately. Bound the complete outgoing exchange
/// by the prepare budget; membership anti-entropy has its own lifecycle.
///
/// # Errors
///
/// [`CarrierError`] when the dial fails; an I/O failure after the dial is reported as
/// [`CarrierError::Unreachable`].
pub async fn send_one(
    carrier: &dyn Carrier,
    target: &NodeAddr,
    alpn: &[u8],
    body: Vec<u8>,
) -> Result<(), CarrierError> {
    let exchange = exchange_one(carrier, target, alpn, body);
    if alpn != PLACE_ALPN {
        return exchange.await;
    }
    let budget = std::time::Duration::from_millis(core_placement::pipeline::PREPARE_TIMEOUT_MS);
    tokio::time::timeout(budget, exchange)
        .await
        .map_err(|_| CarrierError::Unreachable("placement stream timed out".into()))?
}

async fn exchange_one(
    carrier: &dyn Carrier,
    target: &NodeAddr,
    alpn: &[u8],
    body: Vec<u8>,
) -> Result<(), CarrierError> {
    let link = carrier.dial_stream(target, alpn).await?;
    exchange_on_stream(link.stream, body).await
}

pub(crate) async fn exchange_on_stream(
    stream: Box<dyn ByteStream>,
    body: Vec<u8>,
) -> Result<(), CarrierError> {
    let mut framed = Framed::new(stream, codec());
    let io = |e: std::io::Error| CarrierError::Unreachable(e.to_string());
    framed.send(Bytes::from(body)).await.map_err(io)?;
    let mut stream = framed.into_inner();
    stream.shutdown().await.map_err(io)?;
    // Wait for the other end to finish reading (it closes its side).
    let _ = tokio::io::copy(&mut stream, &mut tokio::io::sink()).await;
    Ok(())
}

pub(crate) async fn place_round_trip(
    stream: Box<dyn ByteStream>,
    request: &PlaceMessage,
) -> Option<PlaceMessage> {
    let mut framed = Framed::new(stream, codec());
    framed.send(Bytes::from(request.encode_body())).await.ok()?;
    PlaceMessage::decode_body(&framed.next().await?.ok()?).ok()
}

pub(crate) async fn answer_place(
    stream: Box<dyn ByteStream>,
    handle: impl FnOnce(PlaceMessage) -> Option<PlaceMessage>,
) {
    let mut framed = Framed::new(stream, codec());
    if let Some(Ok(body)) = framed.next().await
        && let Ok(message) = PlaceMessage::decode_body(&body)
        && let Some(reply) = handle(message)
    {
        let _ = framed.send(Bytes::from(reply.encode_body())).await;
    }
    let _ = framed.close().await;
}

/// Reads the one framed body of an accepted stream.
pub async fn read_one(stream: Box<dyn ByteStream>) -> Option<Vec<u8>> {
    handle_one(stream, |body| body).await
}

/// Reads the one framed body of an accepted stream and hands it to `handle` before closing this
/// end, so the dialler's [`send_one`] returns only after `handle` ran.
pub async fn handle_one<T>(
    stream: Box<dyn ByteStream>,
    handle: impl FnOnce(Vec<u8>) -> T,
) -> Option<T> {
    let mut framed = Framed::new(stream, codec());
    let body = framed.next().await?.ok()?;
    let handled = handle(body.to_vec());
    let mut stream = framed.into_inner();
    let _ = stream.shutdown().await;
    Some(handled)
}

/// Encodes a place message body.
#[must_use]
pub fn encode_place(message: &PlaceMessage) -> Vec<u8> {
    message.encode_body()
}

/// A `baken/member/1` push: the sender's heads and the op envelopes it sends (C9's anti-entropy
/// flow: a receiver whose heads the sender lacks pushes everything back). The envelopes stay as
/// received until the receiver decides how to read them: a member's are all decoded, a
/// non-member's are charged against its push budget first (membership-v1 7.4).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MemberPush {
    /// The sender's membership heads.
    pub heads: Vec<OpId>,
    /// Signed op envelopes, not yet decoded.
    pub envelopes: Vec<Vec<u8>>,
}

impl MemberPush {
    /// A push of `ops`.
    #[must_use]
    pub fn of_ops(heads: Vec<OpId>, ops: &[SignedOp]) -> Self {
        Self {
            heads,
            envelopes: ops.iter().map(SignedOp::envelope).collect(),
        }
    }

    /// `{0: 1, 1: [head bstr32…], 2: [envelope bstr…]}`.
    #[must_use]
    pub fn encode(&self) -> Vec<u8> {
        let mut map = BTreeMap::new();
        map.insert(0, Value::Uint(1));
        map.insert(
            1,
            Value::Array(
                self.heads
                    .iter()
                    .map(|h| Value::Bytes(h.as_bytes().to_vec()))
                    .collect(),
            ),
        );
        map.insert(
            2,
            Value::Array(self.envelopes.iter().cloned().map(Value::Bytes).collect()),
        );
        bcbor::encode(&Value::Map(map))
    }

    /// Decodes a push's structure; the envelopes are not decoded (see [`MemberPush::ops`]).
    #[must_use]
    pub fn decode(body: &[u8]) -> Option<Self> {
        let Value::Map(map) = bcbor::decode(body).ok()? else {
            return None;
        };
        if map.get(&0) != Some(&Value::Uint(1)) {
            return None;
        }
        let heads = match map.get(&1) {
            Some(Value::Array(items)) => items
                .iter()
                .filter_map(|item| match item {
                    Value::Bytes(b) => <[u8; 32]>::try_from(b.as_slice())
                        .ok()
                        .map(OpId::from_bytes),
                    _ => None,
                })
                .collect(),
            _ => return None,
        };
        let envelopes = match map.get(&2) {
            Some(Value::Array(items)) => items
                .iter()
                .filter_map(|item| match item {
                    Value::Bytes(b) => Some(b.clone()),
                    _ => None,
                })
                .collect(),
            _ => return None,
        };
        Some(Self { heads, envelopes })
    }

    /// The envelopes decoded as ops; one that does not decode is dropped (each op is verified on
    /// insert anyway).
    #[must_use]
    pub fn ops(&self) -> Vec<SignedOp> {
        self.envelopes
            .iter()
            .filter_map(|envelope| SignedOp::decode_envelope(envelope).ok())
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use core_carrier::{
        Protocols, StreamHandler, StreamLink, VerifiedPeer, in_process::InProcessNetwork,
    };
    use core_proto::NodeId;
    struct NeverCloses;
    #[async_trait::async_trait]
    impl StreamHandler for NeverCloses {
        async fn serve(&self, link: StreamLink) {
            std::future::pending::<()>().await;
            drop(link);
        }
    }
    #[tokio::test(start_paused = true)]
    async fn placement_peer_cannot_hold_a_sender_forever() {
        let network = InProcessNetwork::new();
        let peer = NodeId::from_bytes([2; 32]);
        network.serve(
            peer,
            Protocols::builder()
                .accept_stream(PLACE_ALPN, NeverCloses)
                .build(),
        );
        let carrier = network.carrier(VerifiedPeer::Node(NodeId::from_bytes([1; 32])));
        let addr = NodeAddr::new(peer);
        let send = send_one(&carrier, &addr, PLACE_ALPN, vec![1]);
        let result = tokio::time::timeout(std::time::Duration::from_secs(15), send)
            .await
            .expect("bounded exchange");
        assert!(matches!(result, Err(CarrierError::Unreachable(_))));
    }
}
