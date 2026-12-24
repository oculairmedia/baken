//! Protocol/access handlers and replication query methods split out of `node.rs`.

use std::sync::Arc;

use async_trait::async_trait;
use core_carrier::{
    AcceptedLink, AccessDecision, AccessHook, Frame, MembershipAccess, ProtocolHandler,
    StreamHandler, StreamLink, VerifiedPeer,
};
use core_catalog::CatalogAccess;
use core_membership::{Admission, MembershipView};
use core_placement::PlaceMessage;
use core_placement::feed::PlacementJson;
use core_proto::closure::Closure;
use core_proto::frames::{AdminRpcResponse, AuthResponse, ControlFrame, ErrorFrame, Pairing};
use core_proto::{AgentId, NodeId};
use core_store::Store;
use tokio::sync::watch;

use crate::replication::{LocalCopy, ReplicationStatus, behind_by, may_hold_copy};
use crate::wire::{self, MEMBER_ALPN};

use super::{Gate, Inner, MemberQuery, Node, NodeError};

impl<S: Store + 'static> Node<S> {
    /// How current this node's copy of `agent`'s log is (replication-v1 R-1..R-4); none when this
    /// node has no log for the agent.
    ///
    /// # Errors
    ///
    /// A store or log error.
    pub fn replication(&self, agent: &AgentId) -> Result<Option<ReplicationStatus>, NodeError> {
        let Some((record, gate)) = self.gated_placement(agent, false)? else {
            return Ok(None);
        };
        let placement = PlacementJson::of(&record, gate == Gate::Moving);
        let view = self.inner.membership.view();
        // R-3: only members that may hold a copy count, as announcers and as claimants.
        let may_hold = |node: &NodeId| may_hold_copy(&view, node);
        let heads = self.inner.replication.heads(record.log_id);
        let local = LocalCopy {
            me: self.inner.id,
            canonical: record.epoch,
            tip: record.tip.seq,
        };
        let behind = behind_by(&heads, may_hold, local);
        Ok(Some(ReplicationStatus {
            holder: placement
                .holder_node_id
                .as_deref()
                .and_then(|hex| hex.parse().ok()),
            state: placement.state,
            epoch_n: record.epoch.n,
            local_tip_seq: record.tip.seq,
            behind,
        }))
    }

    /// Wake-ups of `agent`'s replication status (R-5): a change after each stored, evaluated,
    /// announced or locally appended entry of its log and each gate change. The receiver fails once
    /// the node stops; none when it already has.
    #[must_use]
    pub fn replication_wakes(&self, agent: &AgentId) -> Option<watch::Receiver<u64>> {
        self.inner
            .replication
            .subscribe(core_log::hashes::log_id(agent))
    }

    /// Ends every replication stream (R-7). [`Self::shutdown`] does it too; a binding that waits for
    /// its calls to finish before shutting down calls it first, so no stream holds the node.
    pub fn close_replication(&self) {
        self.inner.replication.close();
    }
}

/// Admission restrictions applied before the legacy membership and catalog gates.
pub(super) struct ManagedAccess {
    pub(super) peer: NodeId,
    pub(super) authorized: std::sync::atomic::AtomicBool,
}

pub(super) const JOIN_ALPN: &[u8] = b"baken/desktop-join/1";

impl ManagedAccess {
    fn decision(&self, peer: &VerifiedPeer, alpn: &[u8]) -> Option<AccessDecision> {
        if !matches!(peer, VerifiedPeer::Node(id) if *id == self.peer) {
            return Some(AccessDecision::Reject(Closure::PEER_NOT_ALLOWED.into()));
        }
        if alpn == JOIN_ALPN {
            return Some(AccessDecision::Admit);
        }
        if self.authorized.load(std::sync::atomic::Ordering::Acquire) {
            None
        } else {
            Some(AccessDecision::Reject(Closure::PEER_NOT_ALLOWED.into()))
        }
    }
}

/// The node's access hook: the catalog's gate for its ALPN, membership pushes from every id the
/// view has not tombstoned, members for everything else.
pub(super) struct NodeAccess {
    pub(super) managed: Option<Arc<ManagedAccess>>,
    pub(super) catalog: CatalogAccess,
    pub(super) members: MembershipAccess<MemberQuery>,
    pub(super) view: watch::Receiver<Arc<MembershipView>>,
}

#[async_trait]
impl AccessHook for NodeAccess {
    async fn check(&self, peer: &VerifiedPeer, alpn: &[u8]) -> AccessDecision {
        if let Some(managed) = &self.managed
            && let Some(decision) = managed.decision(peer, alpn)
        {
            return decision;
        }
        if alpn == core_catalog::ALPN {
            self.catalog.check(peer, alpn).await
        } else if alpn == MEMBER_ALPN {
            let revoked = matches!(peer, VerifiedPeer::Node(id)
                if self.view.borrow().admission(id) == Admission::Refused);
            if revoked {
                AccessDecision::Reject(Closure::PEER_NOT_ALLOWED.into())
            } else {
                AccessDecision::Admit
            }
        } else {
            self.members.check(peer, alpn).await
        }
    }
}

pub(super) struct LogHandler<S> {
    pub(super) inner: Arc<Inner<S>>,
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for LogHandler<S> {
    async fn serve(&self, link: StreamLink) {
        if let Some(peer) = link.control.remote().node_id().copied() {
            self.inner.serve_log(peer, link).await;
        }
    }
}

pub(super) struct PlaceHandler<S> {
    pub(super) inner: Arc<Inner<S>>,
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for PlaceHandler<S> {
    async fn serve(&self, link: StreamLink) {
        let Some(peer) = link.control.remote().node_id().copied() else {
            return;
        };
        if let Some(body) = wire::read_one(link.stream).await
            && let Ok(message) = PlaceMessage::decode_body(&body)
        {
            self.inner.on_place(peer, message);
        }
    }
}

pub(super) struct MemberHandler<S> {
    pub(super) inner: Arc<Inner<S>>,
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for MemberHandler<S> {
    async fn serve(&self, link: StreamLink) {
        let Some(peer) = link.control.remote().node_id().copied() else {
            return;
        };
        let inner = Arc::clone(&self.inner);
        wire::handle_one(link.stream, move |body| inner.on_member_body(peer, &body)).await;
    }
}

/// The node session's control lane, as far as the core serves it: `auth` (members and the
/// in-process shell are paired peers), then `admin_rpc` `node.info`. Turn commands stay with the
/// App Server, which the shell reaches through the runtime host's endpoint.
pub(super) struct SessionHandler<S> {
    pub(super) inner: Arc<Inner<S>>,
}

fn authenticate_session(accepted: &AcceptedLink, auth: core_proto::frames::Auth) -> AuthResponse {
    let Some(request_id) = auth.request_id else {
        accepted.link.on_peer_capabilities(&[]);
        return AuthResponse::refused(None, core_proto::auth::AuthErrorCode::RequestIdRequired);
    };
    accepted
        .link
        .on_peer_capabilities(auth.capabilities.as_deref().unwrap_or_default());
    AuthResponse::accepted(request_id, Vec::new(), Pairing::NotReported)
}

impl<S: Store + 'static> SessionHandler<S> {
    fn admin(&self, frame: &core_proto::frames::AdminRpc) -> AdminRpcResponse {
        let request_id = frame
            .request_id
            .clone()
            .unwrap_or_else(|| core_proto::RequestId::new(""));
        match frame.method.as_deref() {
            Some("node.info") => {
                let mut body = serde_json::Map::new();
                body.insert(
                    "result".into(),
                    serde_json::to_value(self.inner.info()).unwrap_or_default(),
                );
                AdminRpcResponse {
                    request_id: Some(request_id),
                    success: true,
                    error: None,
                    capability: None,
                    body,
                }
            }
            Some(method) => {
                AdminRpcResponse::failed(request_id, format!("Unknown admin method: {method}"))
            }
            None => AdminRpcResponse::failed(request_id, "method is required"),
        }
    }

    fn close_if_revoked(&self, accepted: &AcceptedLink) -> bool {
        let VerifiedPeer::Node(id) = accepted.link.remote() else {
            return false;
        };
        if self.inner.membership.view().is_member(&id) {
            return false;
        }
        accepted.link.close(Closure::PEER_REVOKED.into());
        true
    }

    async fn control(&self, mut accepted: AcceptedLink) {
        let mut authenticated = false;
        while let Some(frame) = accepted.control.recv().await {
            if self.close_if_revoked(&accepted) {
                break;
            }
            let reply = match ControlFrame::parse(frame.as_str()) {
                Err(error) => ControlFrame::Error(ErrorFrame::parse_failure(error.diagnostic())),
                Ok(ControlFrame::Auth(auth)) => {
                    let response = authenticate_session(&accepted, auth);
                    authenticated = response.success;
                    ControlFrame::AuthResponse(response)
                }
                Ok(other) if !authenticated => ControlFrame::Error(ErrorFrame::unauthorized(
                    other.request_id().map(core_proto::RequestId::new).as_ref(),
                )),
                Ok(ControlFrame::AdminRpc(call)) => {
                    ControlFrame::AdminRpcResponse(self.admin(&call))
                }
                Ok(other) => {
                    ControlFrame::Error(ErrorFrame::unknown_command_type(Some(other.type_name())))
                }
            };
            if self.close_if_revoked(&accepted)
                || accepted
                    .link
                    .send_control(Frame::new(reply.to_json()))
                    .await
                    .is_err()
            {
                break;
            }
        }
    }
}

#[async_trait]
impl<S: Store + 'static> ProtocolHandler for SessionHandler<S> {
    async fn serve(&self, accepted: AcceptedLink) {
        let VerifiedPeer::Node(id) = accepted.link.remote() else {
            return self.control(accepted).await;
        };
        // A blocked reader or writer must not keep a revoked session alive.
        let mut members = self.inner.membership.subscribe();
        let link = Arc::clone(&accepted.link);
        tokio::select! {
            biased;
            _ = members.wait_for(|view| !view.is_member(&id)) => {
                link.close(Closure::PEER_REVOKED.into());
            }
            () = self.control(accepted) => {}
        }
    }
}

#[cfg(test)]
mod managed_access_tests {
    use std::sync::atomic::{AtomicBool, Ordering};

    use core_carrier::{AccessDecision, VerifiedPeer};
    use core_proto::NodeId;

    use super::{JOIN_ALPN, ManagedAccess};
    use crate::wire::{LOG_ALPN, MEMBER_ALPN, PLACE_ALPN};

    #[test]
    fn only_the_pinned_node_can_join_or_reach_legacy_checks() {
        let peer = NodeId::from_bytes([1; 32]);
        let gate = ManagedAccess {
            peer,
            authorized: AtomicBool::new(false),
        };
        let pinned = VerifiedPeer::Node(peer);
        let other = VerifiedPeer::Node(NodeId::from_bytes([2; 32]));
        for authorized in [false, true] {
            gate.authorized.store(authorized, Ordering::Release);
            assert!(matches!(
                gate.decision(&pinned, JOIN_ALPN),
                Some(AccessDecision::Admit)
            ));
            for alpn in [
                core_catalog::ALPN,
                crate::wire::BLOB_ALPN,
                core_proto::alpn::Alpn::AppServer.as_bytes(),
                LOG_ALPN,
                MEMBER_ALPN,
                PLACE_ALPN,
                JOIN_ALPN,
            ] {
                assert!(matches!(
                    gate.decision(&other, alpn),
                    Some(AccessDecision::Reject(_))
                ));
                if alpn != JOIN_ALPN {
                    assert_eq!(gate.decision(&pinned, alpn).is_none(), authorized);
                }
            }
        }
    }
}
