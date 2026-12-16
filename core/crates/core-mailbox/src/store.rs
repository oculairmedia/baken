//! Mailbox persistence on the node's existing transactional key-value store.

use core_store::kv::encode_key_path;
use core_store::{KvStore, Namespace, Store, StoreError};
use serde::{Deserialize, Serialize};
use thiserror::Error;

/// Mailbox records share the node's store rather than opening a second database.
pub const MAILBOX: Namespace = Namespace::new("mailbox");
const RECORD: &str = "record";
const OUTBOX: &str = "outbox";
const META: &str = "meta";
const NEXT_SEQ: &str = "next-seq";

/// A public, durable mailbox record.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MailItem {
    pub seq: u64,
    pub msg_id: String,
    pub thread_id: String,
    pub from_agent_id: String,
    pub to_agent_id: String,
    pub body: String,
    pub ts: u64,
    pub state: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub origin_conversation_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub handling_conversation_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reply_to: Option<String>,
}

/// A message accepted by the mailbox boundary.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Message {
    pub msg_id: String,
    pub from_agent_id: String,
    pub to_agent_id: String,
    pub body: String,
    pub ts: u64,
    pub origin_conversation_id: Option<String>,
}

/// A sender-side item awaiting a matching durable recipient acknowledgement.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OutboxItem {
    pub message: MailItem,
    pub delivered: bool,
}

/// A bounded mailbox view.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Folder {
    Inbox,
    Sent,
    Awaiting,
}

/// Whether an acknowledgement advanced the durable outbox state.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AckResult {
    Delivered,
    AlreadyDelivered,
    NotFound,
    Mismatch,
}

/// Mailbox operation failures.
#[derive(Debug, Error)]
pub enum MailboxError {
    #[error(transparent)]
    Store(#[from] StoreError),
    #[error("mailbox data is corrupt: {0}")]
    Corrupt(String),
    #[error("message id is already used with different contents")]
    ConflictingReuse,
    #[error("reply does not reference a participant's original message")]
    InvalidReply,
    #[error("message is claimed by a different conversation")]
    ClaimedElsewhere,
}

/// Result of idempotently accepting a message.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StoreResult {
    Stored,
    AlreadyStored,
}

/// Durable mailbox operations over one Baken [`Store`].
pub struct MailboxStore<'a, S: Store + ?Sized> {
    store: &'a S,
}

impl<'a, S: Store + ?Sized> MailboxStore<'a, S> {
    #[must_use]
    pub const fn new(store: &'a S) -> Self {
        Self { store }
    }

    /// Accepts one incoming message exactly once, rejecting conflicting reuse of its identity.
    pub fn store(&self, message: Message) -> Result<StoreResult, MailboxError> {
        self.store.write(|txn| {
            let key = record_key(
                &message.from_agent_id,
                &message.to_agent_id,
                &message.msg_id,
            );
            if let Some(value) = txn.kv_get(MAILBOX, &key)? {
                let existing = decode_item(&value)?;
                return if same_message(&existing, &message) {
                    Ok(StoreResult::AlreadyStored)
                } else {
                    Err(MailboxError::ConflictingReuse)
                };
            }
            let item = new_item(next_seq(txn)?, message, None, None);
            put_item(txn, &item)?;
            Ok(StoreResult::Stored)
        })
    }

    /// Adds a sender-side item to the durable outbox before transport attempts.
    pub fn enqueue_outbox(&self, message: Message) -> Result<StoreResult, MailboxError> {
        self.store.write(|txn| {
            let key = outbox_key(
                &message.from_agent_id,
                &message.to_agent_id,
                &message.msg_id,
            );
            if let Some(value) = txn.kv_get(MAILBOX, &key)? {
                let existing = decode_outbox(&value)?;
                return if same_message(&existing.message, &message) {
                    Ok(StoreResult::AlreadyStored)
                } else {
                    Err(MailboxError::ConflictingReuse)
                };
            }
            let item = new_item(next_seq(txn)?, message, None, None);
            put_outbox(
                txn,
                &OutboxItem {
                    message: item,
                    delivered: false,
                },
            )?;
            Ok(StoreResult::Stored)
        })
    }

    /// Records a reply after proving it references a message between the same two participants.
    pub fn reply(&self, message: Message, reply_to: &str) -> Result<StoreResult, MailboxError> {
        self.store.write(|txn| {
            let original_key = record_key(&message.to_agent_id, &message.from_agent_id, reply_to);
            let Some(value) = txn.kv_get(MAILBOX, &original_key)? else {
                return Err(MailboxError::InvalidReply);
            };
            let original = decode_item(&value)?;
            let key = record_key(
                &message.from_agent_id,
                &message.to_agent_id,
                &message.msg_id,
            );
            if let Some(value) = txn.kv_get(MAILBOX, &key)? {
                let existing = decode_item(&value)?;
                return if same_message(&existing, &message)
                    && existing.thread_id == original.thread_id
                    && existing.reply_to.as_deref() == Some(reply_to)
                {
                    Ok(StoreResult::AlreadyStored)
                } else {
                    Err(MailboxError::ConflictingReuse)
                };
            }
            let item = new_item(
                next_seq(txn)?,
                message,
                Some(original.thread_id),
                Some(reply_to.to_owned()),
            );
            put_item(txn, &item)?;
            Ok(StoreResult::Stored)
        })
    }

    /// Lists a participant's folder newest first, capped by the caller-provided 1..=100 limit.
    pub fn list(
        &self,
        agent_id: &str,
        folder: Folder,
        before_seq: Option<u64>,
        limit: usize,
    ) -> Result<Vec<MailItem>, MailboxError> {
        assert!((1..=100).contains(&limit), "limit must be 1..=100");
        self.store.read(|txn| {
            let records = records(txn)?;
            let replies: Vec<_> = records
                .iter()
                .filter_map(|item| item.reply_to.as_deref().map(|reply_to| (reply_to, item)))
                .collect();
            let mut matched: Vec<_> = records
                .iter()
                .filter(|item| {
                    let folder_match = match folder {
                        Folder::Inbox => item.to_agent_id == agent_id,
                        Folder::Sent => item.from_agent_id == agent_id,
                        Folder::Awaiting => {
                            item.from_agent_id == agent_id
                                && !replies.iter().any(|(reply_to, reply)| {
                                    *reply_to == item.msg_id
                                        && reply.from_agent_id == item.to_agent_id
                                        && reply.to_agent_id == item.from_agent_id
                                })
                        }
                    };
                    folder_match && before_seq.is_none_or(|before| item.seq < before)
                })
                .collect();
            matched.sort_by(|left, right| right.seq.cmp(&left.seq));
            Ok(matched.into_iter().take(limit).cloned().collect())
        })
    }

    /// Reads a message only when the requesting agent is a participant.
    pub fn read(
        &self,
        agent_id: &str,
        msg_id: &str,
        from_agent_id: &str,
    ) -> Result<Option<MailItem>, MailboxError> {
        self.store.read(|txn| {
            let found = records(txn)?.into_iter().find(|item| {
                item.msg_id == msg_id
                    && item.from_agent_id == from_agent_id
                    && (item.from_agent_id == agent_id || item.to_agent_id == agent_id)
            });
            Ok(found)
        })
    }

    /// Claims an inbox message for a single authorized conversation; exact replays succeed.
    pub fn claim(
        &self,
        agent_id: &str,
        msg_id: &str,
        from_agent_id: &str,
        handling_conversation_id: &str,
    ) -> Result<bool, MailboxError> {
        self.store.write(|txn| {
            let key = record_key(from_agent_id, agent_id, msg_id);
            let Some(value) = txn.kv_get(MAILBOX, &key)? else {
                return Ok(false);
            };
            let mut item = decode_item(&value)?;
            match item.handling_conversation_id.as_deref() {
                None => {
                    item.handling_conversation_id = Some(handling_conversation_id.to_owned());
                    item.state = "claimed".into();
                    put_item(txn, &item)?;
                    Ok(true)
                }
                Some(existing) if existing == handling_conversation_id => Ok(true),
                Some(_) => Err(MailboxError::ClaimedElsewhere),
            }
        })
    }

    /// A matching recipient receipt advances exactly one sender-side outbox item to delivered.
    pub fn acknowledge(
        &self,
        from_agent_id: &str,
        to_agent_id: &str,
        msg_id: &str,
    ) -> Result<AckResult, MailboxError> {
        self.store.write(|txn| {
            let key = outbox_key(from_agent_id, to_agent_id, msg_id);
            let Some(value) = txn.kv_get(MAILBOX, &key)? else {
                return Ok(AckResult::NotFound);
            };
            let mut outbox = decode_outbox(&value)?;
            if outbox.message.from_agent_id != from_agent_id
                || outbox.message.to_agent_id != to_agent_id
                || outbox.message.msg_id != msg_id
            {
                return Ok(AckResult::Mismatch);
            }
            if outbox.delivered {
                return Ok(AckResult::AlreadyDelivered);
            }
            outbox.delivered = true;
            put_outbox(txn, &outbox)?;
            Ok(AckResult::Delivered)
        })
    }

    /// Returns undelivered messages in sender sequence order for replay after restart.
    pub fn pending_outbox(
        &self,
        from_agent_id: &str,
        limit: usize,
    ) -> Result<Vec<OutboxItem>, MailboxError> {
        assert!((1..=100).contains(&limit), "limit must be 1..=100");
        self.store.read(|txn| {
            let mut items: Vec<_> = txn
                .kv_scan_prefix(MAILBOX, &outbox_prefix(from_agent_id))?
                .into_iter()
                .map(|(_, value)| decode_outbox(&value))
                .collect::<Result<_, _>>()?;
            items.retain(|item| !item.delivered);
            items.sort_by_key(|item| item.message.seq);
            items.truncate(limit);
            Ok(items)
        })
    }
}

fn new_item(
    seq: u64,
    message: Message,
    thread_id: Option<String>,
    reply_to: Option<String>,
) -> MailItem {
    MailItem {
        seq,
        thread_id: thread_id.unwrap_or_else(|| message.msg_id.clone()),
        msg_id: message.msg_id,
        from_agent_id: message.from_agent_id,
        to_agent_id: message.to_agent_id,
        body: message.body,
        ts: message.ts,
        state: "delivered".into(),
        origin_conversation_id: message.origin_conversation_id,
        handling_conversation_id: None,
        reply_to,
    }
}

fn same_message(item: &MailItem, message: &Message) -> bool {
    item.msg_id == message.msg_id
        && item.from_agent_id == message.from_agent_id
        && item.to_agent_id == message.to_agent_id
        && item.body == message.body
        && item.ts == message.ts
        && item.origin_conversation_id == message.origin_conversation_id
}
fn path(parts: &[String]) -> Vec<u8> {
    encode_key_path(parts)
}
fn record_key(from: &str, to: &str, msg: &str) -> Vec<u8> {
    path(&[RECORD.into(), from.into(), to.into(), msg.into()])
}
fn outbox_key(from: &str, to: &str, msg: &str) -> Vec<u8> {
    path(&[OUTBOX.into(), from.into(), to.into(), msg.into()])
}
fn outbox_prefix(from: &str) -> Vec<u8> {
    path(&[OUTBOX.into(), from.into()])
}
fn records(txn: &dyn KvStore) -> Result<Vec<MailItem>, MailboxError> {
    txn.kv_scan_prefix(MAILBOX, &path(&[RECORD.into()]))?
        .into_iter()
        .map(|(_, value)| decode_item(&value))
        .collect()
}
fn next_seq(txn: &mut dyn KvStore) -> Result<u64, MailboxError> {
    let key = path(&[META.into(), NEXT_SEQ.into()]);
    let next = txn
        .kv_get(MAILBOX, &key)?
        .map(|v| {
            String::from_utf8(v)
                .map_err(|e| MailboxError::Corrupt(format!("sequence: {e}")))
                .and_then(|v| {
                    v.parse::<u64>()
                        .map_err(|e| MailboxError::Corrupt(format!("sequence: {e}")))
                })
        })
        .transpose()?
        .unwrap_or(1);
    txn.kv_put(MAILBOX, &key, &(next + 1).to_string().into_bytes())?;
    Ok(next)
}
fn decode_item(value: &[u8]) -> Result<MailItem, MailboxError> {
    serde_json::from_slice(value).map_err(|e| MailboxError::Corrupt(format!("item: {e}")))
}
fn decode_outbox(value: &[u8]) -> Result<OutboxItem, MailboxError> {
    serde_json::from_slice(value).map_err(|e| MailboxError::Corrupt(format!("outbox: {e}")))
}
fn put_item(txn: &mut dyn KvStore, item: &MailItem) -> Result<(), MailboxError> {
    txn.kv_put(
        MAILBOX,
        &record_key(&item.from_agent_id, &item.to_agent_id, &item.msg_id),
        &serde_json::to_vec(item).expect("mail item serializes"),
    )?;
    Ok(())
}
fn put_outbox(txn: &mut dyn KvStore, item: &OutboxItem) -> Result<(), MailboxError> {
    txn.kv_put(
        MAILBOX,
        &outbox_key(
            &item.message.from_agent_id,
            &item.message.to_agent_id,
            &item.message.msg_id,
        ),
        &serde_json::to_vec(item).expect("outbox serializes"),
    )?;
    Ok(())
}
