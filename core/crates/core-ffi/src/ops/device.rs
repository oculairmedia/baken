use std::collections::BTreeSet;

use core_membership::capability::{CapSet, cap_set};
use core_membership::{MemberStatus, MembershipLog, OpId, OpPayload, Preset};
use core_proto::NodeId;

use super::{CoreError, OpPosition, SignedMembershipOp, decode_envelopes, op_id, parse_node_id};

const RIGHTS: &[&str] = &["store", "node.replicate", "node.execute"];

#[uniffi::export]
fn sign_device_add(
    secret: Vec<u8>,
    genesis: String,
    head: String,
    core: String,
    time: u64,
) -> Result<SignedMembershipOp, CoreError> {
    OpPosition::new(&genesis, &[head], time).sign_for(&secret, &core, |subject| {
        Ok(OpPayload::Add {
            subject,
            caps: cap_set(RIGHTS),
            name: Some("Desktop".to_owned()),
        })
    })
}

fn invalid() -> CoreError {
    CoreError::invalid("invalid device history".to_owned())
}

/// Return the unique head after checking the entire alternating owner log.
#[uniffi::export]
fn verify_device_chain(
    genesis: String,
    owner: String,
    core: String,
    revoked: bool,
    legacy_import: bool,
    envelopes: Vec<Vec<u8>>,
) -> Result<String, CoreError> {
    let root = op_id("genesis", &genesis)?;
    let issuer = parse_node_id(&owner)?;
    let target = parse_node_id(&core)?;
    check_envelope_limits(&envelopes, revoked, legacy_import)?;
    let mut log = MembershipLog::new(root);
    let mut head = None;
    let mut members = AlternatingMembers {
        latest: None,
        active: false,
        seen: BTreeSet::from([issuer]),
    };
    for signed in decode_envelopes(&envelopes)? {
        let op = signed.op();
        if op.header.issuer != issuer || op.header.parents != head.into_iter().collect() {
            return Err(invalid());
        }
        match &op.payload {
            OpPayload::Genesis { .. } => require_first_root(head, signed.id(), root)?,
            OpPayload::Add { subject, caps, .. } => members.add_new_inactive_member(
                *subject,
                caps,
                (log.len(), legacy_import, envelopes.len()),
            )?,
            OpPayload::Revoke { subject, .. } => members.revoke_active_member(*subject)?,
            _ => return Err(invalid()),
        }
        head = Some(signed.id());
        log.insert(signed).map_err(|_| invalid())?;
    }
    members.check_final_view(&log, target, (revoked, legacy_import, envelopes.len()))?;
    Ok(hex::encode(head.ok_or_else(invalid)?.as_bytes()))
}

fn require_first_root(head: Option<OpId>, id: OpId, root: OpId) -> Result<(), CoreError> {
    if head.is_none() && id == root {
        Ok(())
    } else {
        Err(invalid())
    }
}

struct AlternatingMembers {
    latest: Option<NodeId>,
    active: bool,
    seen: BTreeSet<NodeId>,
}

impl AlternatingMembers {
    fn add_new_inactive_member(
        &mut self,
        subject: NodeId,
        caps: &CapSet,
        history: (usize, bool, usize),
    ) -> Result<(), CoreError> {
        if self.active || !self.seen.insert(subject) {
            return Err(invalid());
        }
        let (applied, legacy_import, count) = history;
        // Only the original PE-4 member may have wide rights. A carrier may
        // never accept that member as the active tip, even on first contact.
        if !add_rights_allowed(
            caps == &Preset::DesktopNode.capabilities(),
            || *caps == cap_set(RIGHTS),
            applied,
            (legacy_import, count),
        ) {
            return Err(invalid());
        }
        self.latest = Some(subject);
        self.active = true;
        Ok(())
    }

    fn revoke_active_member(&mut self, subject: NodeId) -> Result<(), CoreError> {
        if !self.active || Some(subject) != self.latest {
            return Err(invalid());
        }
        self.active = false;
        Ok(())
    }

    fn check_final_view(
        &self,
        log: &MembershipLog,
        target: NodeId,
        expected: (bool, bool, usize),
    ) -> Result<(), CoreError> {
        let (revoked, legacy_import, count) = expected;
        let evaluated = log.evaluate();
        let status = if revoked {
            MemberStatus::Revoked
        } else {
            MemberStatus::Active
        };
        self.require_expected_tip(target, revoked)?;
        if log.len() != count || !evaluated.rejections.is_empty() {
            return Err(invalid());
        }
        if evaluated.view.status(&target) != Some(status) {
            return Err(invalid());
        }
        if !self.active || legacy_import {
            return Ok(());
        }
        if evaluated.view.capabilities_of(&target) != &cap_set(RIGHTS) {
            return Err(invalid());
        }
        Ok(())
    }
    fn require_expected_tip(&self, target: NodeId, revoked: bool) -> Result<(), CoreError> {
        if self.latest != Some(target) || self.active == revoked {
            return Err(invalid());
        }
        Ok(())
    }
}

fn check_envelope_limits(
    envelopes: &[Vec<u8>],
    revoked: bool,
    legacy_import: bool,
) -> Result<(), CoreError> {
    if envelopes.len() > 64 {
        return Err(invalid());
    }
    if envelopes.iter().map(Vec::len).sum::<usize>() > 256 * 1024 {
        return Err(invalid());
    }
    if legacy_import && revoked {
        return Err(invalid());
    }
    if legacy_import && envelopes.len() != 2 {
        return Err(invalid());
    }
    Ok(())
}

fn add_rights_allowed(
    wide: bool,
    narrow: impl FnOnce() -> bool,
    applied: usize,
    history: (bool, usize),
) -> bool {
    let (legacy_import, envelope_count) = history;
    if wide {
        if applied != 1 {
            return false;
        }
        return legacy_import || envelope_count != 2;
    }
    !legacy_import && narrow()
}
