//! Membership signing: the two ops a first device and a newly admitted device need (genesis and
//! add), and the ops that change membership later (revoke, grant and rotate). The ops, their
//! encoding and their validity are core-membership's; this only fills in the op and signs it with
//! the given key.

mod device;

use std::collections::{BTreeMap, BTreeSet};

use core_membership::op::rotate_proof;
use core_membership::{
    CapSet, Capability, CatalogRoot, Op, OpHeader, OpId, OpPayload, Preset, SignedOp,
};
use core_proto::NodeId;
use core_proto::crypto::NodeKey;

use crate::error::CoreError;
use crate::records::{MemberPreset, parse_hex32, parse_node_id};

/// A signed membership op: its id and the envelope a node's `membership_ops` (and
/// `CoreNode.add_membership_ops`) takes.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct SignedMembershipOp {
    /// The op id, hex. A genesis op's id is the constellation id.
    pub op_id: String,
    /// The signed envelope.
    pub envelope: Vec<u8>,
}

/// A constellation's founding op.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct GenesisRequest {
    /// The first device's display name.
    pub node_name: Option<String>,
    /// The constellation's display name.
    pub label: Option<String>,
    /// The constellation catalog document's 16-byte id.
    pub catalog_root: Vec<u8>,
    /// The op's timestamp (informational).
    pub ts_ms: u64,
}

/// An op admitting a node.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct AddMemberRequest {
    /// The constellation id, hex.
    pub constellation: String,
    /// The issuer's current op DAG heads, hex (a running node's `CoreNode.membership_heads`).
    pub parents: Vec<String>,
    /// The node admitted, hex.
    pub subject: String,
    /// Its capabilities.
    pub preset: MemberPreset,
    /// Its display name.
    pub name: Option<String>,
    /// The op's timestamp (informational).
    pub ts_ms: u64,
}

/// An op revoking a node for good (it can never be a member again).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct RevokeRequest {
    /// The constellation id, hex.
    pub constellation: String,
    /// The issuer's current op DAG heads, hex (a running node's `CoreNode.membership_heads`).
    pub parents: Vec<String>,
    /// The node revoked, hex.
    pub subject: String,
    /// Why, for display (at most 256 bytes).
    pub reason: Option<String>,
    /// The op's timestamp (informational).
    pub ts_ms: u64,
}

/// An op changing an active member's capabilities.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct GrantRequest {
    /// The constellation id, hex.
    pub constellation: String,
    /// The issuer's current op DAG heads, hex (a running node's `CoreNode.membership_heads`).
    pub parents: Vec<String>,
    /// The member, hex.
    pub subject: String,
    /// Capabilities to add (for example `node.execute`).
    pub caps_add: Vec<String>,
    /// Capabilities to remove.
    pub caps_remove: Vec<String>,
    /// The op's timestamp (informational).
    pub ts_ms: u64,
}

/// An op moving the issuer to a new key; the new key keeps the issuer's capabilities and name.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct RotateRequest {
    /// The constellation id, hex.
    pub constellation: String,
    /// The issuer's current op DAG heads, hex (a running node's `CoreNode.membership_heads`).
    pub parents: Vec<String>,
    /// The op's timestamp (informational).
    pub ts_ms: u64,
}

fn key_of(secret: &[u8]) -> Result<NodeKey, CoreError> {
    let seed: [u8; 32] = secret
        .try_into()
        .map_err(|_| CoreError::invalid("a node secret key is 32 bytes"))?;
    Ok(NodeKey::from_seed(&seed))
}

impl From<&SignedOp> for SignedMembershipOp {
    fn from(op: &SignedOp) -> Self {
        Self {
            op_id: hex::encode(op.id().as_bytes()),
            envelope: op.envelope(),
        }
    }
}

fn signed(op: &Op, key: &NodeKey) -> Result<SignedMembershipOp, CoreError> {
    let signed = SignedOp::sign(op, key).map_err(|error| CoreError::invalid(error.to_string()))?;
    Ok(SignedMembershipOp::from(&signed))
}

/// Decodes membership op envelopes (a node's `membership_ops`, or ops handed to a running node).
pub(crate) fn decode_envelopes(envelopes: &[Vec<u8>]) -> Result<Vec<SignedOp>, CoreError> {
    envelopes
        .iter()
        .map(|envelope| {
            SignedOp::decode_envelope(envelope)
                .map_err(|error| CoreError::invalid(format!("membership op: {error}")))
        })
        .collect()
}

/// The node id (hex) a 32-byte secret key proves.
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when the key is not 32 bytes.
#[uniffi::export]
pub fn node_id_of_secret_key(secret_key: Vec<u8>) -> Result<String, CoreError> {
    Ok(key_of(&secret_key)?.node_id().to_hex())
}

/// Founds a constellation: the genesis op, signed by the first device's key, which gets every
/// capability.
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when the key or the catalog root has the wrong length.
#[uniffi::export]
pub fn sign_genesis_op(
    secret_key: Vec<u8>,
    request: GenesisRequest,
) -> Result<SignedMembershipOp, CoreError> {
    let key = key_of(&secret_key)?;
    let root: [u8; 16] = request
        .catalog_root
        .try_into()
        .map_err(|_| CoreError::invalid("a catalog root is 16 bytes"))?;
    let op = Op {
        header: OpHeader {
            constellation: None,
            issuer: key.node_id(),
            parents: BTreeSet::new(),
            ts_ms: request.ts_ms,
        },
        payload: OpPayload::Genesis {
            caps: Preset::FirstDevice.capabilities(),
            name: request.node_name,
            label: request.label,
            catalog_root: CatalogRoot(root),
        },
        extensions: BTreeMap::new(),
    };
    signed(&op, &key)
}

/// Admits a node: an add op issued by the admin whose key is `issuer_secret_key`.
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when a key, id or parent does not parse.
#[uniffi::export]
pub fn sign_add_member_op(
    issuer_secret_key: Vec<u8>,
    request: AddMemberRequest,
) -> Result<SignedMembershipOp, CoreError> {
    let at = OpPosition::new(&request.constellation, &request.parents, request.ts_ms);
    at.sign_for(&issuer_secret_key, &request.subject, |subject| {
        Ok(OpPayload::Add {
            subject,
            caps: Preset::from(request.preset).capabilities(),
            name: request.name,
        })
    })
}

/// Revokes a node: a revoke op issued by the admin whose key is `issuer_secret_key`. The core
/// accepts it only from an active `admin.full` holder, never for the last admin
/// (membership-v1 5.2).
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when a key, id or parent does not parse, or the reason is longer
/// than 256 bytes.
#[uniffi::export]
pub fn sign_revoke(
    issuer_secret_key: Vec<u8>,
    request: RevokeRequest,
) -> Result<SignedMembershipOp, CoreError> {
    let at = OpPosition::new(&request.constellation, &request.parents, request.ts_ms);
    at.sign_for(&issuer_secret_key, &request.subject, |subject| {
        Ok(OpPayload::Revoke {
            subject,
            reason: request.reason,
        })
    })
}

/// Changes a member's capabilities: a grant op issued by the admin whose key is
/// `issuer_secret_key`.
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when a key, id or parent does not parse, or a capability is not
/// a capability string.
#[uniffi::export]
pub fn sign_grant(
    issuer_secret_key: Vec<u8>,
    request: GrantRequest,
) -> Result<SignedMembershipOp, CoreError> {
    let at = OpPosition::new(&request.constellation, &request.parents, request.ts_ms);
    at.sign_for(&issuer_secret_key, &request.subject, |subject| {
        Ok(OpPayload::Grant {
            subject,
            caps_add: capabilities(&request.caps_add)?,
            caps_remove: capabilities(&request.caps_remove)?,
        })
    })
}

/// Moves a member to a new key: a rotate op issued by the member whose key is
/// `issuer_secret_key`, carrying the proof of possession `new_secret_key` signs.
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when a key, id or parent does not parse.
#[uniffi::export]
pub fn sign_rotate(
    issuer_secret_key: Vec<u8>,
    new_secret_key: Vec<u8>,
    request: RotateRequest,
) -> Result<SignedMembershipOp, CoreError> {
    let at = OpPosition::new(&request.constellation, &request.parents, request.ts_ms);
    sign_member_op(&issuer_secret_key, at, |key, constellation| {
        let new_key = key_of(&new_secret_key)?;
        Ok(OpPayload::Rotate {
            new_key: new_key.node_id(),
            new_key_sig: rotate_proof(&new_key, &key.node_id(), constellation),
        })
    })
}

/// An op setting the failover policy: automatic after a window, or manual (placement-v1 P-46).
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct FailoverPolicyRequest {
    /// The constellation id, hex.
    pub constellation: String,
    /// The issuer's current op DAG heads, hex (a running node's `CoreNode.membership_heads`).
    pub parents: Vec<String>,
    /// What the constellation chose.
    pub setting: crate::records::FailoverSetting,
    /// The op's timestamp (informational).
    pub ts_ms: u64,
}

/// Sets the failover policy: a `policy_set` op issued by the admin whose key is
/// `issuer_secret_key`, stating exactly the setting (every other policy knob takes its default).
/// The core accepts it only from an active `admin.full` holder.
///
/// # Errors
///
/// [`CoreError::InvalidArgument`] when a key, id or parent does not parse.
#[uniffi::export]
pub fn sign_failover_policy(
    issuer_secret_key: Vec<u8>,
    request: FailoverPolicyRequest,
) -> Result<SignedMembershipOp, CoreError> {
    let at = OpPosition::new(&request.constellation, &request.parents, request.ts_ms);
    let setting = core_placement::FailoverSetting::from(request.setting);
    sign_member_op(&issuer_secret_key, at, |_, _| {
        Ok(OpPayload::PolicySet {
            policy: setting.policy_value(),
        })
    })
}

pub(crate) fn op_id(what: &str, text: &str) -> Result<OpId, CoreError> {
    parse_hex32(what, text).map(OpId::from_bytes)
}

/// Where a non-genesis op goes: its constellation and the issuer's heads (both hex), and its
/// timestamp.
struct OpPosition<'a> {
    constellation: &'a str,
    parents: &'a [String],
    ts_ms: u64,
}

impl<'a> OpPosition<'a> {
    const fn new(constellation: &'a str, parents: &'a [String], ts_ms: u64) -> Self {
        Self {
            constellation,
            parents,
            ts_ms,
        }
    }

    /// Add, grant and revoke all address a member. Resolve that subject only after the
    /// issuer and DAG position have passed the same checks as a key rotation.
    fn sign_for(
        self,
        issuer_secret_key: &[u8],
        subject: &str,
        payload: impl FnOnce(NodeId) -> Result<OpPayload, CoreError>,
    ) -> Result<SignedMembershipOp, CoreError> {
        sign_member_op(issuer_secret_key, self, |_, _| {
            payload(parse_node_id(subject)?)
        })
    }
}

/// Signs a non-genesis op at `at` with the key `issuer_secret_key`; `payload` builds the op's
/// payload from that key and the constellation id. The key, the constellation and the parents are
/// checked first, then the payload's own fields.
fn sign_member_op(
    issuer_secret_key: &[u8],
    at: OpPosition<'_>,
    payload: impl FnOnce(&NodeKey, &OpId) -> Result<OpPayload, CoreError>,
) -> Result<SignedMembershipOp, CoreError> {
    let key = key_of(issuer_secret_key)?;
    let constellation = op_id("constellation", at.constellation)?;
    let parents = at
        .parents
        .iter()
        .map(|parent| op_id("parent", parent))
        .collect::<Result<BTreeSet<_>, _>>()?;
    let op = Op {
        header: OpHeader {
            constellation: Some(constellation),
            issuer: key.node_id(),
            parents,
            ts_ms: at.ts_ms,
        },
        payload: payload(&key, &constellation)?,
        extensions: BTreeMap::new(),
    };
    signed(&op, &key)
}

fn capabilities(names: &[String]) -> Result<CapSet, CoreError> {
    names
        .iter()
        .map(|name| {
            Capability::new(name)
                .map_err(|_| CoreError::invalid(format!("not a capability: {name}")))
        })
        .collect()
}
