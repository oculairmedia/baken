//! Receive one entries frame, then evaluate, acknowledge and publish in that order.
use super::{Session, SessionEvent};
use crate::PENDING_PER_LOG;
use crate::agent_log::{AgentLog, Evaluation, Incoming, LogError, Received};
use crate::header::SignedEntry;
use crate::judge::ClaimJudge;
use crate::payload::kind;
use crate::value::Pos;
use crate::wire::{Message, WirePayload};
use core_store::{EntryHash, LogStore, StoreError};
use std::collections::BTreeMap;

pub(super) struct Batch<'a> {
    session: &'a mut Session,
    events: &'a mut Vec<SessionEvent>,
    stored: Vec<EntryHash>,
    evaluate: bool,
}

impl<'a> Batch<'a> {
    pub(super) fn new(session: &'a mut Session, events: &'a mut Vec<SessionEvent>) -> Self {
        Self {
            session,
            events,
            stored: Vec::new(),
            evaluate: false,
        }
    }

    pub(super) fn receive<S: LogStore + ?Sized, J: ClaimJudge + ?Sized>(
        mut self,
        store: &mut S,
        log: &AgentLog<'_, J>,
        entries: Vec<(Vec<u8>, WirePayload)>,
    ) -> Result<(), StoreError> {
        let log_id = log.log_id();
        let mut taken: BTreeMap<core_proto::Epoch, Pos> = BTreeMap::new();
        for (bytes, payload) in entries {
            let entry = match SignedEntry::from_bytes(&bytes) {
                Ok(entry) => entry,
                Err(error) => {
                    let error = LogError::Header(error);
                    self.session.reject(log_id, &error, self.events);
                    continue;
                }
            };
            let header = entry.header();
            let pos = Pos {
                seq: header.seq,
                hash: entry.hash(),
            };
            taken
                .entry(header.epoch)
                .and_modify(|p| {
                    if pos.seq > p.seq {
                        *p = pos;
                    }
                })
                .or_insert(pos);
            let incoming = match payload {
                WirePayload::Inline(bytes) => Incoming::Inline(bytes),
                WirePayload::ByHash => Incoming::ByHash,
                WirePayload::Pruned => Incoming::Pruned,
            };
            self.accept(store, log, (entry, incoming))?;
        }
        self.evaluate_if_needed(store, log)?;
        for (epoch, complete) in &taken {
            self.session.control.push_back(Message::Ack {
                log_id,
                epoch: *epoch,
                complete: *complete,
            });
        }
        for epoch in taken.keys() {
            self.session.recheck(store, log_id, *epoch)?;
        }
        if !self.stored.is_empty() {
            self.events.push(SessionEvent::Stored {
                log_id,
                entries: self.stored,
            });
        }
        Ok(())
    }

    fn evaluate_if_needed<S: LogStore + ?Sized, J: ClaimJudge + ?Sized>(
        &mut self,
        store: &mut S,
        log: &AgentLog<'_, J>,
    ) -> Result<(), StoreError> {
        let log_id = log.log_id();
        if self.evaluate {
            let evaluation = match log.evaluate(store) {
                Ok(evaluation) => evaluation,
                Err(LogError::Store(error)) => return Err(error),
                Err(error) => {
                    self.session.reject(log_id, &error, self.events);
                    Evaluation::default()
                }
            };
            self.events.push(SessionEvent::Evaluated {
                log_id,
                evaluation: Box::new(evaluation),
            });
        }
        Ok(())
    }
    fn accept<S: LogStore + ?Sized, J: ClaimJudge + ?Sized>(
        &mut self,
        store: &mut S,
        log: &AgentLog<'_, J>,
        item: (SignedEntry, Incoming),
    ) -> Result<(), StoreError> {
        let log_id = log.log_id();
        let mut stack = vec![item];
        while let Some((entry, incoming)) = stack.pop() {
            match log.receive(store, &entry, &incoming) {
                Ok(Received::Stored { simple }) => {
                    self.evaluate |= !simple;
                    self.stored.push(entry.hash());
                    if let Some(children) = self
                        .session
                        .pending
                        .get_mut(&log_id)
                        .and_then(|p| p.remove(&entry.hash()))
                    {
                        stack.extend(children);
                    }
                }
                Ok(Received::PayloadAttached) => {
                    self.evaluate |= entry.header().kind == kind::EPOCH_OPEN
                        || entry.header().kind == kind::EPOCH_SEAL;
                }
                Ok(Received::Duplicate) => {}
                Ok(Received::Pending { missing }) => {
                    self.defer(store, missing, (entry, incoming))?;
                }
                Err(LogError::Store(error)) => return Err(error),
                Err(error) => self.session.reject(log_id, &error, self.events),
            }
        }
        Ok(())
    }

    fn defer<S: LogStore + ?Sized>(
        &mut self,
        store: &S,
        missing: EntryHash,
        (entry, incoming): (SignedEntry, Incoming),
    ) -> Result<(), StoreError> {
        let log_id = entry.header().log_id;
        let buffer = self.session.pending.entry(log_id).or_default();
        let count: usize = buffer.values().map(Vec::len).sum();
        if count >= PENDING_PER_LOG {
            self.session.pending.remove(&log_id);
            self.session.rewant_log(store, log_id)?;
        } else {
            let epoch = entry.header().epoch;
            let is_open = entry.header().kind == kind::EPOCH_OPEN;
            buffer.entry(missing).or_default().push((entry, incoming));
            // The parent sits on a branch this side never asked for: want the whole
            // epoch (a plain entry's parent shares its epoch), or, for an open, every
            // segment the peer announced.
            if is_open {
                let epochs: Vec<core_proto::Epoch> = self
                    .session
                    .peer_segments
                    .keys()
                    .filter(|(log, _)| *log == log_id)
                    .map(|(_, e)| *e)
                    .collect();
                for epoch in epochs {
                    self.session.want_whole(log_id, epoch);
                }
            } else {
                self.session.want_whole(log_id, epoch);
            }
        }
        Ok(())
    }
}
