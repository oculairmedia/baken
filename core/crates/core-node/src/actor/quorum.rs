//! Voter promises, quorum retries and automatic failover for a single log.
use super::{Actor, NodeError, claim_epoch};
use core_log::{AgentLog, EpochOpen, Payload, Reason};
use core_membership::policy::Quorum;
use core_placement::failover::{
    FailoverDecision, FailoverInput, Liveness, PeerFacts, claim_retry_at, evaluate,
};
use core_placement::parity;
use core_placement::voter::{CastError, ClaimRequest, Tally, VoterView, cast_vote};
use core_placement::{PlaceMessage, PlacementRecord, SignedVote};
use core_store::Store;
use std::collections::BTreeMap;
use std::sync::Arc;

/// A failover claim waiting for a quorum certificate (C1 §5.8).
pub(super) struct PendingClaim {
    request: ClaimRequest,
    tally: Tally,
    attempt: u32,
    retry_at_ms: u64,
}

impl<S: Store + 'static> Actor<S> {
    /// Answers a `claim_request` as a voter (V1-V4): the promise is persisted in the same
    /// transaction that decides, and that transaction commits before the vote is sent.
    pub(super) fn vote(&mut self, request: &ClaimRequest) -> Option<PlaceMessage> {
        if request.log_id != self.log_id {
            return None;
        }
        let view = self.inner.membership.view();
        let me = self.me();
        let now = self.now();
        // V3 asks whether this voter heard the holder; a voter that is the holder hears itself.
        let holder_heard_ms = self.record().and_then(|r| r.holder()).and_then(|holder| {
            if holder == me {
                Some(now)
            } else {
                self.inner.last_heard(&holder)
            }
        });
        let judge = self.inner.judge();
        let log = AgentLog::new(self.log_id, &judge);
        let key = Arc::clone(&self.inner.key);
        let cast = self.inner.store.write(|txn| {
            let line = log.canonical_line(&*txn)?;
            let complete_seq = line.last().map_or(0, |e| e.seq);
            let voter = VoterView {
                me,
                policy: view.policy(),
                line: &line,
                complete_seq,
                holder_heard_ms,
                now_ms: now,
            };
            match cast_vote(txn, &key, request, &voter) {
                Ok(vote) => Ok(Ok(vote)),
                Err(CastError::Refused(refusal)) => Ok(Err(refusal.code())),
                // The store keeps one fork point per epoch and never lowers a promise (V1).
                Err(CastError::Store(
                    core_store::StoreError::Fenced { .. } | core_store::StoreError::Conflict(_),
                )) => Ok(Err("promised")),
                Err(CastError::Store(error)) => Err(NodeError::Store(error)),
                Err(CastError::Vote(_)) => Err(NodeError::Refused("vote".into())),
            }
        });
        match cast {
            Ok(Ok(vote)) => Some(PlaceMessage::ClaimVote { vote }),
            Ok(Err(reason)) => Some(PlaceMessage::ClaimRefused {
                reason: reason.to_owned(),
            }),
            Err(_) => None,
        }
    }

    /// Counts a vote for this node's pending claim; claims once the certificate is complete.
    pub(super) async fn on_vote(&mut self, vote: SignedVote) {
        let Some(claim) = &mut self.claim else {
            return;
        };
        if !claim.tally.add(vote) {
            return;
        }
        self.claim_if_certified().await;
    }

    async fn claim_if_certified(&mut self) {
        let Some(votes) = self.claim.as_ref().and_then(|c| c.tally.certificate()) else {
            return;
        };
        let Some(claim) = self.claim.take() else {
            return;
        };
        let Some(record) = self.record() else {
            return;
        };
        // The certificate is for exactly this parent and epoch; a changed log means a new claim.
        if record.tip != claim.request.parent
            || claim_epoch(&record, &self.me()) != claim.request.epoch
        {
            return;
        }
        let _ = self.claim_failover(&record, votes).await;
    }

    /// Asks every voter for a vote on a failover claim over the canonical tip (C1 §5.8), voting
    /// itself when it is a voter. Re-asks on `stagger_ms × 2^attempt`; after the last attempt it
    /// waits a full window.
    async fn request_votes(&mut self, record: &PlacementRecord, quorum: &Quorum) {
        let now = self.now();
        let me = self.me();
        let request = ClaimRequest {
            log_id: self.log_id,
            epoch: claim_epoch(record, &me),
            parent: record.tip,
            manual: false,
        };
        let same = self.claim.as_ref().is_some_and(|c| c.request == request);
        if same && self.claim.as_ref().is_some_and(|c| now < c.retry_at_ms) {
            return;
        }
        let view = self.inner.membership.view();
        let policy = view.policy();
        let attempt = self
            .claim
            .as_ref()
            .filter(|_| same)
            .map_or(0, |c| c.attempt + 1);
        let (attempt, retry_at_ms) = match claim_retry_at(policy, attempt, now) {
            Some(at) => (attempt, at),
            None => (0, now.saturating_add(policy.after_ms)),
        };
        // Votes already in stay valid for the same claim.
        let tally = match self.claim.take() {
            Some(claim) if same => claim.tally,
            _ => Tally::new(request, quorum.clone()),
        };
        self.claim = Some(PendingClaim {
            request,
            tally,
            attempt,
            retry_at_ms,
        });
        self.ask_voters(request, quorum);
        self.claim_if_certified().await;
    }

    fn ask_voters(&mut self, request: ClaimRequest, quorum: &Quorum) {
        let me = self.me();
        let message = PlaceMessage::ClaimRequest {
            log_id: request.log_id,
            epoch: request.epoch,
            parent: request.parent,
            reason: Reason::Failover,
        };
        for voter in &quorum.voters {
            if *voter == me {
                if let Some(PlaceMessage::ClaimVote { vote }) = self.vote(&request)
                    && let Some(claim) = &mut self.claim
                {
                    claim.tally.add(vote);
                }
            } else {
                self.inner.send_place(*voter, &message);
            }
        }
    }

    fn peer_facts(&self) -> PeerFacts {
        let mut facts = PeerFacts {
            classes: self.inner.config.peer_classes.clone(),
            complete_seq: BTreeMap::new(),
        };
        facts.classes.insert(self.me(), self.inner.config.class);
        facts
    }

    fn runtime_parity_matches(&self) -> bool {
        let line = self.inner.canonical(self.log_id, None).unwrap_or_default();
        let latest_checkpoint = line.iter().rev().find_map(|(_, p)| match p {
            Payload::Checkpoint(c) => Some(c.runtime_parity.as_str()),
            _ => None,
        });

        parity::matches_latest_checkpoint(latest_checkpoint, &self.inner.parity)
    }

    pub(super) async fn consider_failover(&mut self) {
        let Some(record) = self.record() else {
            return;
        };
        let watched = match record.state {
            core_store::PlacementState::Active => record.epoch.claimant,
            core_store::PlacementState::SealedTo(next) => next.claimant,
            _ => return,
        };
        let view = self.inner.membership.view();
        let facts = self.peer_facts();
        let parity_matches = self.runtime_parity_matches();
        let input = FailoverInput {
            view: &view,
            placement: &record,
            me: self.me(),
            facts: &facts,
            liveness: Liveness {
                last_heard_ms: self.inner.last_heard(&watched).unwrap_or(self.started_ms),
                last_dial_failure_ms: self.inner.last_dial_failure(&watched),
                peer_heard_ms: None,
            },
            runtime_parity_matches: parity_matches,
            now_ms: self.now(),
        };
        if let FailoverDecision::Claim { .. } = evaluate(&input) {
            match &view.policy().quorum {
                None => {
                    let _ = self.claim_failover(&record, Vec::new()).await;
                }
                Some(quorum) => self.request_votes(&record, quorum).await,
            }
        } else {
            // The holder came back, the log moved on, or this node is no longer due.
            self.claim = None;
        }
    }

    /// Claims by failover over the canonical tip (with the quorum certificate when the policy has
    /// one), then materializes and takes over.
    async fn claim_failover(
        &mut self,
        record: &PlacementRecord,
        votes: Vec<core_proto::bcbor::Value>,
    ) -> Result<(), NodeError> {
        let open = EpochOpen {
            votes,
            ..self.open_over(record, Reason::Failover)
        };
        self.claim_and_install(record, &open).await
    }
}
