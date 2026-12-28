use std::collections::BTreeSet;

use core_membership::capability::cap_set;
use core_membership::{MemberStatus, MembershipLog, OpPayload, Preset};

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
    let mut latest = None;
    let mut active = false;
    let mut seen = BTreeSet::from([issuer]);
    for signed in decode_envelopes(&envelopes)? {
        let op = signed.op();
        if op.header.issuer != issuer || op.header.parents != head.into_iter().collect() {
            return Err(invalid());
        }
        match &op.payload {
            OpPayload::Genesis { .. } if head.is_none() && signed.id() == root => {}
            OpPayload::Add { subject, caps, .. } if !active && seen.insert(*subject) => {
                // Only the original PE-4 member may have wide rights. A carrier may
                // never accept that member as the active tip, even on first contact.
                if !add_rights_allowed(
                    caps == &Preset::DesktopNode.capabilities(),
                    || *caps == cap_set(RIGHTS),
                    log.len(),
                    (legacy_import, envelopes.len()),
                ) {
                    return Err(invalid());
                }
                latest = Some(*subject);
                active = true;
            }
            OpPayload::Revoke { subject, .. } if active && Some(*subject) == latest => {
                active = false;
            }
            _ => return Err(invalid()),
        }
        head = Some(signed.id());
        log.insert(signed).map_err(|_| invalid())?;
    }
    let evaluated = log.evaluate();
    let status = if revoked {
        MemberStatus::Revoked
    } else {
        MemberStatus::Active
    };
    if latest != Some(target) || active == revoked {
        return Err(invalid());
    }
    if log.len() != envelopes.len() || !evaluated.rejections.is_empty() {
        return Err(invalid());
    }
    if evaluated.view.status(&target) != Some(status) {
        return Err(invalid());
    }
    if active && !legacy_import {
        if evaluated.view.capabilities_of(&target) != &cap_set(RIGHTS) {
            return Err(invalid());
        }
    }
    Ok(hex::encode(head.ok_or_else(invalid)?.as_bytes()))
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
