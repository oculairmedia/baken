//! Manual takeover (placement-v1 P-45): who may take an agent over by hand, what it leaves in
//! doubt, and the failover setting a constellation chooses between automatic and manual.
//!
//! Pure: the actor performs the claim. A takeover is the user's decision, so the policy's mode,
//! candidate list and unreachable window never refuse it; only membership does.

use std::collections::BTreeMap;

use core_log::payload::{Action, ActionState};
use core_log::{Payload, Pos};
use core_membership::policy::FailoverMode;
use core_membership::{Capability, MemberStatus, MembershipView};
use core_proto::bcbor::Value;
use core_proto::{AgentId, NodeId};
use core_store::PlacementState;

use crate::failover::{PeerFacts, candidates, effective_mode};
use crate::record::PlacementRecord;

/// What a constellation chose for failover: take over by itself after a window, or only when a
/// user does it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FailoverSetting {
    /// A candidate claims by itself once the holder has been unreachable for `after_ms`.
    Automatic {
        /// The unreachable window in milliseconds.
        after_ms: u64,
    },
    /// Only a user-initiated takeover moves the agent.
    Manual,
}

impl FailoverSetting {
    /// The setting `view`'s policy gives `agent` while `holder` holds it: manual when nobody holds
    /// it (P-41: a placeless agent never fails over), when the mode is manual, or when no node other
    /// than the holder could claim automatically (for example the only other member is a phone);
    /// else automatic with the policy's window.
    #[must_use]
    pub fn of(
        view: &MembershipView,
        agent: &AgentId,
        facts: &PeerFacts,
        holder: Option<&NodeId>,
    ) -> Self {
        let policy = view.policy();
        let Some(holder) = holder else {
            return Self::Manual;
        };
        if effective_mode(policy, Some(agent)) == FailoverMode::Manual {
            return Self::Manual;
        }
        let claimable = candidates(view, agent, facts)
            .iter()
            .any(|node| node != holder);
        if claimable {
            Self::Automatic {
                after_ms: policy.after_ms,
            }
        } else {
            Self::Manual
        }
    }

    /// The `policy_set` value that states exactly this setting: key 0 (mode) and, when automatic,
    /// key 1 (window). Every other knob takes its default, so this is the whole policy.
    #[must_use]
    pub fn policy_value(self) -> Value {
        let entries = match self {
            Self::Manual => vec![(0, Value::Uint(0))],
            Self::Automatic { after_ms } => vec![(0, Value::Uint(1)), (1, Value::Uint(after_ms))],
        };
        Value::Map(entries.into_iter().collect())
    }
}

/// Why this node may not take the agent over now. Each variant has a stable code.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TakeoverRefusal {
    /// This node is not an active member.
    NotActive,
    /// This node lacks `node.execute`.
    NoExecute,
    /// This node lacks `node.takeover`.
    NoTakeover,
    /// This node already holds the agent, or is the target of a seal still opening.
    AlreadyHolder,
    /// The policy has a quorum; a manual claim then needs a certificate this node cannot gather yet.
    QuorumUnsupported,
}

impl TakeoverRefusal {
    /// The stable code the control method and fixtures name.
    #[must_use]
    pub const fn code(self) -> &'static str {
        match self {
            Self::NotActive => "not_active",
            Self::NoExecute => "no_execute",
            Self::NoTakeover => "no_takeover",
            Self::AlreadyHolder => "already_holder",
            Self::QuorumUnsupported => "quorum_unsupported",
        }
    }
}

/// Whether `me` may take over the agent of `record` by hand.
///
/// The order matches the claim judge (`not_active`, `no_execute`, `no_takeover`), so a refusal here
/// names the verdict the claim itself would get.
///
/// # Errors
///
/// The [`TakeoverRefusal`].
pub fn check_takeover(
    record: &PlacementRecord,
    view: &MembershipView,
    me: &NodeId,
) -> Result<(), TakeoverRefusal> {
    if view.status(me) != Some(MemberStatus::Active) {
        return Err(TakeoverRefusal::NotActive);
    }
    if !view.has_capability(me, Capability::NODE_EXECUTE) {
        return Err(TakeoverRefusal::NoExecute);
    }
    if !view.has_capability(me, Capability::NODE_TAKEOVER) {
        return Err(TakeoverRefusal::NoTakeover);
    }
    let held = match record.state {
        PlacementState::Active => record.epoch.claimant == *me,
        PlacementState::SealedTo(next) => next.claimant == *me,
        PlacementState::Placeless | PlacementState::SupersededUnknown => false,
    };
    if held {
        return Err(TakeoverRefusal::AlreadyHolder);
    }
    if view.policy().quorum.is_some() {
        return Err(TakeoverRefusal::QuorumUnsupported);
    }
    Ok(())
}

/// The actions started on `line` and not finished there, ordered by idempotency key (C1 §5.9).
/// A takeover writes them into its `epoch_open` as `uncertain`, so every device lists them.
#[must_use]
pub fn uncertain_actions(line: &[(Pos, Payload)]) -> Vec<Action> {
    let mut started: BTreeMap<&str, Action> = BTreeMap::new();
    for (pos, payload) in line {
        let Payload::ActionStatus {
            idempotency_key,
            tool_call_id,
            conversation_id,
            state,
        } = payload
        else {
            continue;
        };
        if *state == ActionState::Started {
            let action = Action {
                idempotency_key: idempotency_key.clone(),
                tool_call_id: tool_call_id.clone(),
                conversation_id: conversation_id.clone(),
                started_at: *pos,
            };
            started.insert(idempotency_key, action);
        } else {
            started.remove(idempotency_key.as_str());
        }
    }
    started.into_values().collect()
}
