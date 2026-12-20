//! The async driver over an in-memory byte pipe: catch-up, then the live tail of holder appends,
//! relayed through a third node that first heard of the log through the relay. (Stateless resume,
//! fresh sessions over stores that already hold data, is the `sessions_converge` property.)

#![allow(clippy::manual_async_fn)]

mod common;

use std::cell::Cell;
use std::future::Future;
use std::rc::Rc;

use common::{Built, Replica, agent, append_payload, build, genesis_payload, key, log, node};
use core_log::driver::{Clock, Hub, Notice, run_session};
use core_log::payload::Payload;
use core_log::replicator::{agent_haves, digest};
use core_log::wire::{Hello, VERSION};
use core_log::{
    AgentLog, Message, Mode, Pos, Session, SessionConfig, SessionEvent, StructuralJudge,
};
use core_store::{MemoryStore, Store, StoreError};
use futures::executor::LocalPool;
use futures::task::LocalSpawnExt as _;

/// A clock whose timers never fire: the test drives everything by messages.
#[derive(Clone, Default)]
struct StillClock(Rc<Cell<u64>>);

impl Clock for StillClock {
    fn now_ms(&self) -> u64 {
        self.0.get()
    }

    fn sleep_until(&self, _at_ms: u64) -> impl Future<Output = ()> {
        futures::future::pending()
    }
}

struct Node {
    store: Rc<MemoryStore>,
    hub: Rc<Hub>,
    id: u8,
}

fn config(id: u8) -> SessionConfig {
    SessionConfig {
        node_id: node(id),
        constellation_id: [0xc0; 32],
        member_heads: vec![[1; 32]],
        mode: Mode::Live,
        store_format: 1,
    }
}

/// Connects two nodes with an in-memory duplex stream and spawns both session drivers. The duplex
/// buffer is small, so frames arrive in pieces and exercise reassembly.
fn connect(pool: &LocalPool, a: &Node, b: &Node) {
    let spawner = pool.spawner();
    let (a_end, b_end) = tokio::io::duplex(97);
    for (node, end) in [(a, a_end), (b, b_end)] {
        let (reader, writer) = tokio::io::split(end);
        let store = node.store.clone();
        let hub = node.hub.clone();
        let id = node.id;
        spawner
            .spawn_local(async move {
                let judge = StructuralJudge;
                let clock = StillClock::default();
                let _ = run_session(
                    reader,
                    writer,
                    &*store,
                    &judge,
                    &hub,
                    &clock,
                    config(id),
                    |_| {},
                )
                .await;
            })
            .expect("spawn");
    }
}

fn tip(store: &MemoryStore) -> Option<(u64, core_store::EntryHash)> {
    store
        .read(|t| {
            let Some(p) = t.placement(&log())? else {
                return Ok::<_, StoreError>(None);
            };
            Ok(t.segment(&log(), &p.epoch)?
                .map(|s| (s.head_seq, s.head_hash)))
        })
        .expect("read")
}

#[test]
fn catch_up_then_live_tail_relayed_through_a_third_node() {
    let judge = StructuralJudge;
    let agent_log = AgentLog::for_agent(&agent(), &judge);
    let nodes: Vec<Node> = (1..=3)
        .map(|id| Node {
            store: Rc::new(MemoryStore::new()),
            hub: Rc::new(Hub::new()),
            id,
        })
        .collect();
    let holder = &nodes[0];
    let append = |text: &str, offset: u64| {
        let entry = holder
            .store
            .write(|t| {
                agent_log
                    .append(t, &key(1), &append_payload("c1", offset, text), offset)
                    .map_err(common::to_store)
            })
            .expect("append");
        holder.hub.publish(
            None,
            &Notice {
                log_id: log(),
                entries: vec![entry.hash()],
            },
        );
    };
    holder
        .store
        .write(|t| {
            agent_log
                .genesis(
                    t,
                    &key(1),
                    match genesis_payload() {
                        Payload::EpochOpen(o) => o,
                        _ => unreachable!(),
                    },
                    0,
                )
                .map_err(common::to_store)
        })
        .expect("genesis");
    let mut offset = 0;
    for i in 0..20 {
        let text = format!("line {i}\n");
        append(&text, offset);
        offset += text.len() as u64;
    }
    let mut pool = LocalPool::new();
    // A chain 1 - 2 - 3: node 3 only hears node 1's entries through node 2.
    connect(&pool, &nodes[0], &nodes[1]);
    connect(&pool, &nodes[1], &nodes[2]);
    pool.run_until_stalled();
    assert_eq!(tip(&nodes[1].store), tip(&holder.store), "catch-up");
    assert_eq!(tip(&nodes[2].store), tip(&holder.store), "relayed catch-up");
    for i in 20..25 {
        let text = format!("line {i}\n");
        append(&text, offset);
        offset += text.len() as u64;
        pool.run_until_stalled();
        assert_eq!(
            tip(&nodes[2].store),
            tip(&holder.store),
            "live tail relayed"
        );
    }
}

/// A session that subscribed to no log (both stores were empty at `hello`) learns of a log by a
/// `head` it already holds (another session brought the entry first). It must still subscribe to
/// the peer's live tail, or entries the peer stores later (a new holder's `epoch_open` after a
/// failover) are never relayed over this session.
#[test]
fn an_announced_head_already_held_still_subscribes_to_the_live_tail() {
    let judge = StructuralJudge;
    let agent_log = AgentLog::for_agent(&agent(), &judge);
    let store = MemoryStore::new();
    let mut session = Session::new(config(3));
    store.read(|t| session.start(t, 0)).expect("start");
    let hello = Message::Hello(Hello {
        version: VERSION,
        node_id: node(2),
        constellation_id: [0xc0; 32],
        member_heads: vec![[1; 32]],
        log_digest: store.read(|t| digest(t)).expect("digest"),
        mode: Mode::Live,
        store_format: 1,
    });
    store
        .write(|t| session.handle(t, &judge, hello, 0))
        .expect("hello");
    while store
        .read(|t| session.poll_transmit(t, 0))
        .expect("poll")
        .is_some()
    {}
    // The entry arrives over another session.
    let genesis = store
        .write(|t| {
            agent_log
                .genesis(
                    t,
                    &key(1),
                    match genesis_payload() {
                        Payload::EpochOpen(o) => o,
                        _ => unreachable!(),
                    },
                    0,
                )
                .map_err(common::to_store)
        })
        .expect("genesis");
    let head = Message::Head {
        log_id: log(),
        epoch: genesis.header().epoch,
        pos: Pos {
            seq: 0,
            hash: genesis.hash(),
        },
    };
    store
        .write(|t| session.handle(t, &judge, head, 1))
        .expect("head");
    let mut sent = Vec::new();
    while let Some(message) = store.read(|t| session.poll_transmit(t, 1)).expect("poll") {
        sent.push(message);
    }
    assert!(
        sent.iter()
            .any(|m| matches!(m, Message::Want { log_id, live: true, .. } if *log_id == log())),
        "{sent:?}"
    );
}

/// Drive one handshake frame at a time so a second session can advance either store.
struct GreetingPeer {
    replica: Replica,
    session: Session,
    id: core_proto::NodeId,
}

impl GreetingPeer {
    fn new(config: SessionConfig, genesis: &Built) -> Self {
        let mut replica = Replica::new();
        replica.deliver(genesis);
        Self {
            replica,
            id: config.node_id,
            session: Session::new(config),
        }
    }

    fn hello(&mut self) -> Hello {
        self.replica
            .store
            .read(|txn| self.session.start(txn, 0))
            .expect("start");
        let Message::Hello(hello) = self.next() else {
            panic!("expected greeting");
        };
        hello
    }

    fn next(&mut self) -> Message {
        self.replica
            .store
            .read(|txn| self.session.poll_transmit(txn, 0))
            .expect("poll")
            .expect("expected a queued frame without a timer or redial")
    }

    fn receive(&mut self, message: Message) -> Vec<SessionEvent> {
        self.replica
            .store
            .write(|txn| self.session.handle(txn, &StructuralJudge, message, 0))
            .expect("handle")
    }

    fn expect_inventory_from(&mut self, sender: &mut Self, tip: Pos) {
        let frame = sender.next();
        assert!(matches!(frame, Message::Have { last: true, .. }));
        let logs = sender
            .replica
            .store
            .read(|txn| agent_haves(txn))
            .expect("inventory");
        assert_eq!(logs.len(), 1);
        assert_eq!(logs[0].tip, Some(tip));
        assert_eq!(
            self.receive(frame),
            vec![SessionEvent::Inventory {
                peer: sender.id,
                logs
            }]
        );
    }
}

#[test]
fn foreign_constellation_closes_before_accepting_the_peer() {
    let genesis = build(1, 1, None, &genesis_payload(), 0);
    let mut reader = GreetingPeer::new(config(1), &genesis);
    let mut hello = reader.hello();
    hello.constellation_id = [0; 32];
    hello.member_heads.clear();
    assert!(reader.receive(Message::Hello(hello)).is_empty());
    assert!(reader.session.is_closing());
    assert!(reader.session.peer().is_none());
    assert_eq!(
        reader.next(),
        Message::Error {
            code: "constellation_mismatch".into(),
            message: "different constellation".into(),
            log_id: None,
        }
    );
}

#[test]
fn matching_digest_reports_membership_before_versioned_inventory() {
    let genesis = build(1, 1, None, &genesis_payload(), 0);
    for version in [VERSION, VERSION + 1] {
        let mut reader = GreetingPeer::new(config(1), &genesis);
        let mut hello = reader.hello();
        hello.node_id = node(2);
        hello.version = version;
        hello.member_heads.clear();
        let mut expected = vec![SessionEvent::MembershipDiffers];
        if version == VERSION {
            expected.push(SessionEvent::Inventory {
                peer: node(2),
                logs: vec![],
            });
        }
        assert_eq!(reader.receive(Message::Hello(hello)), expected);
        assert!(matches!(reader.next(), Message::Want { live: true, .. }));
    }
}

#[test]
fn unknown_segments_precede_gaps_and_only_the_last_request_is_live() {
    let genesis = build(1, 1, None, &genesis_payload(), 0);
    let update = build(1, 1, Some(&genesis), &append_payload("c1", 0, "m1\n"), 1);
    let mut reader = GreetingPeer::new(config(1), &genesis);
    let mut writer = GreetingPeer::new(config(2), &genesis);
    writer.replica.deliver(&update);
    let mut agents = writer
        .replica
        .store
        .read(|txn| agent_haves(txn))
        .expect("inventory");
    let segments = &mut agents[0].segments;
    let mut unknown = segments[0].clone();
    unknown.epoch = common::epoch(2, 2);
    segments.push(unknown.clone());
    assert!(
        reader
            .receive(Message::Have { agents, last: true })
            .is_empty()
    );
    assert!(
        matches!(reader.next(), Message::Want {epoch, after: None, live: false, ..} if epoch == unknown.epoch)
    );
    assert!(
        matches!(reader.next(), Message::Want {epoch, after, live: true, ..} if epoch == genesis.epoch() && after == Some(genesis.pos()))
    );
}

#[test]
fn catching_up_between_hellos_still_finishes_both_inventories() {
    let genesis = build(1, 1, None, &genesis_payload(), 0);
    let update = build(1, 1, Some(&genesis), &append_payload("c1", 0, "m1\n"), 1);
    let mut catching_up = GreetingPeer::new(config(1), &genesis);
    let mut ahead = GreetingPeer::new(config(2), &genesis);
    ahead.replica.deliver(&update);
    let old = catching_up.hello();
    let new = ahead.hello();
    assert_ne!(old.log_digest, new.log_digest);

    // Both stores now match, but the peer saw our earlier digest and still needs Have.
    catching_up.replica.deliver(&update);
    assert!(ahead.receive(Message::Hello(old)).is_empty());
    assert!(catching_up.receive(Message::Hello(new)).is_empty());
    ahead.expect_inventory_from(&mut catching_up, update.pos());
    catching_up.expect_inventory_from(&mut ahead, update.pos());
}

#[test]
fn matching_hellos_keep_the_live_subscription_and_advertise_later_progress() {
    let genesis = build(1, 1, None, &genesis_payload(), 0);
    let update = build(1, 1, Some(&genesis), &append_payload("c1", 0, "m1\n"), 1);
    let mut writer = GreetingPeer::new(config(1), &genesis);
    let mut reader = GreetingPeer::new(config(2), &genesis);
    let first = writer.hello();
    let second = reader.hello();
    assert_eq!(first.log_digest, second.log_digest);

    writer.replica.deliver(&update);
    assert_eq!(
        reader.receive(Message::Hello(first)),
        vec![SessionEvent::Inventory {
            peer: writer.id,
            logs: Vec::new()
        }]
    );
    assert_eq!(
        writer.receive(Message::Hello(second)),
        vec![SessionEvent::Inventory {
            peer: reader.id,
            logs: Vec::new()
        }]
    );
    let subscription = writer.next();
    assert!(
        matches!(subscription, Message::Want { log_id, live: true, after, .. } if log_id == log() && after == Some(update.pos()))
    );
    reader.receive(subscription);
    reader.expect_inventory_from(&mut writer, update.pos());
    let request = reader.next();
    assert!(
        matches!(request, Message::Want { live: true, after, .. } if after == Some(genesis.pos()))
    );
    writer.receive(request);
    reader.receive(writer.next());
    assert_eq!(
        tip(&reader.replica.store),
        Some((update.pos().seq, update.pos().hash))
    );
}

#[test]
fn cursor_sends_one_more_entry_even_when_it_exceeds_remaining_credit() {
    let genesis = build(1, 1, None, &genesis_payload(), 0);
    let mut peer = GreetingPeer::new(config(1), &genesis);
    let hello = peer.hello();
    let mut last = genesis;
    let body = "m".repeat(180_000);
    for n in 0..3 {
        last = build(
            1,
            1,
            Some(&last),
            &append_payload("c", n * 180_000, &body),
            n + 1,
        );
        peer.replica.deliver(&last);
    }
    let _ = peer.receive(Message::Hello(hello));
    let _ = peer.next(); // live subscription
    let _ = peer.next(); // updated inventory
    let _ = peer.receive(Message::Want {
        log_id: log(),
        epoch: last.epoch(),
        after: None,
        live: false,
        payloads: true,
    });
    assert!(matches!(peer.next(), Message::Entries { entries, .. } if entries.len() == 3));
    assert!(matches!(peer.next(), Message::Entries { entries, .. } if entries.len() == 1));
    assert!(peer.session.unacked_bytes() > core_log::UNACKED_PER_LOG);
    peer.receive(Message::Ack {
        log_id: log(),
        epoch: last.epoch(),
        complete: last.pos(),
    });
    assert_eq!(peer.session.unacked_bytes(), 0);
}

#[test]
fn out_of_order_batch_releases_children_before_acknowledging_the_highest_position() {
    let genesis = build(1, 1, None, &genesis_payload(), 0);
    let parent = build(1, 1, Some(&genesis), &append_payload("c", 0, "a"), 1);
    let child = build(1, 1, Some(&parent), &append_payload("c", 1, "b"), 2);
    let mut peer = GreetingPeer::new(config(2), &genesis);
    let entries = [&child, &parent].map(|e| {
        (
            e.entry.to_bytes(),
            core_log::wire::WirePayload::Inline(e.payload.clone()),
        )
    });
    let events = peer.receive(Message::Entries {
        log_id: log(),
        entries: entries.into(),
    });
    assert!(
        matches!(events.last(), Some(SessionEvent::Stored { entries, .. }) if entries == &[parent.entry.hash(), child.entry.hash()])
    );
    assert!(matches!(peer.next(), Message::Want { after: None, .. }));
    assert!(matches!(peer.next(), Message::Ack { complete, .. } if complete == child.pos()));
}
