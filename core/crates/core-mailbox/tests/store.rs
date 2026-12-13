//! Mailbox store: idempotent acceptance, replies, folders, claims and the sender outbox.
use core_mailbox::{AckResult, Folder, MailboxStore, Message, StoreResult};
use core_store_sqlite::SqliteStore;

fn message(id: &str, from: &str, to: &str, body: &str) -> Message {
    Message {
        msg_id: id.into(),
        from_agent_id: from.into(),
        to_agent_id: to.into(),
        body: body.into(),
        ts: 42,
        origin_conversation_id: Some("trusted-conversation".into()),
    }
}

#[test]
fn store_list_claim_and_reply_are_idempotent_and_scoped() {
    let dir = tempfile::tempdir().expect("temporary database directory");
    let store = SqliteStore::open(dir.path().join("mail.db")).expect("store");
    let mailbox = MailboxStore::new(&store);
    let original = message("m1", "alice", "bob", "hello");
    assert_eq!(
        mailbox.store(original.clone()).expect("store"),
        StoreResult::Stored
    );
    assert_eq!(
        mailbox.store(original.clone()).expect("replay"),
        StoreResult::AlreadyStored
    );
    assert!(
        mailbox
            .store(message("m1", "alice", "bob", "different"))
            .is_err()
    );
    assert_eq!(
        mailbox
            .list("bob", Folder::Inbox, None, 100)
            .expect("inbox")
            .len(),
        1
    );
    assert_eq!(
        mailbox
            .list("alice", Folder::Sent, None, 100)
            .expect("sent")
            .len(),
        1
    );
    assert_eq!(
        mailbox
            .list("mallory", Folder::Inbox, None, 100)
            .expect("isolated"),
        vec![]
    );
    assert!(
        mailbox
            .read("mallory", "m1", "alice")
            .expect("read")
            .is_none()
    );
    assert!(
        mailbox
            .claim("bob", "m1", "alice", "conversation-1")
            .expect("claim")
    );
    assert!(
        mailbox
            .claim("bob", "m1", "alice", "conversation-1")
            .expect("replay claim")
    );
    assert!(
        mailbox
            .claim("bob", "m1", "alice", "conversation-2")
            .is_err()
    );
    let reply = message("m2", "bob", "alice", "ack");
    assert_eq!(
        mailbox.reply(reply.clone(), "m1").expect("reply"),
        StoreResult::Stored
    );
    assert_eq!(
        mailbox.reply(reply, "m1").expect("replay reply"),
        StoreResult::AlreadyStored
    );
    let sent = mailbox
        .list("bob", Folder::Sent, None, 100)
        .expect("sent reply");
    assert_eq!(sent[0].thread_id, "m1");
    assert_eq!(sent[0].reply_to.as_deref(), Some("m1"));
    assert_eq!(
        mailbox
            .list("alice", Folder::Awaiting, None, 100)
            .expect("awaiting"),
        vec![]
    );
}

#[test]
fn mailbox_and_outbox_survive_reopen_and_ack_is_idempotent() {
    let dir = tempfile::tempdir().expect("dir");
    let path = dir.path().join("node.db");
    let outbound = message("m1", "alice", "bob", "offline");
    {
        let store = SqliteStore::open(&path).expect("open");
        let mailbox = MailboxStore::new(&store);
        assert_eq!(
            mailbox.enqueue_outbox(outbound.clone()).expect("enqueue"),
            StoreResult::Stored
        );
        assert_eq!(
            mailbox.store(outbound.clone()).expect("receive"),
            StoreResult::Stored
        );
    }
    let store = SqliteStore::open(&path).expect("reopen");
    let mailbox = MailboxStore::new(&store);
    assert_eq!(
        mailbox.pending_outbox("alice", 100).expect("pending").len(),
        1
    );
    assert_eq!(
        mailbox.store(outbound).expect("lost ack replay"),
        StoreResult::AlreadyStored
    );
    assert_eq!(
        mailbox.acknowledge("alice", "bob", "m1").expect("ack"),
        AckResult::Delivered
    );
    assert_eq!(
        mailbox
            .acknowledge("alice", "bob", "m1")
            .expect("ack replay"),
        AckResult::AlreadyDelivered
    );
    assert_eq!(
        mailbox.pending_outbox("alice", 100).expect("pending").len(),
        0
    );
}
