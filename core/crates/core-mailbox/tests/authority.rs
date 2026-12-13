//! Mailbox authority: routes and owners come from membership and placement.
use core_carrier::{NodeAddr, VerifiedPeer};
use core_log::Pos;
use core_mailbox::{CoreMailboxAuthority, MailboxAuthority};
use core_membership::{
    CatalogRoot, MembershipLog, MembershipView, NodeKey, Op, OpHeader, OpPayload, Preset, SignedOp,
};
use core_placement::PlacementRecord;
use core_proto::{AgentId, Epoch, NodeId};
use core_store::{EntryHash, LogId, PlacementState};

fn key(value: u8) -> NodeKey {
    NodeKey::from_seed(&[value; 32])
}

fn node(value: u8) -> NodeId {
    key(value).node_id()
}

fn membership(active: &[u8]) -> MembershipView {
    let founder = key(1);
    let genesis = Op {
        header: OpHeader {
            constellation: None,
            issuer: founder.node_id(),
            parents: std::collections::BTreeSet::default(),
            ts_ms: 1,
        },
        payload: OpPayload::Genesis {
            caps: Preset::FirstDevice.capabilities(),
            name: None,
            label: None,
            catalog_root: CatalogRoot([0; 16]),
        },
        extensions: std::collections::BTreeMap::default(),
    };
    let signed_genesis = SignedOp::sign(&genesis, &founder).expect("sign genesis");
    let constellation = signed_genesis.id();
    let mut log = MembershipLog::from_genesis(signed_genesis.clone());
    let mut parent = signed_genesis.id();
    for (offset, member) in active
        .iter()
        .copied()
        .filter(|member| *member != 1)
        .enumerate()
    {
        let op = Op {
            header: OpHeader {
                constellation: Some(constellation),
                issuer: founder.node_id(),
                parents: [parent].into_iter().collect(),
                ts_ms: u64::try_from(offset).expect("timestamp") + 2,
            },
            payload: OpPayload::Add {
                subject: node(member),
                caps: Preset::DesktopNode.capabilities(),
                name: None,
            },
            extensions: std::collections::BTreeMap::default(),
        };
        let signed = SignedOp::sign(&op, &founder).expect("sign member add");
        parent = signed.id();
        log.insert(signed).expect("insert member add");
    }
    let evaluation = log.evaluate();
    assert!(evaluation.rejections.is_empty(), "membership must evaluate");
    evaluation.view
}

fn placement(
    agent: &str,
    owner: NodeId,
    state: PlacementState,
    max_n_seen: u64,
) -> PlacementRecord {
    PlacementRecord {
        log_id: LogId::from_bytes([0; 32]),
        agent_id: AgentId::new(agent),
        epoch: Epoch {
            n: 1,
            claimant: owner,
        },
        state,
        max_n_seen,
        tip: Pos {
            seq: 0,
            hash: EntryHash::from_bytes([0; 32]),
        },
    }
}

fn authority(
    membership: MembershipView,
    local: NodeId,
    placements: Vec<PlacementRecord>,
    addresses: Vec<NodeAddr>,
    bindings: Vec<(&str, NodeId)>,
) -> CoreMailboxAuthority {
    CoreMailboxAuthority::new(
        membership,
        local,
        placements,
        addresses,
        bindings
            .into_iter()
            .map(|(agent, node)| (AgentId::new(agent), node)),
    )
}

#[test]
fn active_membership_and_active_placement_authorize_the_owner() {
    let alice = node(1);
    let bob = node(2);
    let authority = authority(
        membership(&[1, 2]),
        bob,
        vec![
            placement("alice", alice, PlacementState::Active, 1),
            placement("bob", bob, PlacementState::Active, 1),
        ],
        vec![NodeAddr::new(bob)],
        vec![("alice", alice)],
    );

    assert_eq!(
        authority.route("alice", "bob").expect("route").owner.id,
        bob
    );
    assert!(authority.sender_is_authorized(&VerifiedPeer::Node(alice), "alice"));
    assert!(authority.local_is_owner("bob"));
}

#[test]
fn stale_revoked_and_ambiguous_placement_state_is_denied() {
    let alice = node(1);
    let bob = node(2);
    let revoked = node(3);
    let stale = authority(
        membership(&[1, 2]),
        bob,
        vec![
            placement("alice", alice, PlacementState::Active, 1),
            placement("bob", bob, PlacementState::Active, 2),
        ],
        vec![NodeAddr::new(bob)],
        vec![("alice", alice)],
    );
    let revoked_owner = authority(
        membership(&[1, 2]),
        bob,
        vec![
            placement("alice", alice, PlacementState::Active, 1),
            placement("bob", revoked, PlacementState::Active, 1),
        ],
        vec![NodeAddr::new(revoked)],
        vec![("alice", alice)],
    );
    let ambiguous = authority(
        membership(&[1, 2]),
        bob,
        vec![
            placement("alice", alice, PlacementState::Active, 1),
            placement("bob", bob, PlacementState::SupersededUnknown, 1),
        ],
        vec![NodeAddr::new(bob)],
        vec![("alice", alice)],
    );

    assert!(stale.route("alice", "bob").is_none());
    assert!(!stale.local_is_owner("bob"));
    assert!(revoked_owner.route("alice", "bob").is_none());
    assert!(!revoked_owner.local_is_owner("bob"));
    assert!(ambiguous.route("alice", "bob").is_none());
    assert!(!ambiguous.local_is_owner("bob"));
}

#[test]
fn sender_binding_and_known_route_are_required() {
    let alice = node(1);
    let bob = node(2);
    let authority = authority(
        membership(&[1, 2]),
        bob,
        vec![
            placement("alice", alice, PlacementState::Active, 1),
            placement("bob", bob, PlacementState::Active, 1),
        ],
        Vec::new(),
        vec![("alice", alice)],
    );

    assert!(
        authority.route("alice", "bob").is_none(),
        "do not guess a route"
    );
    assert!(!authority.sender_is_authorized(&VerifiedPeer::Node(bob), "alice"));
    assert!(!authority.sender_is_authorized(&VerifiedPeer::LocalShell, "alice"));
    assert!(!authority.sender_is_authorized(&VerifiedPeer::Node(alice), "unknown"));
}
