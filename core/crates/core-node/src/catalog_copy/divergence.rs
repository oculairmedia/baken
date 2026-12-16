//! Session-tree annotations come from canonical signed records, never the local list of forks.
use std::collections::BTreeMap;

use core_catalog::model::NewNode;
use core_catalog::write::divergence_node;
use core_log::hashes::payload_hash;
use core_log::payload::{DivergencePayload, Payload, kind};
use core_log::{DivergenceInputs, SignedEntry};
use core_placement::PlacementRecord;
use core_store::{PayloadState, StoredEntry, Txn};

use crate::node::NodeError;

/// A late payload re-arms the placement copier via LogChanged. A missing losing
/// branch is fine: only the holder's signed record belongs on the canonical line.
pub(super) fn nodes(
    txn: &dyn Txn,
    placement: &PlacementRecord,
    line: &[StoredEntry],
) -> Result<Vec<NewNode>, NodeError> {
    // A child's first projection uses its latest evidence in canonical sequence,
    // even if the clock moved backwards. Existing catalog rows stay immutable.
    let mut nodes = BTreeMap::new();
    for entry in line.iter().filter(|entry| entry.kind == kind::DIVERGENCE) {
        let signed = SignedEntry::from_stored(entry).map_err(core_log::LogError::from)?;
        if entry.log_id != placement.log_id || signed.to_stored(entry.payload_state) != *entry {
            return Err(invalid());
        }
        match entry.payload_state {
            PayloadState::Missing => {
                // Until the payload arrives it could supersede any earlier
                // child. Never seal stale fields into an insert-only row.
                nodes.clear();
                continue;
            }
            PayloadState::Pruned => return Err(invalid()),
            PayloadState::Stored => {}
        }
        let data = recording(txn, entry)?;
        let inputs = inputs(placement, line, entry, &data)?;
        let claimant = signed.header().epoch.claimant.to_hex();
        let detected = i64::try_from(signed.header().ts_ms).map_err(|_| invalid())?;
        for touch in &data.conversations {
            let node = branch(&inputs, touch, (detected, &claimant))?;
            nodes.insert(touch.catalog_node_id, node);
        }
    }
    Ok(nodes.into_values().collect())
}

fn recording(txn: &dyn Txn, entry: &StoredEntry) -> Result<Box<DivergencePayload>, NodeError> {
    let bytes = txn.blob(&entry.payload_hash)?.ok_or_else(invalid)?;
    if entry.payload_len != bytes.len() as u64 || entry.payload_hash != payload_hash(&bytes) {
        return Err(invalid());
    }
    let Ok(Payload::Divergence(data)) = Payload::decode(entry.kind, &bytes) else {
        return Err(invalid());
    };
    Ok(data)
}

fn invalid() -> NodeError {
    NodeError::Catalog("invalid or incomplete divergence recording".into())
}

fn inputs(
    placement: &PlacementRecord,
    line: &[StoredEntry],
    entry: &StoredEntry,
    data: &DivergencePayload,
) -> Result<DivergenceInputs, NodeError> {
    let fork = usize::try_from(data.fork.seq).map_err(|_| invalid())?;
    let Some([common, winner, ..]) = line.get(fork..) else {
        return Err(invalid());
    };
    if data.agent_id != placement.agent_id || !matches_fork(data, common, winner, entry) {
        return Err(invalid());
    }
    let inputs = DivergenceInputs {
        log_id: placement.log_id,
        agent_id: placement.agent_id.clone(),
        fork_epoch: common.epoch,
        fork: data.fork,
        competing: data.competing,
        stranded_epoch: data.losing_epoch,
        winning_epoch: winner.epoch,
        equivocation: data.equivocation,
    };
    if inputs.id() != data.divergence_id {
        return Err(invalid());
    }
    Ok(inputs)
}

fn matches_fork(
    data: &DivergencePayload,
    common: &StoredEntry,
    winner: &StoredEntry,
    recording: &StoredEntry,
) -> bool {
    let same_prefix = (common.entry_hash, common.epoch) == (data.fork.hash, data.fork_epoch);
    let won_before_recording = winner.epoch == data.winning_epoch && winner.seq < recording.seq;
    same_prefix && won_before_recording && data.competing.contains(&winner.entry_hash)
}

fn branch(
    inputs: &DivergenceInputs,
    touch: &core_log::payload::DivergentConversation,
    detected: (i64, &str),
) -> Result<NewNode, NodeError> {
    let parent = &touch.conversation_id;
    let missing_owner =
        parent.as_str().trim().is_empty() || touch.agent_id.as_str().trim().is_empty();
    let expected = (
        inputs.catalog_node_id(parent),
        inputs.branch_conversation_id(parent),
    );
    if missing_owner
        || (touch.catalog_node_id, &touch.branch_conversation_id) != (expected.0, &expected.1)
    {
        return Err(invalid());
    }
    // The dispatcher's document and the original conversation's owner need not be the same.
    let mut node = divergence_node(
        inputs,
        parent,
        touch.last_common_message_id.clone(),
        detected,
    );
    touch.agent_id.as_str().clone_into(&mut node.agent_id);
    Ok(node)
}

#[cfg(test)]
mod tests {
    use core_log::{DivergenceInputs, DivergenceProjection, Pos, TouchedConversation};
    use core_proto::{AgentId, ConversationId, Epoch, NodeId};
    use core_store::EntryHash;

    fn genesis(tree: AgentId) -> core_log::EpochOpen {
        core_log::EpochOpen {
            agent_id: Some(tree),
            reason: core_log::Reason::Genesis,
            prior_epoch: None,
            votes: vec![],
            store_format: 1,
            runtime_parity: None,
            prior_head_seen: None,
            uncertain: vec![],
        }
    }

    fn check_correction(
        nodes: &[super::NewNode],
        parent: &ConversationId,
        inputs: &DivergenceInputs,
    ) {
        let [node] = nodes else {
            panic!("expected one child")
        };
        assert_eq!(
            node.id,
            core_log::hashes::uuid_text(&inputs.catalog_node_id(parent))
        );
        assert_eq!(node.agent_id, "subagent");
        assert_eq!(node.parent_id.as_deref(), Some(parent.as_str()));
        assert_eq!(node.created_at_ms, 10);
        assert_eq!(
            node.fork_point
                .as_ref()
                .expect("fork")
                .last_shared_message_id
                .as_deref(),
            Some("common")
        );
    }

    fn transcript_and_feed(
        key: &core_projection::layout::ConversationKey,
    ) -> (super::Payload, super::Payload) {
        let shared = super::Payload::file_put(
            &format!("conversations/{}/messages.jsonl", key.dir_name()),
            b"{\"type\":\"message\",\"id\":\"common\"}\n".to_vec(),
            false,
        );
        let tail = super::Payload::FeedAppend {
            conversation_id: ConversationId::new(key.conversation_id()),
            feed_seq: 1,
            turn: "turn-1".into(),
            entry_kind: "turn_closed".into(),
            entry: b"{}".to_vec(),
            replaces_feed_seq: None,
        };
        (shared, tail)
    }

    #[test]
    fn first_projection_uses_the_latest_signed_correction_in_log_order()
    -> Result<(), super::NodeError> {
        use core_log::{AgentLog, EpochOpen, Reason, StructuralJudge};
        use core_projection::layout::ConversationKey;
        use core_proto::crypto::NodeKey;
        use core_store::{MemoryStore, PayloadState, Store};

        let tree = AgentId::new("dispatcher");
        let log = AgentLog::for_agent(&tree, &StructuralJudge);
        let source = NodeKey::from_seed(&[1; 32]);
        let holder = NodeKey::from_seed(&[2; 32]);
        let open = genesis(tree.clone());
        let key = ConversationKey::Default {
            agent: "subagent".into(),
        };
        let parent = ConversationId::new(key.conversation_id());
        let (shared, tail) = transcript_and_feed(&key);
        MemoryStore::new().write(|txn| {
            log.genesis(txn, &source, open.clone(), 1)?;
            let fork = log.append(txn, &source, &shared, 2)?;
            log.append(txn, &source, &tail, 3)?;
            let takeover = EpochOpen {
                agent_id: None,
                reason: Reason::Failover,
                prior_epoch: Some(fork.header().epoch),
                ..open
            };
            let pos = Pos {
                seq: fork.header().seq,
                hash: fork.hash(),
            };
            let (_, evaluation) = log.claim(txn, &holder, &takeover, pos, 4)?;
            let divergence = &evaluation.divergences[0];
            let mut projection = DivergenceProjection {
                conversations: vec![TouchedConversation {
                    conversation_id: parent.clone(),
                    owner: tree,
                    last_common_message_id: None,
                }],
                ..DivergenceProjection::default()
            };
            let old = log.record_divergence(txn, &holder, divergence, &projection, 20)?;
            // A later recording corrects the feed-only projection. Wall time went backwards.
            projection.conversations[0].owner = AgentId::new("subagent");
            projection.conversations[0].last_common_message_id = Some("common".into());
            let latest = log.record_divergence(txn, &holder, divergence, &projection, 10)?;
            let record = super::PlacementRecord::derive(&log, txn)?.expect("current holder");

            txn.set_payload_state(&latest.hash(), PayloadState::Missing)?;
            assert!(super::nodes(txn, &record, &log.canonical_line(txn)?)?.is_empty());
            txn.set_payload_state(&latest.hash(), PayloadState::Stored)?;
            let mut line = log.canonical_line(txn)?;
            let nodes = super::nodes(txn, &record, &line)?;
            check_correction(&nodes, &parent, &divergence.inputs);

            // A newer correction cannot hide a damaged earlier signature.
            line.iter_mut()
                .find(|e| e.entry_hash == old.hash())
                .expect("old record")
                .signature[0] ^= 1;
            assert!(super::nodes(txn, &record, &line).is_err());
            Ok(())
        })
    }

    #[test]
    fn tree_identity_and_subagent_owner_stay_distinct() {
        let tree = AgentId::new("dispatcher");
        let parent = ConversationId::new("subagent-conversation");
        let stranded = Epoch {
            n: 1,
            claimant: NodeId::from_bytes([1; 32]),
        };
        let winner = Epoch {
            n: 2,
            claimant: NodeId::from_bytes([2; 32]),
        };
        let inputs = DivergenceInputs {
            log_id: core_log::hashes::log_id(&tree),
            agent_id: tree,
            fork_epoch: stranded,
            fork: Pos {
                seq: 5,
                hash: EntryHash::from_bytes([3; 32]),
            },
            competing: [
                EntryHash::from_bytes([4; 32]),
                EntryHash::from_bytes([5; 32]),
            ],
            stranded_epoch: stranded,
            winning_epoch: winner,
            equivocation: false,
        };
        let projection = DivergenceProjection {
            conversations: vec![TouchedConversation {
                conversation_id: parent.clone(),
                last_common_message_id: Some("last-shared".into()),
                owner: AgentId::new("subagent"),
            }],
            ..DivergenceProjection::default()
        };
        let tail = Pos {
            seq: 6,
            hash: inputs.competing[0],
        };
        let mut data = inputs.to_payload(tail, &projection);
        let touched = &mut data.conversations[0];
        let signer = winner.claimant.to_hex();
        let node = super::branch(&inputs, touched, (42, &signer)).expect("valid branch");
        assert_eq!(node.agent_id, "subagent");
        assert_eq!(
            node.id,
            core_log::hashes::uuid_text(&inputs.catalog_node_id(&parent))
        );
        assert_eq!(node.parent_id.as_deref(), Some(parent.as_str()));
        assert_eq!(
            node.fork_point
                .expect("fork")
                .last_shared_message_id
                .as_deref(),
            Some("last-shared")
        );
        touched.catalog_node_id[0] ^= 1;
        assert!(super::branch(&inputs, touched, (42, &signer)).is_err());
    }
}
