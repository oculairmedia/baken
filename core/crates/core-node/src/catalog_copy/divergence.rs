//! Session-tree annotations come from canonical signed records, never the local list of forks.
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
    let mut nodes = Vec::new();
    for entry in line
        .iter()
        .filter(|e| e.kind == kind::DIVERGENCE && e.payload_state != PayloadState::Missing)
    {
        let signed = SignedEntry::from_stored(entry).map_err(core_log::LogError::from)?;
        if entry.log_id != placement.log_id
            || entry.payload_state != PayloadState::Stored
            || signed.to_stored(PayloadState::Stored) != *entry
        {
            return Err(invalid());
        }
        let bytes = txn.blob(&entry.payload_hash)?.ok_or_else(invalid)?;
        if entry.payload_len != bytes.len() as u64 || entry.payload_hash != payload_hash(&bytes) {
            return Err(invalid());
        }
        let Ok(Payload::Divergence(data)) = Payload::decode(entry.kind, &bytes) else {
            return Err(invalid());
        };
        let inputs = inputs(placement, line, entry, &data)?;
        let signer = signed.header().epoch.claimant.to_hex();
        let detected = i64::try_from(signed.header().ts_ms).map_err(|_| invalid())?;
        for touch in &data.conversations {
            nodes.push(branch(&inputs, touch, (detected, &signer))?);
        }
    }
    Ok(nodes)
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
    if data.agent_id != placement.agent_id
        || common.entry_hash != data.fork.hash
        || common.epoch != data.fork_epoch
        || winner.epoch != data.winning_epoch
        || winner.seq >= entry.seq
        || !data.competing.contains(&winner.entry_hash)
    {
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

fn branch(
    inputs: &DivergenceInputs,
    touch: &core_log::payload::DivergentConversation,
    detected: (i64, &str),
) -> Result<NewNode, NodeError> {
    let parent = &touch.conversation_id;
    if parent.as_str().trim().is_empty()
        || touch.agent_id.as_str().trim().is_empty()
        || touch.catalog_node_id != inputs.catalog_node_id(parent)
        || touch.branch_conversation_id != inputs.branch_conversation_id(parent)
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
    node.agent_id = touch.agent_id.as_str().to_owned();
    Ok(node)
}

#[cfg(test)]
mod tests {
    use core_log::{DivergenceInputs, DivergenceProjection, Pos, TouchedConversation};
    use core_proto::{AgentId, ConversationId, Epoch, NodeId};
    use core_store::EntryHash;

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
