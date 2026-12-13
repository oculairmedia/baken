//! Durable, host-owned agent mailbox records backed by Baken's transactional store.

pub mod authority;
pub mod store;
pub mod transport;

pub use authority::CoreMailboxAuthority;
pub use store::{
    AckResult, Folder, MailItem, MailboxError, MailboxStore, Message, OutboxItem, StoreResult,
};
pub use transport::{
    ALPN, MailboxAuthority, MailboxProtocol, MailboxReceipt, MailboxRoute, MailboxSender,
    MailboxTransportError,
};
