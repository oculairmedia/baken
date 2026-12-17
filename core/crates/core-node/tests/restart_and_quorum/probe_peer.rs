//! A real signed failover on B's copy, with control over when A receives each log frame.
use std::time::Duration;

use bytes::Bytes;
use core_carrier::{ByteStream, Carrier, NodeAddr, VerifiedPeer};
use core_log::allowlist::STORE_FORMAT;
use core_log::replicator::{agent_haves, digest};
use core_log::wire::{WirePayload, frame_codec};
use core_log::{AgentLog, EpochOpen, Message, Reason};
use core_node::NodeError;
use core_node::wire::LOG_ALPN;
use core_placement::{MembershipJudge, PlacementRecord};
use core_proto::AgentId;
use core_store::{MemoryStore, Store};
use futures::{SinkExt as _, StreamExt as _};
use tokio_util::codec::{Framed, LengthDelimitedCodec};

use super::{Cluster, id, key, view};

type Frames = Framed<Box<dyn ByteStream>, LengthDelimitedCodec>;

pub(super) struct NewHolder {
    pub(super) placement: PlacementRecord,
    digest: [u8; 32],
    inventory: Message,
    entries: Message,
}

impl NewHolder {
    pub(super) fn claim(
        cluster: &Cluster,
        agent: &AgentId,
        store: &MemoryStore,
        old: &PlacementRecord,
    ) -> Self {
        let members = view(cluster.constellation, &cluster.ops);
        let judge = MembershipJudge::new(&members, Some(agent));
        let log = AgentLog::for_agent(agent, &judge);
        let open = EpochOpen {
            agent_id: None,
            reason: Reason::Failover,
            prior_epoch: Some(old.epoch),
            votes: Vec::new(),
            store_format: STORE_FORMAT,
            runtime_parity: None,
            prior_head_seen: Some(old.tip),
            uncertain: Vec::new(),
        };
        store
            .write(|txn| {
                let (entry, _) = log.claim(txn, &key(2), &open, old.tip, 1_764_300_000_000)?;
                let placement = PlacementRecord::derive(&log, &*txn)?.expect("valid claim");
                assert_eq!(placement.epoch.claimant, id(2));
                assert_eq!(placement.epoch.n, old.epoch.n + 1);
                let bytes = txn
                    .blob(&entry.header().payload_hash)?
                    .expect("epoch_open payload");
                Ok::<_, NodeError>(Self {
                    placement,
                    digest: digest(&*txn)?,
                    inventory: Message::Have {
                        agents: agent_haves(&*txn)?,
                        last: true,
                    },
                    entries: Message::Entries {
                        log_id: old.log_id,
                        entries: vec![(entry.to_bytes(), WirePayload::Inline(bytes))],
                    },
                })
            })
            .expect("B claims over the shared tip")
    }

    pub(super) async fn handshake(&self, cluster: &Cluster) -> Frames {
        let carrier = cluster.network.carrier(VerifiedPeer::Node(id(2)));
        let link = carrier
            .dial_stream(&NodeAddr::new(id(1)), LOG_ALPN)
            .await
            .expect("dial A");
        let mut frames = Framed::new(link.stream, frame_codec());
        let Message::Hello(mut hello) = receive(&mut frames).await else {
            panic!("expected A's hello");
        };
        assert_eq!(hello.node_id, id(1));
        assert_ne!(hello.log_digest, self.digest);
        // B's membership and store format are identical to A's.
        hello.node_id = id(2);
        hello.log_digest = self.digest;
        send(&mut frames, &Message::Hello(hello)).await;
        assert!(matches!(
            receive(&mut frames).await,
            Message::Have { last: true, .. }
        ));
        frames
    }

    pub(super) async fn advertise(&self, frames: &mut Frames) {
        send(frames, &self.inventory).await;
        let Message::Want {
            log_id,
            epoch,
            after,
            ..
        } = receive(frames).await
        else {
            panic!("expected A to request B's new segment");
        };
        assert_eq!(log_id, self.placement.log_id);
        assert_eq!(epoch, self.placement.epoch);
        assert_eq!(after, None);
    }

    pub(super) async fn deliver(&self, frames: &mut Frames) {
        send(frames, &self.entries).await;
        assert_eq!(
            receive(frames).await,
            Message::Ack {
                log_id: self.placement.log_id,
                epoch: self.placement.epoch,
                complete: self.placement.tip,
            }
        );
    }
}

async fn send(frames: &mut Frames, message: &Message) {
    frames
        .send(Bytes::from(message.encode_body()))
        .await
        .expect("send");
}

async fn receive(frames: &mut Frames) -> Message {
    let bytes = tokio::time::timeout(Duration::from_secs(10), frames.next())
        .await
        .expect("frame deadline")
        .expect("stream open")
        .expect("read frame");
    Message::decode_body(&bytes).expect("decode")
}
