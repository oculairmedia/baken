//! The catalog node: a samod repository on the node store, behind the access gate, served on
//! `meridian/automerge-repo/1` through core-carrier.
//!
//! - Layer 0 is [`CatalogAccess`], a [`core_carrier::AccessHook`] over the current [`CatalogPolicy`]: members and
//!   notebook-grant principals pass, others are closed `4403 peer_not_allowed` before any handler.
//! - Layer 1 is the link driver: the principal is the carrier's verified peer, the policy standing is
//!   taken at admission, and a membership change that moves it closes the link (`4403` on revoke,
//!   `4409 caps_changed` otherwise).
//! - Layer 2 is [`DocGate`] on every frame in both directions.
//!
//! Frames are a u32 big-endian length and one samod message, at most 4 MiB, on the link's one byte
//! stream (`tokio_util`'s length-delimited codec). The driver reads the clock; the gate does not.

mod documents;
mod transport;

use std::sync::{Arc, Mutex, PoisonError};
use std::time::{SystemTime, UNIX_EPOCH};

use core_carrier::{AppClose, LinkClosure, StreamLink};
use core_proto::NodeId;
use core_proto::alpn::Alpn;
use core_proto::closure::Closure;
use core_store::{DocId, Store};
use futures::{SinkExt, StreamExt};
use samod::{PeerId, Repo};
use tokio::sync::{broadcast, watch};
use tokio_util::codec::{Framed, LengthDelimitedCodec};

use crate::gate::{DocGate, GateAccess, QuarantineReason, Verdict};
use crate::ids::{DocClass, doc_id_of};
use crate::policy::{Access, CatalogPolicy, DocPolicy, Standing, closures, standing_change};
use crate::runtime::CatalogTasks;
use crate::storage::KvSamodStorage;
use crate::wire::MAX_FRAME;

/// The ALPN the catalog is served on.
pub const ALPN: &[u8] = Alpn::AutomergeRepo.as_bytes();

/// Something the catalog reports to the node (and the shell).
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CatalogEvent {
    /// A peer sent changes it may not make, or malformed ones (`catalog_violation`).
    Violation {
        /// The principal.
        principal: NodeId,
        /// The document.
        doc_id: DocId,
        /// The quarantine reason.
        reason: QuarantineReason,
    },
    /// A link ended.
    LinkClosed {
        /// The principal.
        principal: NodeId,
        /// How it ended.
        closure: LinkClosure,
    },
}

/// The wall clock in milliseconds, as the driver reads it.
pub type Clock = Arc<dyn Fn() -> u64 + Send + Sync>;

/// The system clock.
#[must_use]
pub fn system_clock() -> Clock {
    Arc::new(|| {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |elapsed| {
                u64::try_from(elapsed.as_millis()).unwrap_or(u64::MAX)
            })
    })
}

struct Shared<S> {
    ours: NodeId,
    repo: Repo,
    tasks: CatalogTasks,
    store: Arc<S>,
    policy: watch::Sender<Arc<CatalogPolicy>>,
    events: broadcast::Sender<CatalogEvent>,
    clock: Clock,
    links: Mutex<Vec<Arc<dyn core_carrier::LinkControl>>>,
    // None once stop begins. The repository owns each dialer until its handle is closed.
    dialers: Mutex<Option<Vec<samod::DialerHandle>>>,
}

/// One node's catalog: its samod repository, policy and links.
pub struct CatalogNode<S> {
    shared: Arc<Shared<S>>,
}

impl<S> Clone for CatalogNode<S> {
    fn clone(&self) -> Self {
        Self {
            shared: Arc::clone(&self.shared),
        }
    }
}

/// Layer 0: the [`core_carrier::AccessHook`] over the current policy.
#[derive(Clone)]
pub struct CatalogAccess {
    policy: watch::Receiver<Arc<CatalogPolicy>>,
}

/// The [`core_carrier::StreamHandler`] for [`ALPN`]: hands each accepted link to samod through the gate.
pub struct CatalogProtocol<S> {
    node: CatalogNode<S>,
}

/// samod's announce policy over the current catalog policy. samod's peer id is bound to the
/// authenticated endpoint id by the gate, so the outbound filter and this agree.
#[derive(Clone)]
struct Announce(watch::Receiver<Arc<CatalogPolicy>>);

impl samod::AnnouncePolicy for Announce {
    fn should_announce(
        &self,
        doc_id: samod::DocumentId,
        peer_id: PeerId,
    ) -> impl Future<Output = bool> + Send + 'static {
        let policy = Arc::clone(&self.0.borrow());
        let allowed = match (doc_id_of(&doc_id), peer_id.as_str().parse::<NodeId>()) {
            (Ok(doc), Ok(peer)) => policy.may(&peer, &doc) >= Access::Read,
            _ => false,
        };
        async move { allowed }
    }
}

impl<S: Store + 'static> CatalogNode<S> {
    /// Starts the catalog of node `ours` on `store`, under `policy`. samod's peer id is the endpoint
    /// id hex.
    pub async fn start(ours: NodeId, store: Arc<S>, policy: CatalogPolicy, clock: Clock) -> Self {
        let (policy, receiver) = watch::channel(Arc::new(policy));
        let tasks = CatalogTasks::default();
        let repo = Repo::build_tokio()
            .with_runtime(tasks.runtime())
            .with_storage(KvSamodStorage::new(Arc::clone(&store)))
            .with_peer_id(PeerId::from(ours.to_hex()))
            .with_announce_policy(Announce(receiver))
            .load()
            .await;
        let (events, _) = broadcast::channel(256);
        Self {
            shared: Arc::new(Shared {
                ours,
                repo,
                tasks,
                store,
                policy,
                events,
                clock,
                links: Mutex::new(Vec::new()),
                dialers: Mutex::new(Some(Vec::new())),
            }),
        }
    }

    /// This node's id.
    #[must_use]
    pub fn id(&self) -> NodeId {
        self.shared.ours
    }

    /// The current policy.
    #[must_use]
    pub fn policy(&self) -> Arc<CatalogPolicy> {
        Arc::clone(&self.shared.policy.borrow())
    }

    /// Replaces the policy (after a membership op, a registry change or a grants change). Every
    /// link whose principal's standing moved is closed.
    pub fn set_policy(&self, policy: CatalogPolicy) {
        self.shared.policy.send_replace(Arc::new(policy));
    }

    /// Catalog events.
    #[must_use]
    pub fn events(&self) -> broadcast::Receiver<CatalogEvent> {
        self.shared.events.subscribe()
    }
}

/// The access the gate sees for one principal under the current policy.
struct LinkAccess<'a> {
    policy: &'a CatalogPolicy,
    principal: NodeId,
    ours: NodeId,
}

impl GateAccess for LinkAccess<'_> {
    fn peer(&self, doc: &DocId) -> Option<(DocClass, Access)> {
        let class = self.policy.class(doc)?;
        Some((class, self.policy.may(&self.principal, doc)))
    }

    fn local(&self, doc: &DocId) -> Access {
        self.policy.may(&self.ours, doc)
    }
}

struct Driver<S> {
    shared: Arc<Shared<S>>,
    principal: NodeId,
    gate: DocGate,
    admitted: Standing,
}

impl<S: Store + 'static> Driver<S> {
    async fn run(
        mut self,
        link: StreamLink,
        mut policy: watch::Receiver<Arc<CatalogPolicy>>,
        to_samod: futures::channel::mpsc::UnboundedSender<Vec<u8>>,
        mut from_samod: futures::channel::mpsc::UnboundedReceiver<Vec<u8>>,
    ) {
        let control = link.control;
        let codec = LengthDelimitedCodec::builder()
            .length_field_length(4)
            .max_frame_length(MAX_FRAME)
            .new_codec();
        let mut framed = Framed::new(link.stream, codec);
        loop {
            tokio::select! {
                inbound = framed.next() => match inbound {
                    Some(Ok(frame)) => {
                        if let Some(close) = self.inbound(&frame, &policy, &to_samod, &mut framed).await {
                            control.close(close.into());
                            break;
                        }
                    }
                    Some(Err(error)) => {
                        let close = if error.kind() == std::io::ErrorKind::InvalidData {
                            closures::FRAME_TOO_LARGE
                        } else {
                            closures::MALFORMED_FRAME
                        };
                        if control.closure().is_none() {
                            control.close(close.into());
                        }
                        break;
                    }
                    None => break,
                },
                outbound = from_samod.next() => {
                    let Some(frame) = outbound else {
                        if control.closure().is_none() {
                            control.close(AppClose::closed());
                        }
                        break;
                    };
                    let current = Arc::clone(&policy.borrow());
                    let access = self.access(&current);
                    let bytes = match self.gate.outbound(&frame, &access) {
                        Verdict::PassOriginal => frame,
                        Verdict::PassRewritten(bytes) => bytes,
                        _ => continue,
                    };
                    if framed.send(bytes::Bytes::from(bytes)).await.is_err() {
                        break;
                    }
                }
                changed = policy.changed() => {
                    if changed.is_err() {
                        break;
                    }
                    let standing = policy.borrow_and_update().standing(&self.principal);
                    if let Some(close) = standing_change(&self.admitted, &standing) {
                        control.close(close.into());
                        break;
                    }
                }
                closure = control.closed() => {
                    let _ = closure;
                    break;
                }
            }
        }
        drop(to_samod);
        let closure = control.closure().unwrap_or(LinkClosure::Lost);
        self.shared
            .links
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .retain(|other| !Arc::ptr_eq(other, &control));
        let _ = self.shared.events.send(CatalogEvent::LinkClosed {
            principal: self.principal,
            closure,
        });
    }

    fn access<'a>(&self, policy: &'a CatalogPolicy) -> LinkAccess<'a> {
        LinkAccess {
            policy,
            principal: self.principal,
            ours: self.shared.ours,
        }
    }

    /// Handles one inbound frame; `Some(close)` ends the link.
    async fn inbound<T>(
        &mut self,
        frame: &[u8],
        policy: &watch::Receiver<Arc<CatalogPolicy>>,
        to_samod: &futures::channel::mpsc::UnboundedSender<Vec<u8>>,
        framed: &mut Framed<T, LengthDelimitedCodec>,
    ) -> Option<Closure>
    where
        T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
    {
        let current = Arc::clone(&policy.borrow());
        let now = (self.shared.clock)();
        let decision = {
            let access = self.access(&current);
            self.gate.inbound(frame, &access, now)
        };
        if let Some(quarantined) = decision.quarantine {
            let store = Arc::clone(&self.shared.store);
            let principal = self.principal;
            let row = quarantined.clone();
            let _ = tokio::task::spawn_blocking(move || {
                store.write(|txn| crate::quarantine::record(txn, &principal, &row, now))
            })
            .await;
            let _ = self.shared.events.send(CatalogEvent::Violation {
                principal: self.principal,
                doc_id: quarantined.doc_id,
                reason: quarantined.reason,
            });
        }
        match decision.verdict {
            Verdict::PassOriginal => {
                let _ = to_samod.unbounded_send(frame.to_vec());
                None
            }
            Verdict::PassRewritten(bytes) => {
                let _ = to_samod.unbounded_send(bytes);
                None
            }
            Verdict::Drop => None,
            Verdict::Reply(bytes) => {
                let _ = framed.send(bytes::Bytes::from(bytes)).await;
                None
            }
            Verdict::Close(close) => Some(close),
        }
    }
}
