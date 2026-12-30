use super::{Arc, Duration, LogId, Node, NodeError, NodeId, PlaceMessage, Store, wire};
use core_membership::{Capability, MembershipView};
use core_placement::pipeline::{PREPARE_TIMEOUT_MS, check_move, check_request};
use tokio::time::{Instant, sleep_until, timeout_at};

const OBSERVATION_INTERVAL: Duration = Duration::from_millis(100);

impl<S: Store + 'static> Node<S> {
    /// Ask the current holder to move `agent` here and observe an active target epoch.
    /// The deadline is the local quiesce policy plus the placement prepare timeout.
    /// A timeout or cancellation stops waiting, not the move.
    ///
    /// # Errors
    /// Returns a locally detectable refusal, a store error, `HolderNotReachable` if
    /// the holder could not be dialed, or `MoveRequestTimedOut` if no target epoch was observed.
    pub fn request_move(
        &self,
        agent: &core_proto::AgentId,
        target: NodeId,
    ) -> impl Future<Output = Result<u64, NodeError>> + Send + 'static {
        let inner = Arc::clone(&self.inner);
        let log_id = core_log::hashes::log_id(agent);
        async move { inner.request_remote_move(log_id, target).await }
    }
}

impl<S: Store + 'static> super::Inner<S> {
    async fn request_remote_move(&self, log_id: LogId, target: NodeId) -> Result<u64, NodeError> {
        if target != self.id {
            return Err(NodeError::Refused("requester_not_target".into()));
        }
        let record = self
            .record(log_id)?
            .ok_or_else(|| NodeError::Refused("not_holder".into()))?;
        if record.may_append(&target) {
            return Ok(record.epoch.n);
        }
        if self.member_draining(target) {
            return Err(NodeError::Refused(super::drain::MEMBER_DRAINING.into()));
        }
        let view = self.membership.view();
        let holder = record.epoch.claimant;
        if record.may_append(&holder) {
            check_request(&record, &view, &holder, &target)
                .map_err(|reason| NodeError::Refused(reason.code().into()))?;
            let facts = self.target_facts(log_id, Some(record.tip))?;
            // The source's parity is unknown here. Check just the local target facts.
            check_move(
                (core_log::allowlist::STORE_FORMAT, &self.parity),
                &view,
                &target,
                &facts,
            )
            .map_err(|reason| NodeError::Refused(reason.code().into()))?;
        }
        let mut refusals = self.prepare_refusals.subscribe();
        let budget = view
            .policy()
            .quiesce_timeout_ms
            .saturating_add(PREPARE_TIMEOUT_MS);
        let deadline = Instant::now() + Duration::from_millis(budget);
        if record.may_append(&holder) {
            let body = wire::encode_place(&PlaceMessage::MoveRequest { log_id, target });
            let addr = self.addr(holder);
            let send_deadline =
                deadline.min(Instant::now() + Duration::from_millis(PREPARE_TIMEOUT_MS));
            let link = timeout_at(
                send_deadline,
                self.carrier.dial_stream(&addr, wire::PLACE_ALPN),
            )
            .await
            .ok()
            .and_then(Result::ok)
            .ok_or(NodeError::HolderNotReachable)?;
            // Once a write is attempted, an error does not prove the peer missed the frame.
            let _ = timeout_at(send_deadline, wire::exchange_on_stream(link.stream, body)).await;
        } else if record.holder() != Some(target) {
            return Err(NodeError::Refused("not_holder".into()));
        }
        loop {
            if let Some(current) = self.record(log_id)?
                && current.may_append(&target)
            {
                return Ok(current.epoch.n);
            }
            while let Ok((log, source, code)) = refusals.try_recv() {
                if log == log_id && source == record.epoch {
                    return Err(NodeError::Refused(code.into()));
                }
            }
            let now = Instant::now();
            if now >= deadline {
                return Err(NodeError::MoveRequestTimedOut);
            }
            sleep_until(deadline.min(now + OBSERVATION_INTERVAL)).await;
        }
    }
}

/// Placement-v1 P-30: only the active target itself may request, with execution and storage rights.
pub(crate) fn authorized(view: &MembershipView, from: NodeId, target: NodeId) -> bool {
    from == target
        && view.is_member(&from)
        && view.has_capability(&from, Capability::NODE_EXECUTE)
        && view.has_capability(&from, Capability::STORE)
}
