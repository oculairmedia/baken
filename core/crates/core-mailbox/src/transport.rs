//! Bounded mailbox delivery over the carrier's authenticated byte-stream boundary.
//!
//! Authority is deliberately supplied by the host. This crate never derives agent membership or
//! placement from a mailbox payload, and it binds acceptance to the transport-proven peer.

use std::sync::Arc;

use async_trait::async_trait;
use core_carrier::{
    AppClose, Carrier, CarrierError, NodeAddr, StreamHandler, StreamLink, VerifiedPeer,
};
use core_store::Store;
use serde::{Deserialize, Serialize};
use thiserror::Error;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

use crate::{MailboxError, MailboxStore, Message};

/// The mailbox byte-stream protocol identifier.
pub const ALPN: &[u8] = b"letta/mailbox/1";
const MAX_FRAME_BYTES: usize = 64 * 1024;

/// A host-provided decision about a mailbox route.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct MailboxRoute {
    /// The current, authenticated owner node for the recipient.
    pub owner: NodeAddr,
}

/// The trusted membership and placement boundary for mailbox transport.
///
/// Every method is fail-closed: `None` rejects the operation. Implementations must consult their
/// current membership and placement state; payload values are never authority.
pub trait MailboxAuthority: Send + Sync + 'static {
    /// Resolves the currently authorized owner of `to_agent_id` for outbound delivery.
    fn route(&self, from_agent_id: &str, to_agent_id: &str) -> Option<MailboxRoute>;

    /// Confirms that `peer` is currently bound to the sender agent.
    fn sender_is_authorized(&self, peer: &VerifiedPeer, from_agent_id: &str) -> bool;

    /// Confirms this host currently owns the recipient agent.
    fn local_is_owner(&self, to_agent_id: &str) -> bool;
}

/// A receipt emitted only after durable mailbox acceptance.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MailboxReceipt {
    /// Sending agent.
    pub from_agent_id: String,
    /// Receiving agent.
    pub to_agent_id: String,
    /// Message id the receipt acknowledges.
    pub msg_id: String,
    /// Recipient-side state after acceptance.
    pub state: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Envelope {
    msg_id: String,
    from_agent_id: String,
    to_agent_id: String,
    body: String,
    ts: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    origin_conversation_id: Option<String>,
}

impl From<Message> for Envelope {
    fn from(message: Message) -> Self {
        Self {
            msg_id: message.msg_id,
            from_agent_id: message.from_agent_id,
            to_agent_id: message.to_agent_id,
            body: message.body,
            ts: message.ts,
            origin_conversation_id: message.origin_conversation_id,
        }
    }
}

impl From<Envelope> for Message {
    fn from(envelope: Envelope) -> Self {
        Self {
            msg_id: envelope.msg_id,
            from_agent_id: envelope.from_agent_id,
            to_agent_id: envelope.to_agent_id,
            body: envelope.body,
            ts: envelope.ts,
            origin_conversation_id: envelope.origin_conversation_id,
        }
    }
}

/// Mailbox transport failures.
#[derive(Debug, Error)]
pub enum MailboxTransportError {
    /// The authority does not allow this sender to reach the recipient.
    #[error("mailbox route is not authorized")]
    UnauthorizedRoute,
    /// The connected peer is not the recipient's placed owner.
    #[error("mailbox peer identity does not match placement")]
    WrongPeer,
    /// The carrier failed.
    #[error("carrier error: {0}")]
    Carrier(#[from] CarrierError),
    /// Reading or writing the stream failed.
    #[error("mailbox stream error: {0}")]
    Io(#[from] std::io::Error),
    /// A frame did not decode.
    #[error("mailbox wire data is invalid: {0}")]
    Wire(#[from] serde_json::Error),
    /// The mailbox store failed.
    #[error(transparent)]
    Store(#[from] MailboxError),
    /// A frame exceeded the size limit.
    #[error("mailbox frame exceeds {MAX_FRAME_BYTES} bytes")]
    Oversize,
    /// The recipient closed without a matching receipt.
    #[error("recipient did not return a durable mailbox receipt")]
    MissingReceipt,
}

/// Sends durable mailbox messages only to their current authority-approved owner.
pub struct MailboxSender<A> {
    authority: Arc<A>,
}

impl<A: MailboxAuthority> MailboxSender<A> {
    /// Creates a sender that asks `authority` for a route before every attempt.
    #[must_use]
    pub fn new(authority: Arc<A>) -> Self {
        Self { authority }
    }

    /// Resolves placement before each attempt, verifies the real remote peer, then waits for a
    /// matching durable receipt. A transport connection alone never counts as delivery.
    ///
    /// # Errors
    /// Returns a [`MailboxTransportError`] when the route is unauthorized, the peer is wrong, the
    /// carrier or stream fails, or no matching receipt arrives.
    pub async fn send(
        &self,
        carrier: &dyn Carrier,
        message: Message,
    ) -> Result<MailboxReceipt, MailboxTransportError> {
        let route = self
            .authority
            .route(&message.from_agent_id, &message.to_agent_id)
            .ok_or(MailboxTransportError::UnauthorizedRoute)?;
        let link = carrier.dial_stream(&route.owner, ALPN).await?;
        if link.control.remote() != VerifiedPeer::Node(route.owner.id) {
            link.control.close(AppClose::closed());
            return Err(MailboxTransportError::WrongPeer);
        }
        let (mut reader, mut writer) = tokio::io::split(link.stream);
        write_value(&mut writer, &Envelope::from(message.clone())).await?;
        let receipt: MailboxReceipt = read_value(&mut reader).await?;
        if receipt.from_agent_id != message.from_agent_id
            || receipt.to_agent_id != message.to_agent_id
            || receipt.msg_id != message.msg_id
            || receipt.state != "mailbox_stored"
        {
            return Err(MailboxTransportError::MissingReceipt);
        }
        // Release the receiver only after the durable receipt has reached this peer.
        let _ = writer.shutdown().await;
        Ok(receipt)
    }
}

/// A bounded stream handler that authorizes the transport-proven sender and local ownership
/// before reading or persisting an envelope body.
pub struct MailboxProtocol<S, A> {
    store: Arc<S>,
    authority: Arc<A>,
}

impl<S, A> MailboxProtocol<S, A> {
    /// Creates a protocol handler that stores accepted messages in `store`.
    #[must_use]
    pub fn new(store: Arc<S>, authority: Arc<A>) -> Self {
        Self { store, authority }
    }
}

#[async_trait]
impl<S, A> StreamHandler for MailboxProtocol<S, A>
where
    S: Store + Send + Sync + 'static,
    A: MailboxAuthority,
{
    async fn serve(&self, link: StreamLink) {
        let peer = link.control.remote();
        let (mut reader, mut writer) = tokio::io::split(link.stream);
        let envelope: Envelope = match read_value(&mut reader).await {
            Ok(value) => value,
            Err(_) => return,
        };
        // Do not persist, acknowledge, or expose a body until all caller-supplied authority checks pass.
        if !self
            .authority
            .sender_is_authorized(&peer, &envelope.from_agent_id)
            || !self.authority.local_is_owner(&envelope.to_agent_id)
        {
            link.control.close(AppClose::closed());
            return;
        }
        let message: Message = envelope.clone().into();
        if MailboxStore::new(self.store.as_ref())
            .store(message)
            .is_err()
        {
            link.control.close(AppClose::closed());
            return;
        }
        let receipt = MailboxReceipt {
            from_agent_id: envelope.from_agent_id,
            to_agent_id: envelope.to_agent_id,
            msg_id: envelope.msg_id,
            state: "mailbox_stored".into(),
        };
        // Returning closes the whole QUIC link and can discard buffered receipt bytes.
        if write_value(&mut writer, &receipt).await.is_ok() {
            let _ = tokio::time::timeout(std::time::Duration::from_secs(5), reader.read_u8()).await;
        }
    }
}

async fn write_value<W: AsyncWriteExt + Unpin, T: Serialize>(
    writer: &mut W,
    value: &T,
) -> Result<(), MailboxTransportError> {
    let bytes = serde_json::to_vec(value)?;
    if bytes.len() > MAX_FRAME_BYTES {
        return Err(MailboxTransportError::Oversize);
    }
    let len = u32::try_from(bytes.len()).map_err(|_| MailboxTransportError::Oversize)?;
    writer.write_u32(len).await?;
    writer.write_all(&bytes).await?;
    writer.flush().await?;
    Ok(())
}

async fn read_value<R: AsyncReadExt + Unpin, T: for<'de> Deserialize<'de>>(
    reader: &mut R,
) -> Result<T, MailboxTransportError> {
    let len = reader.read_u32().await? as usize;
    if len > MAX_FRAME_BYTES {
        return Err(MailboxTransportError::Oversize);
    }
    let mut bytes = vec![0; len];
    reader.read_exact(&mut bytes).await?;
    Ok(serde_json::from_slice(&bytes)?)
}
