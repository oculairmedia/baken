//! [`CoreNode`]: one Baken node behind the boundary.

use std::future::Future;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use core_carrier::{Carrier, NodeAddr, VerifiedPeer};
use core_carrier_iroh::{IrohConfig, IrohNode};
use core_catalog::{DocUrl, ViewContext};
use core_membership::{OpId, SignedOp};
use core_node::desktop::{Event, Session};
use core_node::{MoveOptions, Node, NodeConfig};
use core_proto::AgentId;
use core_proto::crypto::NodeKey;
use core_store::Store as _;
use core_store_sqlite::SqliteStore;
use tokio::runtime::Handle;
use tokio::sync::{OwnedMutexGuard, broadcast, oneshot};

use crate::error::CoreError;
use crate::hooks::{HostAdapter, PlatformEvents, PlatformHooks, RuntimeHost};
use crate::ops::{SignedMembershipOp, decode_envelopes};
use crate::records::{
    CatalogDocument, CatalogHolding, CoreBinding, FailoverSetting, FeedAppendRequest, LogPosition,
    MembershipView, MoveCheck, NodeEvent, NodeInfo, NodeOptions, PeerAddress, PeerPresence,
    PlacementStatus, ReplicationStatus, TakeoverOutcome, held_view, parse_hex32, parse_node_id,
    presence_view,
};
use crate::stream::{
    CatalogEvent, CatalogEventListener, HeldAgentsListener, MembershipListener, NodeEventListener,
    PresenceListener, ReplicationListener, TaskHandle, forward, forward_watch,
};
use crate::transport::{LateCarrier, Transport};

/// The node's SQLite store, inside its data directory.
const STORE_FILE: &str = "node.sqlite";

/// The quiesce timeout of a move `move_agent` starts: how long the source waits for the agent's
/// turn to end before the move aborts.
const MOVE_QUIESCE_TIMEOUT_MS: u64 = 30_000;

/// How long `stop` waits for calls still in flight before it lets the last of them stop the node.
const STOP_DRAIN: Duration = Duration::from_secs(5);

/// A running node and what its transport bound.
struct Running {
    desktop: Option<Arc<Session>>,
    node: Node<SqliteStore>,
    runtime: Handle,
    endpoint: Option<Arc<IrohNode>>,
    network: Option<core_carrier::in_process::InProcessNetwork>,
    platform: Arc<PlatformEvents>,
}

/// Runs `future` on the node's runtime and waits for it from whatever executor polls the caller
/// (Kotlin's coroutine dispatcher), so no foreign thread ever runs core code that needs tokio.
async fn hop<T: Send + 'static>(
    runtime: &Handle,
    future: impl Future<Output = T> + Send + 'static,
) -> Result<T, CoreError> {
    runtime.spawn(future).await.map_err(|_| CoreError::Stopped)
}

/// One Baken node: its own tokio runtime, store, membership, catalog, agent actors and transport.
/// Create it, `start` it, `stop` it; it can start again after a stop.
#[derive(uniffi::Object)]
pub struct CoreNode {
    options: NodeOptions,
    constellation: OpId,
    membership_ops: Vec<SignedOp>,
    transport: Transport,
    host: Arc<dyn RuntimeHost>,
    hooks: Arc<dyn PlatformHooks>,
    lifecycle: Arc<tokio::sync::Mutex<()>>,
    running: Mutex<Option<Arc<Running>>>,
    attempts: Mutex<std::collections::BTreeSet<String>>,
    events: broadcast::Sender<NodeEvent>,
}

impl CoreNode {
    fn current(&self) -> Result<Arc<Running>, CoreError> {
        self.running
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
            .ok_or(CoreError::NotRunning)
    }

    /// Reads the running node's membership through `read`.
    fn read_membership<T>(
        &self,
        read: impl FnOnce(&core_node::membership::Membership) -> T,
    ) -> Result<T, CoreError> {
        Ok(read(self.current()?.node.membership()))
    }

    fn config(&self, key: Arc<NodeKey>) -> Result<NodeConfig, CoreError> {
        let options = &self.options;
        let mut config = NodeConfig::new(
            key,
            PathBuf::from(&options.backend_dir),
            PathBuf::from(&options.data_dir),
            self.constellation,
            self.membership_ops.clone(),
        );
        config.class = options.class.into();
        config.app_version.clone_from(&options.app_version);
        config.worker_threads = usize::try_from(options.worker_threads).unwrap_or(1).max(1);
        config.tick = Duration::from_millis(options.tick_ms.max(1));
        config.watch_debounce = Duration::from_millis(options.watch_debounce_ms);
        config.bindings = options
            .bindings
            .as_ref()
            .map(crate::NodeBindings::to_core)
            .transpose()?;
        Ok(config)
    }

    async fn node_key(&self) -> Result<[u8; 32], CoreError> {
        let secret = self
            .hooks
            .node_secret_key()
            .await
            .map_err(|error| CoreError::Platform {
                detail: error.to_string(),
            })?;
        secret.try_into().map_err(|_| CoreError::Platform {
            detail: "the node secret key is not 32 bytes".into(),
        })
    }

    /// Binds the transport for a started node: serves its protocols on the in-process network,
    /// or binds its iroh endpoint and hands the endpoint's carrier to the node.
    async fn bind(
        &self,
        node: &Node<SqliteStore>,
        secret: [u8; 32],
        late: &LateCarrier,
        desktop: Option<&Arc<Session>>,
    ) -> Result<
        (
            Option<Arc<IrohNode>>,
            Option<core_carrier::in_process::InProcessNetwork>,
        ),
        CoreError,
    > {
        match &self.transport {
            Transport::InProcess { network } => {
                network.inner.serve(node.id(), node.protocols());
                Ok((None, Some(network.inner.clone())))
            }
            Transport::Iroh { bind_addr, relays } => {
                let config = IrohConfig {
                    secret_key: secret,
                    bind: parse_bind(bind_addr)?,
                    relays: relays.clone(),
                    idle_timeout: None,
                };
                let bound = if let Some(session) = desktop {
                    hop(
                        &node.runtime(),
                        IrohNode::bind_direct(config, node.desktop_protocols(Arc::clone(session))),
                    )
                    .await?
                } else {
                    hop(&node.runtime(), IrohNode::bind(config, node.protocols())).await?
                };
                let bound = bound.map_err(|error| CoreError::Transport {
                    detail: error.to_string(),
                })?;
                late.bind(bound.carrier());
                Ok((Some(Arc::new(bound)), None))
            }
        }
    }
}

// Field order keeps the lifecycle guard held while an undelivered store is closed.
struct PreparedNodeStore {
    store: SqliteStore,
    lifecycle: OwnedMutexGuard<()>,
}

// UniFFI can poll start on a foreign executor before the node has a Tokio runtime.
async fn prepare_node_store(
    data_dir: PathBuf,
    lifecycle: OwnedMutexGuard<()>,
) -> Result<PreparedNodeStore, CoreError> {
    let (ready, result) = oneshot::channel();
    std::thread::Builder::new()
        .name("baken-store-open".into())
        .spawn(move || {
            let prepared =
                open_node_store(&data_dir).map(|store| PreparedNodeStore { store, lifecycle });
            let _ = ready.send(prepared);
        })
        .map_err(|error| CoreError::Store {
            detail: format!("store worker: {error}"),
        })?;
    result.await.map_err(|_| CoreError::Stopped)?
}

fn open_node_store(data_dir: &Path) -> Result<SqliteStore, CoreError> {
    std::fs::create_dir_all(data_dir).map_err(|error| CoreError::Store {
        detail: format!("data dir: {error}"),
    })?;
    Ok(SqliteStore::open(data_dir.join(STORE_FILE))?)
}

fn parse_bind(text: &str) -> Result<SocketAddr, CoreError> {
    text.parse()
        .map_err(|_| CoreError::invalid(format!("not an ip:port: {text}")))
}

#[uniffi::export]
impl CoreNode {
    /// A node with these options, transport and platform implementations. Nothing runs until
    /// `start`.
    ///
    /// # Errors
    ///
    /// [`CoreError::InvalidArgument`] when the constellation id, an op envelope or the iroh bind
    /// address does not parse.
    #[uniffi::constructor]
    pub fn new(
        options: NodeOptions,
        transport: Transport,
        host: Arc<dyn RuntimeHost>,
        hooks: Arc<dyn PlatformHooks>,
    ) -> Result<Arc<Self>, CoreError> {
        let constellation = OpId::from_bytes(parse_hex32("constellation", &options.constellation)?);
        let membership_ops = decode_envelopes(&options.membership_ops)?;
        if let Transport::Iroh { bind_addr, .. } = &transport {
            parse_bind(bind_addr)?;
        }
        let (events, _) = broadcast::channel(64);
        Ok(Arc::new(Self {
            options,
            constellation,
            membership_ops,
            transport,
            host,
            hooks,
            lifecycle: Arc::new(tokio::sync::Mutex::new(())),
            running: Mutex::new(None),
            attempts: Mutex::default(),
            events,
        }))
    }

    /// Starts the node: asks the platform for the node key, opens the store, starts the node's
    /// runtime, binds the transport and attaches the platform's events. Returns the node id, hex.
    ///
    /// # Errors
    ///
    /// Invalid arguments for malformed local bindings, AlreadyRunning for a live node,
    /// a platform error when the key cannot be obtained,
    /// [`CoreError::Store`], [`CoreError::Refused`] when the backend is already in use or cannot be
    /// locked, and [`CoreError::Transport`] when the endpoint cannot bind.
    pub async fn start(&self) -> Result<String, CoreError> {
        self.start_mode(None).await
    }
}

/// Ordered events for one generation; disconnection is terminal.
#[derive(uniffi::Enum, Debug, PartialEq, Eq)]
pub enum DesktopLinkEvent {
    /// The pinned peer echoed this attempt.
    Matched,
    /// Invalid or timed-out handshake.
    Mismatched,
    /// Closed permanently.
    Disconnected,
}

impl CoreNode {
    fn session(&self, id: &str) -> Result<Arc<Session>, CoreError> {
        self.current()?
            .desktop
            .clone()
            .filter(|s| s.matches(id))
            .ok_or_else(|| CoreError::invalid("unknown desktop session"))
    }
    async fn start_mode(&self, desktop: Option<Arc<Session>>) -> Result<String, CoreError> {
        let lifecycle = Arc::clone(&self.lifecycle).lock_owned().await;
        if self.current().is_ok() {
            return Err(CoreError::AlreadyRunning);
        }
        let secret = self.node_key().await?;
        let key = Arc::new(NodeKey::from_seed(&secret));
        let id = key.node_id();
        let config = self.config(key)?;
        let PreparedNodeStore {
            store,
            lifecycle: _lifecycle,
        } = prepare_node_store(config.data_dir.clone(), lifecycle).await?;
        let store = Arc::new(store);
        let late = Arc::new(LateCarrier::new(id, desktop.clone()));
        let carrier: Arc<dyn Carrier> = match &self.transport {
            Transport::InProcess { network } => {
                Arc::new(network.inner.carrier(VerifiedPeer::Node(id)))
            }
            Transport::Iroh { .. } => Arc::clone(&late) as Arc<dyn Carrier>,
        };
        let host = Arc::new(HostAdapter(Arc::clone(&self.host)));
        let node = Node::start(config, store, carrier, host).await?;
        let (endpoint, network) = match self.bind(&node, secret, &late, desktop.as_ref()).await {
            Ok(bound) => bound,
            Err(error) => {
                node.shutdown().await;
                return Err(error);
            }
        };
        let runtime = node.runtime();
        if let (Some(session), Some(bound)) = (desktop.clone(), endpoint.clone()) {
            runtime.spawn(async move {
                session.ended().await;
                bound.shutdown().await;
            });
        }
        let platform = Arc::new(PlatformEvents::new(
            self.events.clone(),
            runtime.clone(),
            node.link_activity(),
            endpoint.clone(),
        ));
        *self.running.lock().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(Running {
            desktop,
            node,
            runtime,
            endpoint,
            network,
            platform: Arc::clone(&platform),
        }));
        self.hooks.attach(platform);
        Ok(id.to_hex())
    }
}

#[uniffi::export]
impl CoreNode {
    /// Start a single-use generation. The existing Iroh transport supplies the fixed local bind.
    /// A listener is armed on return; the dialing side starts the exchange automatically.
    /// Stop the previous generation before replacement, including after disconnect.
    /// # Errors
    /// Rejects non-direct transports, invalid pins, reused attempts and start failures.
    pub async fn start_desktop(
        &self,
        peer: PeerAddress,
        session: String,
        add: String,
        dialer: bool,
    ) -> Result<String, CoreError> {
        let Transport::Iroh { bind_addr, relays } = &self.transport else {
            return Err(CoreError::invalid("requires Iroh"));
        };
        let local = parse_bind(bind_addr)?;
        let remote = peer.to_core()?;
        let fixed =
            |a: &SocketAddr| a.port() != 0 && !a.ip().is_unspecified() && !a.ip().is_multicast();
        if !fixed(&local)
            || !remote.direct.iter().all(fixed)
            || !(relays.is_empty() || relays == &["none"])
        {
            return Err(CoreError::invalid("requires fixed direct addresses"));
        }
        let attempt = Session::new(remote, &session, &add, dialer)
            .ok_or_else(|| CoreError::invalid("invalid desktop attempt"))?;
        if !self
            .attempts
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(session)
        {
            return Err(CoreError::invalid("reused desktop attempt"));
        }
        let id = self.start_mode(Some(Arc::clone(&attempt))).await?;
        if dialer {
            let running = self.current()?;
            let carrier = running
                .endpoint
                .as_ref()
                .ok_or(CoreError::Stopped)?
                .carrier();
            running.runtime.spawn(async move {
                attempt.dial(&carrier).await;
            });
        }
        Ok(id)
    }
    /// Wait for one event; null after the final disconnect. Use one consumer per session.
    /// # Errors
    /// Invalid or stopped generation.
    pub async fn next_desktop_event(
        &self,
        session: String,
    ) -> Result<Option<DesktopLinkEvent>, CoreError> {
        Ok(self
            .session(&session)?
            .next()
            .await
            .map(|event| match event {
                Event::Matched => DesktopLinkEvent::Matched,
                Event::Mismatched => DesktopLinkEvent::Mismatched,
                Event::Disconnected => DesktopLinkEvent::Disconnected,
            }))
    }
    /// Open the normal protocol gates only after durable shell acknowledgement.
    /// # Errors
    /// Unknown, unmatched or ended attempt.
    pub fn authorize_desktop(&self, session: String) -> Result<(), CoreError> {
        if self.session(&session)?.authorize() {
            Ok(())
        } else {
            Err(CoreError::invalid("desktop not matched"))
        }
    }
    /// Publish the local agent readiness for a live desktop session.
    /// # Errors
    /// Unknown agent, invalid state or stale session.
    pub fn set_desktop_readiness(
        &self,
        agent: String,
        session: String,
        state: String,
    ) -> Result<(), CoreError> {
        let running = self.current()?;
        let agent = AgentId::new(agent);
        let attempt = running
            .desktop
            .as_ref()
            .filter(|s| s.matches(&session))
            .ok_or_else(|| CoreError::invalid("unknown desktop session"))?;
        if running.node.placement(&agent)?.is_none() {
            return Err(CoreError::invalid("unknown agent"));
        }
        if !attempt.set_readiness(&agent, &state) {
            return Err(CoreError::invalid("invalid readiness or inactive session"));
        }
        Ok(())
    }
    /// Permanently fence this attempt and close the endpoint. Call stop before restarting.
    /// # Errors
    /// Invalid or stopped generation.
    pub fn end_desktop(&self, session: String) -> Result<(), CoreError> {
        self.session(&session)?.end();
        Ok(())
    }

    /// Stops the node: detaches the platform's events, closes the transport, stops every agent
    /// actor and the catalog, then the node's runtime. Every stream of the node ends. Stopping a
    /// node that is not running does nothing.
    ///
    /// # Errors
    ///
    /// None today; the signature leaves room for a stop that can fail.
    pub async fn stop(&self) -> Result<(), CoreError> {
        let _lifecycle = self.lifecycle.lock().await;
        let Some(running) = self
            .running
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take()
        else {
            return Ok(());
        };
        if let Some(session) = &running.desktop {
            session.end();
        }
        self.hooks.detach();
        running.platform.close();
        // Replication streams end first (replication-v1 R-7), so none holds the node through the drain.
        running.node.close_replication();
        let _ = self.events.send(NodeEvent::Stopping);
        if let Some(endpoint) = running.endpoint.clone() {
            let _ = hop(&running.runtime, async move { endpoint.shutdown().await }).await;
        }
        if let Some(network) = &running.network {
            network.stop(&running.node.id());
        }
        // Calls still in flight hold the node; wait a little for them, then shut it down here. If
        // one is still running after that, the last to finish drops the node, which stops its
        // runtime.
        let runtime = running.runtime.clone();
        let sole = hop(&runtime, async move {
            let deadline = tokio::time::Instant::now() + STOP_DRAIN;
            while Arc::strong_count(&running) > 1 && tokio::time::Instant::now() < deadline {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            Arc::try_unwrap(running).ok()
        })
        .await
        .ok()
        .flatten();
        if let Some(running) = sole {
            running.node.shutdown().await;
        }
        Ok(())
    }

    /// Whether the node is running.
    #[must_use]
    pub fn is_running(&self) -> bool {
        self.current().is_ok()
    }

    /// The node id, hex.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn node_id(&self) -> Result<String, CoreError> {
        Ok(self.current()?.node.id().to_hex())
    }

    /// Where other nodes can dial this one: its id and, on iroh, the direct addresses and relay its
    /// endpoint knows now.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn address(&self) -> Result<PeerAddress, CoreError> {
        let running = self.current()?;
        let addr = running.endpoint.as_ref().map_or_else(
            || NodeAddr::new(running.node.id()),
            |endpoint| endpoint.addr(),
        );
        Ok(PeerAddress::from_core(&addr))
    }

    /// Keeps a session with `peer` (the agent logs and the catalog), redialling with backoff for
    /// as long as the node runs. Returns once the session is set up to run; it does not wait for
    /// the first dial.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::InvalidArgument`] for a bad address.
    pub async fn connect(&self, peer: PeerAddress) -> Result<(), CoreError> {
        let running = self.current()?;
        let peer = peer.to_core()?;
        if running.desktop.as_ref().is_some_and(|s| !s.permits(&peer)) {
            return Err(CoreError::invalid("desktop fenced"));
        }
        let task = Arc::clone(&running);
        hop(
            &running.runtime,
            async move { task.node.connect(peer).await },
        )
        .await??;
        Ok(())
    }

    /// node.info v1 for this node.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn info(&self) -> Result<NodeInfo, CoreError> {
        // Pin a single running instance across both reads, even during a restart.
        let running = self.current()?;
        let mut info = NodeInfo::from(running.node.info());
        info.endpoint_counters = running.node.endpoint_counters().map(Into::into);
        Ok(info)
    }

    /// This core's node.info core binding to the shell endpoint `endpoint_id` (lowercase hex): the
    /// core signs; the caller never sees its key.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::InvalidArgument`] when `endpoint_id` is not a
    /// canonical node id.
    pub fn core_binding(&self, endpoint_id: String) -> Result<CoreBinding, CoreError> {
        let endpoint = parse_node_id(&endpoint_id)?;
        Ok(self.current()?.node.core_binding(&endpoint).into())
    }

    /// The I6 runtime parity this node reports (`letta-code@<version>+lcp:<sha256>`).
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn runtime_parity(&self) -> Result<String, CoreError> {
        Ok(self.current()?.node.runtime_parity().to_owned())
    }

    /// The membership view the node holds now.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn membership(&self) -> Result<MembershipView, CoreError> {
        Ok(MembershipView::from(
            &*self.current()?.node.membership().view(),
        ))
    }

    /// The peers this node runs a log session with now or had one with since it started, and when
    /// each last came or went (presence-v1).
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn presence(&self) -> Result<Vec<PeerPresence>, CoreError> {
        Ok(presence_view(&self.current()?.node.presence().view()))
    }

    /// The documents the node's catalog registry lists.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::Store`].
    pub async fn catalog_documents(&self) -> Result<Vec<CatalogDocument>, CoreError> {
        let running = self.current()?;
        let store = Arc::clone(running.node.store());
        let docs = hop(&running.runtime, async move {
            store.read(|txn| txn.catalog_docs())
        })
        .await??;
        Ok(docs.into_iter().map(CatalogDocument::from).collect())
    }

    /// The typed view of a registered catalog document (catalog-v1 §3.7: the constellation, shell
    /// or agent view, with its violations), as JSON, checked against this node's membership.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::InvalidArgument`] for a bad URL,
    /// [`CoreError::Catalog`] for a document the node does not hold.
    pub async fn catalog_view_json(&self, url: String) -> Result<String, CoreError> {
        let running = self.current()?;
        let url = DocUrl::from_bs58(url.trim_start_matches("automerge:"))
            .map_err(|error| CoreError::invalid(error.to_string()))?;
        let catalog = running.node.catalog().clone();
        let membership = running.node.membership().view();
        let view = hop(&running.runtime, async move {
            let context = ViewContext {
                membership: Some(&membership),
                placement_hwm: None,
            };
            catalog.view(&url, &context).await
        })
        .await??;
        serde_json::to_string(&view).map_err(|error| CoreError::Catalog {
            detail: error.to_string(),
        })
    }

    /// Where `agent_id` lives according to this node's copy of its log, and this node's input gate
    /// for it. Returns none only when this node has no log for the agent.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::Store`] or [`CoreError::Log`], including when a known
    /// log has no valid placement after its writer loses execution authority.
    pub async fn placement(&self, agent_id: String) -> Result<Option<PlacementStatus>, CoreError> {
        let running = self.current()?;
        let task = Arc::clone(&running);
        let agent = AgentId::new(agent_id);
        hop(&running.runtime, async move {
            Ok(task
                .node
                .placement_for_admission(&agent)?
                .map(|(record, gate)| PlacementStatus::of(&record, gate)))
        })
        .await?
    }

    /// Streams the membership view: the current one at once, then one per change, until the
    /// handle is cancelled or the node stops.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn subscribe_membership(
        &self,
        listener: Arc<dyn MembershipListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let running = self.current()?;
        Ok(TaskHandle::spawn(
            &running.runtime,
            forward_watch(
                running.node.membership().subscribe(),
                |view| MembershipView::from(&**view),
                move |view| listener.on_view(view),
            ),
        ))
    }

    /// Streams the presence view: the current one at once, then the latest view after peers come
    /// online or go offline; transitions between two deliveries are coalesced (presence-v1 PR-5).
    /// Runs until the handle is cancelled or the node stops.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn subscribe_presence(
        &self,
        listener: Arc<dyn PresenceListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let running = self.current()?;
        Ok(TaskHandle::spawn(
            &running.runtime,
            forward_watch(
                running.node.presence().subscribe(),
                |view| presence_view(view),
                move |peers| listener.on_presence(peers),
            ),
        ))
    }

    /// Every agent the catalog directory lists and the member that holds it, read from this node's
    /// replica (held-agents-v1); empty while the constellation document has not arrived.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub async fn held_agents(&self) -> Result<Vec<CatalogHolding>, CoreError> {
        let running = self.current()?;
        let view = running.node.held_agents().await?;
        Ok(held_view(&view))
    }

    /// Streams the held-agents view: the current one once the core has read it, then the latest
    /// view after a listed catalog document, the membership or the presence view changes; changes
    /// between two deliveries are coalesced (held-agents-v1 HA-7). Runs until the handle is
    /// cancelled or the node stops.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn subscribe_held_agents(
        &self,
        listener: Arc<dyn HeldAgentsListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let running = self.current()?;
        let mut receiver = running.node.subscribe_held_agents();
        Ok(TaskHandle::spawn(&running.runtime, async move {
            // The first read is the core's, not an empty placeholder.
            if receiver.wait_for(Option::is_some).await.is_err() {
                return;
            }
            forward_watch(
                receiver,
                |view| {
                    view.as_deref()
                        .map(|view| held_view(view))
                        .unwrap_or_default()
                },
                move |holdings| listener.on_held_agents(holdings),
            )
            .await;
        }))
    }

    /// Streams `agent_id`'s replication status (replication-v1): the status now, then the latest
    /// after each change of its log, until the handle is cancelled or the node stops; a stop ends
    /// with `on_closed`. No timer: the stream wakes only when the log or a peer's head changes.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn subscribe_replication(
        &self,
        agent_id: String,
        listener: Arc<dyn ReplicationListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let running = self.current()?;
        let agent = AgentId::new(agent_id.clone());
        let wakes = running
            .node
            .replication_wakes(&agent)
            .ok_or(CoreError::NotRunning)?;
        // The task holds the node only while it reads, so a stop never waits on a stream.
        let node = Arc::downgrade(&running);
        let read = move || {
            let running = node.upgrade()?;
            running
                .node
                .replication(&agent)
                .ok()
                .map(|status| status.map(|status| ReplicationStatus::of(&agent_id, status)))
        };
        Ok(TaskHandle::spawn(
            &running.runtime,
            forward_replication(wakes, read, listener),
        ))
    }

    /// Streams catalog events until the handle is cancelled or the node stops.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn subscribe_catalog_events(
        &self,
        listener: Arc<dyn CatalogEventListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let running = self.current()?;
        let receiver = running.node.catalog().events();
        let lagging = Arc::clone(&listener);
        Ok(TaskHandle::spawn(
            &running.runtime,
            forward(
                receiver,
                move |event| listener.on_event(CatalogEvent::from(event)),
                move |missed| lagging.on_event(CatalogEvent::Lagged { missed }),
            ),
        ))
    }

    /// Streams the node's own events (lifecycle, platform reports) until the handle is cancelled
    /// or the node stops.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn subscribe_node_events(
        &self,
        listener: Arc<dyn NodeEventListener>,
    ) -> Result<Arc<TaskHandle>, CoreError> {
        let running = self.current()?;
        Ok(TaskHandle::spawn(
            &running.runtime,
            forward(
                self.events.subscribe(),
                move |event| listener.on_event(event),
                |_| {},
            ),
        ))
    }
}

/// Multi-node controls: membership changes at runtime, agent creation and moves.
#[uniffi::export]
impl CoreNode {
    /// Hands the running node membership op envelopes (for example an add op an admin signed with
    /// `sign_add_member_op` over `membership_heads`). Returns whether any op was new; a new op
    /// changes the membership view at once, wakes every agent actor and is pushed to every peer
    /// the node knows over `baken/member/1`. Ops already held, or that do not verify against the
    /// constellation, change nothing. The node writes every new op to its store, so it is still
    /// held after a restart.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::InvalidArgument`] when an envelope does not decode,
    /// [`CoreError::Store`] when writing an op fails: the ops before it took effect, and handing
    /// the ops again retries.
    pub async fn add_membership_ops(&self, envelopes: Vec<Vec<u8>>) -> Result<bool, CoreError> {
        let running = self.current()?;
        let ops = decode_envelopes(&envelopes)?;
        let task = Arc::clone(&running);
        Ok(hop(&running.runtime, async move {
            task.node.add_membership_ops(ops).await
        })
        .await??)
    }

    /// Compare the exact frontier and insert under one lock. Null means accepted (including
    /// duplicate envelopes); otherwise current heads and no writes. Reverify before retrying.
    /// # Errors
    /// Invalid heads or envelopes, stopped node, or store failure as in `add_membership_ops`.
    pub async fn add_membership_ops_at(
        &self,
        expected_heads: Vec<String>,
        envelopes: Vec<Vec<u8>>,
    ) -> Result<Option<Vec<String>>, CoreError> {
        let running = self.current()?;
        let expected = expected_heads
            .iter()
            .map(|id| parse_hex32("expected head", id).map(OpId::from_bytes))
            .collect::<Result<_, _>>()?;
        let ops = decode_envelopes(&envelopes)?;
        let task = Arc::clone(&running);
        let conflict = hop(&running.runtime, async move {
            task.node.add_membership_ops_at(expected, ops).await
        })
        .await??;
        Ok(conflict.map(|heads| heads.iter().map(|h| hex::encode(h.as_bytes())).collect()))
    }

    /// Every membership op the node holds, as its id and envelope, so the host can forward them.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn membership_ops(&self) -> Result<Vec<SignedMembershipOp>, CoreError> {
        self.read_membership(|membership| {
            membership
                .ops()
                .iter()
                .map(SignedMembershipOp::from)
                .collect()
        })
    }

    /// The heads of the node's membership op DAG, hex: the parents of the next op an admin signs.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`].
    pub fn membership_heads(&self) -> Result<Vec<String>, CoreError> {
        self.read_membership(|membership| {
            membership
                .heads()
                .iter()
                .map(|head| hex::encode(head.as_bytes()))
                .collect()
        })
    }

    /// Creates `agent_id`'s log with this node as holder (genesis): exports letta-code's files for
    /// the agent from the backend directory, starts its runtime through the runtime host and writes
    /// the first checkpoint. When an earlier create here wrote the genesis but the runtime did not
    /// start, calling it again finishes that create. The agent's actor decides, so concurrent
    /// calls for one agent create it once and refuse the rest.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::Refused`] when the agent's log already exists
    /// otherwise (held here, moving, or another node's), [`CoreError::RuntimeHost`] when the
    /// runtime host cannot start the agent (the genesis stays written; create again to retry),
    /// [`CoreError::Projection`], [`CoreError::Store`] or [`CoreError::Log`].
    pub async fn create_agent(&self, agent_id: String) -> Result<(), CoreError> {
        let running = self.current()?;
        let task = Arc::clone(&running);
        let agent = AgentId::new(agent_id);
        hop(&running.runtime, async move {
            task.node.create_agent(&agent).await
        })
        .await??;
        Ok(())
    }

    /// Takes `agent_id` over on this node by hand (placement-v1 P-45): the user decided, so the
    /// failover mode and unreachable window do not apply. The node claims the agent over its copy
    /// of the canonical tip, installs the line, starts the runtime and becomes the holder. The
    /// outcome lists the tool calls the old holder started and never finished, so the user can be
    /// told what may run again.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`]; [`CoreError::Refused`] with a stable `reason`: `unknown_agent`,
    /// `busy`, `already_holder`, `no_takeover`, `no_execute`, `not_active` or `quorum_unsupported`;
    /// [`CoreError::RuntimeHost`], [`CoreError::Projection`], [`CoreError::Store`] or
    /// [`CoreError::Log`] when the install fails after the claim was written (the node keeps
    /// retrying it).
    pub async fn take_over_agent(&self, agent_id: String) -> Result<TakeoverOutcome, CoreError> {
        let running = self.current()?;
        let handle = running.node.agent(&AgentId::new(agent_id));
        let taken = hop(&running.runtime, async move { handle.take_over().await }).await??;
        Ok(TakeoverOutcome::from(&taken))
    }

    /// What happens when the node holding `agent_id` goes away: a candidate takes over by itself
    /// after a window, or only a user does (placement-v1 P-46). `None` when this node has no copy
    /// of the agent's log.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::Store`] or [`CoreError::Log`].
    pub async fn failover_setting(
        &self,
        agent_id: String,
    ) -> Result<Option<FailoverSetting>, CoreError> {
        let running = self.current()?;
        let task = Arc::clone(&running);
        let agent = AgentId::new(agent_id);
        let setting = hop(&running.runtime, async move {
            task.node.failover_setting(&agent)
        })
        .await??;
        Ok(setting.map(FailoverSetting::from))
    }

    /// Moves `agent_id`, which this node holds, to the member `target` (node id, hex): quiesce,
    /// checkpoint, prepare, the target's verified materialization, seal, and the target opening its
    /// epoch. Returns the number of the epoch the target opened, or fails when the move aborts.
    ///
    /// Before the seal the move is bounded (a 30 s quiesce timeout and the move's own deadlines)
    /// and a passed deadline aborts it. The seal commits the move: from then on it cannot abort,
    /// and this node resends the commit until the target opens its epoch, with no deadline. While
    /// the target stays unreachable after the seal, the call stays pending. A caller may stop
    /// waiting and read [`CoreNode::placement`]; a stopped wait is not an aborted move. Cancelling
    /// the call stops the wait, never the move, and core-node cannot cancel a prepared move, so
    /// there is no handle.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::InvalidArgument`] for a bad node id,
    /// [`CoreError::MoveAborted`] when the move aborted before the seal, [`CoreError::Refused`]
    /// when the node does not hold the agent or the target cannot take it.
    pub async fn move_agent(&self, agent_id: String, target: String) -> Result<u64, CoreError> {
        let running = self.current()?;
        let target = parse_node_id(&target)?;
        let handle = running.node.agent(&AgentId::new(agent_id));
        let options = MoveOptions {
            quiesce_timeout_ms: MOVE_QUIESCE_TIMEOUT_MS,
            stop_turn: false,
        };
        let epoch = hop(&running.runtime, async move {
            handle.move_to_epoch(target, options).await
        })
        .await??;
        Ok(epoch.n)
    }

    /// The read-only move check of `agent_id` against each of `targets` (placement-v1 A2), in order. Only the holder
    /// asks, and only members it sees online with `node.execute` and `store`; the others read unanswered with nothing
    /// sent. Returns within about 2 s. It changes nothing on either node.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::InvalidArgument`] for a bad node id, [`CoreError::Refused`] when this
    /// node does not hold the agent.
    pub async fn move_check(
        &self,
        agent_id: String,
        targets: Vec<String>,
    ) -> Result<Vec<MoveCheck>, CoreError> {
        let running = self.current()?;
        let ids = targets
            .iter()
            .map(|t| parse_node_id(t))
            .collect::<Result<Vec<_>, _>>()?;
        let agent = AgentId::new(agent_id);
        let answers = hop(&running.runtime, running.node.move_check(&agent, ids)).await??;
        Ok(targets
            .into_iter()
            .zip(answers)
            .map(|(target, answer)| MoveCheck {
                target,
                answered: answer.is_some(),
                reason: answer.as_ref().and_then(|a| a.reason.clone()),
                detail: answer.map(|a| a.detail).unwrap_or_default(),
            })
            .collect())
    }
}

#[uniffi::export]
impl CoreNode {
    /// Append one verbatim JSON object to the held agent's conversation feed.
    ///
    /// # Errors
    ///
    /// Invalid input, a stopped node, a fenced writer or a journal failure.
    pub async fn append_feed(
        &self,
        agent_id: String,
        entry: FeedAppendRequest,
    ) -> Result<u64, CoreError> {
        let running = self.current()?;
        let entry = entry.try_into()?;
        let handle = running.node.agent(&AgentId::new(agent_id));
        Ok(hop(
            &running.runtime,
            async move { handle.append_feed(entry).await },
        )
        .await??)
    }

    /// Flush local changes and return the resulting canonical tip.
    ///
    /// # Errors
    ///
    /// A stopped node, a fenced writer, or a projection, log or store failure.
    pub async fn flush(&self, agent_id: String) -> Result<LogPosition, CoreError> {
        let running = self.current()?;
        let handle = running.node.agent(&AgentId::new(agent_id));
        let pos = hop(&running.runtime, async move { handle.flush().await }).await??;
        Ok(LogPosition {
            seq: pos.seq,
            hash: hex::encode(pos.hash.as_bytes()),
        })
    }

    /// Flush changes and append a checkpoint containing the current feed heads.
    ///
    /// # Errors
    ///
    /// A stopped node, a fenced writer, or a projection, log or store failure.
    pub async fn checkpoint(&self, agent_id: String) -> Result<LogPosition, CoreError> {
        let running = self.current()?;
        let handle = running.node.agent(&AgentId::new(agent_id));
        let pos = hop(&running.runtime, async move { handle.checkpoint().await }).await??;
        Ok(LogPosition {
            seq: pos.seq,
            hash: hex::encode(pos.hash.as_bytes()),
        })
    }

    /// Create the single shell document on the genesis node. Returns its URL on retry.
    ///
    /// # Errors
    ///
    /// A stopped node, missing grants, or a catalog failure.
    pub async fn catalog_create_shell(&self) -> Result<String, CoreError> {
        Ok(self.current()?.node.create_shell().await?.to_string())
    }

    /// Write or delete a shell entry through the current root and return the new document revision.
    ///
    /// # Errors
    ///
    /// A stopped node, missing grants, an invalid entry or an unavailable shell.
    pub async fn catalog_write_shell(
        &self,
        key: String,
        value_json: Option<String>,
    ) -> Result<i64, CoreError> {
        Ok(self.current()?.node.write_shell(key, value_json).await?)
    }

    /// The shell-state v1 document (catalog-v1 §6.5) from this node's replica of the shell, as JSON.
    ///
    /// # Errors
    ///
    /// [`CoreError::Refused`] before the shell document exists here; a stopped node.
    pub async fn catalog_shell_state_json(&self) -> Result<String, CoreError> {
        Ok(self.current()?.node.shell_state().await?.to_string())
    }

    /// The pins v1 list (catalog-v1 §6.5) from this node's replica of the shell, as JSON.
    ///
    /// # Errors
    ///
    /// As [`CoreNode::catalog_shell_state_json`].
    pub async fn catalog_shell_pins_json(&self) -> Result<String, CoreError> {
        Ok(self.current()?.node.shell_pins().await?.to_string())
    }

    /// Apply shell-state v1 `shell.state.propose` params (JSON) for `client_id` on the shell's only
    /// writer. Answers `{"document", "changed"}`, or `{"refusal"}` with a v1 code.
    ///
    /// # Errors
    ///
    /// [`CoreError::Refused`] off the shell's writer or before the shell exists; [`CoreError::Catalog`]
    /// for a value the catalog refuses.
    pub async fn catalog_shell_propose(
        &self,
        params_json: String,
        client_id: String,
    ) -> Result<String, CoreError> {
        let request = parsed(&params_json).map(core_node::ShellRequest::Propose);
        write_shell_v1(self, request, client_id).await
    }

    /// Apply pins v1 `pins.set` params (JSON) for `client_id` on the shell's only writer. Answers as
    /// [`CoreNode::catalog_shell_propose`].
    ///
    /// # Errors
    ///
    /// As [`CoreNode::catalog_shell_propose`].
    pub async fn catalog_shell_set_pins(
        &self,
        params_json: String,
        client_id: String,
    ) -> Result<String, CoreError> {
        let request = parsed(&params_json).map(core_node::ShellRequest::SetPins);
        write_shell_v1(self, request, client_id).await
    }

    /// Record a client branch (fork, edit, rerun or aside) in the agent's session tree. The
    /// request is catalog-v1 §6.4's `BranchRequest` as JSON. Returns false when the tree already
    /// holds that exact branch.
    ///
    /// # Errors
    ///
    /// [`CoreError::InvalidArgument`] for JSON that is not a branch request, [`CoreError::Refused`]
    /// unless this node holds the agent with the grants a holder needs, [`CoreError::Catalog`] for
    /// an invalid branch or a conversation already recorded differently.
    pub async fn catalog_record_branch(&self, request_json: String) -> Result<bool, CoreError> {
        let request: core_catalog::lineage::BranchRequest = serde_json::from_str(&request_json)
            .map_err(|error| CoreError::invalid(error.to_string()))?;
        Ok(self.current()?.node.record_branch(request).await?)
    }

    /// The agent's session tree (catalog-v1 §3.4 agent view) as JSON, found through the
    /// constellation directory, or none while it has not reached this node.
    ///
    /// # Errors
    ///
    /// [`CoreError::NotRunning`], [`CoreError::Catalog`] when the constellation root is not yet
    /// available here.
    pub async fn catalog_session_tree_json(
        &self,
        agent_id: String,
    ) -> Result<Option<String>, CoreError> {
        let tree = self
            .current()?
            .node
            .session_tree(&AgentId::new(agent_id))
            .await?;
        tree.map(|view| serde_json::to_string(&view))
            .transpose()
            .map_err(|error| CoreError::Catalog {
                detail: error.to_string(),
            })
    }
}

/// A v1 refusal as the answer JSON.
fn refusal(refusal: core_catalog::shell_v1::Refusal) -> String {
    serde_json::json!({ "refusal": refusal.code() }).to_string()
}

/// One v1 write's answer JSON; params that did not parse answer `invalid_request`.
async fn write_shell_v1(
    core: &CoreNode,
    request: Option<core_node::ShellRequest>,
    client_id: String,
) -> Result<String, CoreError> {
    let Some(request) = request else {
        return Ok(refusal(core_catalog::shell_v1::Refusal::InvalidRequest));
    };
    shell_answer(
        core.current()?
            .node
            .write_shell_v1(request, client_id)
            .await,
    )
}

/// `params_json` as a v1 request, or none when it is not one.
fn parsed<T: serde::de::DeserializeOwned>(params_json: &str) -> Option<T> {
    serde_json::from_str(params_json).ok()
}

/// A shell write's answer JSON: the document and whether it changed, or its v1 refusal.
fn shell_answer(
    result: Result<core_node::ShellWrite, core_node::NodeError>,
) -> Result<String, CoreError> {
    Ok(match result? {
        core_node::ShellWrite::Applied { document, changed } => {
            serde_json::json!({ "document": document, "changed": changed }).to_string()
        }
        core_node::ShellWrite::Refused(code) => refusal(code),
    })
}

/// Delivers `read`'s status at once and after each wake whose status differs from the last one
/// delivered, until the wakes close (the node stopped), then `on_closed`. A read that fails (a
/// store error, or the node already gone) delivers nothing and waits for the next wake.
async fn forward_replication(
    mut wakes: tokio::sync::watch::Receiver<u64>,
    read: impl Fn() -> Option<Option<ReplicationStatus>> + Send,
    listener: Arc<dyn ReplicationListener>,
) {
    let mut last = None;
    loop {
        wakes.mark_unchanged();
        if let Some(status) = read()
            && last.as_ref() != Some(&status)
        {
            listener.on_status(status.clone());
            last = Some(status);
        }
        if wakes.changed().await.is_err() {
            break;
        }
    }
    listener.on_closed();
}
