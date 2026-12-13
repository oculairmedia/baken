//! Mailbox transport: delivery counts only after a durable, matching receipt.
use std::collections::BTreeMap;
use std::sync::Arc;

use core_carrier::{NodeAddr, Protocols, VerifiedPeer};
use core_carrier_iroh::{IrohConfig, IrohNode, node_id_of_secret};
use core_mailbox::{
    ALPN, Folder, MailboxAuthority, MailboxProtocol, MailboxRoute, MailboxSender, MailboxStore,
    Message,
};
use core_proto::NodeId;
use core_store::MemoryStore;

#[derive(Default)]
struct Authority {
    routes: BTreeMap<(String, String), NodeAddr>,
    senders: BTreeMap<String, NodeId>,
    owned: Vec<String>,
}

impl MailboxAuthority for Authority {
    fn route(&self, from: &str, to: &str) -> Option<MailboxRoute> {
        self.routes
            .get(&(from.into(), to.into()))
            .cloned()
            .map(|owner| MailboxRoute { owner })
    }

    fn sender_is_authorized(&self, peer: &VerifiedPeer, from: &str) -> bool {
        matches!(peer, VerifiedPeer::Node(id) if self.senders.get(from) == Some(id))
    }

    fn local_is_owner(&self, to: &str) -> bool {
        self.owned.iter().any(|agent| agent == to)
    }
}

fn message() -> Message {
    Message {
        msg_id: "message-1".into(),
        from_agent_id: "alice".into(),
        to_agent_id: "bob".into(),
        body: "public mailbox body".into(),
        ts: 42,
        origin_conversation_id: Some("trusted-conversation".into()),
    }
}

async fn node(secret: [u8; 32], store: Arc<MemoryStore>, authority: Arc<Authority>) -> IrohNode {
    let protocol = MailboxProtocol::new(store, authority);
    IrohNode::bind(
        IrohConfig::loopback(secret),
        Protocols::builder().accept_stream(ALPN, protocol).build(),
    )
    .await
    .expect("bind loopback endpoint")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn iroh_delivery_is_durable_and_replay_is_idempotent() {
    let alice_secret = [1; 32];
    let bob_secret = [2; 32];
    let bob_store = Arc::new(MemoryStore::new());
    let mut bob_authority = Authority::default();
    bob_authority
        .senders
        .insert("alice".into(), node_id_of_secret(&alice_secret));
    bob_authority.owned.push("bob".into());
    let bob = node(bob_secret, Arc::clone(&bob_store), Arc::new(bob_authority)).await;

    let alice = IrohNode::bind(IrohConfig::loopback(alice_secret), Protocols::none())
        .await
        .expect("bind sender");
    let mut sender_authority = Authority::default();
    sender_authority
        .routes
        .insert(("alice".into(), "bob".into()), bob.addr());
    let sender = MailboxSender::new(Arc::new(sender_authority));

    let receipt = sender
        .send(&alice.carrier(), message())
        .await
        .expect("durable receipt");
    assert_eq!(receipt.state, "mailbox_stored");
    sender
        .send(&alice.carrier(), message())
        .await
        .expect("replay receipt");
    let inbox = MailboxStore::new(bob_store.as_ref())
        .list("bob", Folder::Inbox, None, 100)
        .expect("inbox");
    assert_eq!(inbox.len(), 1);
    assert_eq!(inbox[0].body, "public mailbox body");

    alice.shutdown().await;
    bob.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn stale_destination_peer_does_not_receive_the_body() {
    let alice_secret = [3; 32];
    let wrong_secret = [4; 32];
    let wrong_store = Arc::new(MemoryStore::new());
    let mut wrong_authority = Authority::default();
    wrong_authority
        .senders
        .insert("alice".into(), node_id_of_secret(&alice_secret));
    wrong_authority.owned.push("bob".into());
    let wrong = node(
        wrong_secret,
        Arc::clone(&wrong_store),
        Arc::new(wrong_authority),
    )
    .await;
    let alice = IrohNode::bind(IrohConfig::loopback(alice_secret), Protocols::none())
        .await
        .expect("bind sender");

    // Placement claims Bob belongs to a distinct node, but its stale direct hint reaches `wrong`.
    let claimed = node_id_of_secret(&[5; 32]);
    let stale = NodeAddr {
        id: claimed,
        direct: wrong.addr().direct,
        relay: None,
    };
    let mut sender_authority = Authority::default();
    sender_authority
        .routes
        .insert(("alice".into(), "bob".into()), stale);
    let result = MailboxSender::new(Arc::new(sender_authority))
        .send(&alice.carrier(), message())
        .await;
    assert!(result.is_err(), "stale placement must not be delivered");
    assert!(
        MailboxStore::new(wrong_store.as_ref())
            .list("bob", Folder::Inbox, None, 100)
            .expect("inbox")
            .is_empty(),
        "wrong peer must never receive the body"
    );

    alice.shutdown().await;
    wrong.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn revoked_sender_cannot_deposit_a_message() {
    let revoked_secret = [6; 32];
    let bob_secret = [7; 32];
    let bob_store = Arc::new(MemoryStore::new());
    let mut bob_authority = Authority::default();
    // Alice's former node is intentionally absent from current sender membership.
    bob_authority.owned.push("bob".into());
    let bob = node(bob_secret, Arc::clone(&bob_store), Arc::new(bob_authority)).await;
    let revoked = IrohNode::bind(IrohConfig::loopback(revoked_secret), Protocols::none())
        .await
        .expect("bind revoked sender");
    let mut sender_authority = Authority::default();
    sender_authority
        .routes
        .insert(("alice".into(), "bob".into()), bob.addr());
    let result = MailboxSender::new(Arc::new(sender_authority))
        .send(&revoked.carrier(), message())
        .await;
    assert!(result.is_err(), "revoked sender must be refused");
    assert!(
        MailboxStore::new(bob_store.as_ref())
            .list("bob", Folder::Inbox, None, 100)
            .expect("inbox")
            .is_empty(),
        "revoked sender must not deposit a durable record"
    );

    revoked.shutdown().await;
    bob.shutdown().await;
}
