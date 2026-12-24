//! The Iroh carrier: the node-carrier v1 SPI over iroh 1.x QUIC connections. This is the only crate
//! in the core that names iroh.
//!
//! - One [`IrohNode`] per node: one iroh `Endpoint` (one key, one NodeId) and one iroh `Router`
//!   that serves every ALPN of the node's [`Protocols`].
//! - The node's [`AccessHook`](core_carrier::AccessHook) runs inside the endpoint's connection hook
//!   (`EndpointHooks::after_handshake`), so a rejected peer's connection is closed with the hook's
//!   code and reason before the router hands it to any protocol handler.
//! - Lanes are QUIC bi-directional streams, mapped as node-carrier v1 says: the dialler's first
//!   stream is the control lane, its second the push lane (whose send half it finishes at once),
//!   and every later stream one call lane. Frames are core-proto's codec, with `frame_part`
//!   chunking from dialler to node always and from node to dialler once the node reported the
//!   peer's `frame_part` capability. A byte-stream ALPN (`meridian/automerge-repo/1`) is the
//!   dialler's first bidirectional stream, handed over raw.
//! - Close codes and reasons pass through unchanged as QUIC application close codes and reasons.
//!
//! - A loopback bind keeps address lookup off, and relays too unless the config names some (then
//!   it waits for its home relay like any other bind); any other bind uses relays (n0's by
//!   default) and pkarr, DNS and local DNS-SD, so a peer can be dialled by NodeId alone (see
//!   `bind.rs`).
//!
//! Wire compatibility: iroh 1.x declares its wire stable across the 1.x line, so this crate's
//! pinned 1.5.0 speaks to the Kotlin side's `computer.iroh` 1.2.0 (iroh 1.2).

mod bind;
mod hook;
mod link;

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::{
    Carrier, CarrierError, DialedLink, EndpointCounters, NodeAddr, Protocols, StreamLink,
    VerifiedPeer,
};
use core_proto::NodeId;
use iroh::endpoint::{ConnectError, ConnectingError, presets};
use iroh::metrics::SocketMetrics;
use iroh::protocol::Router;
use iroh::{Endpoint, EndpointAddr, PublicKey, RelayMode, RelayUrl, SecretKey};
use thiserror::Error;
use uuid::Uuid;

pub use link::closure_of;

/// How to bind a node's endpoint.
///
/// `Debug` is written by hand so the secret key never reaches a log or a panic message: it shows the
/// public NodeId the key belongs to instead.
#[derive(Clone)]
pub struct IrohConfig {
    /// The node's Ed25519 secret key; its public key is the NodeId.
    pub secret_key: [u8; 32],
    /// The UDP address to bind (port 0 picks a free port).
    pub bind: SocketAddr,
    /// Relay URLs to use. Empty means none on a loopback bind and n0's default relays on any other
    /// bind; the single entry [`NO_RELAYS`] turns relays off on any bind (only direct addresses are
    /// dialled, including addresses resolved locally by multicast DNS).
    pub relays: Vec<String>,
    /// Optional QUIC connection idle timeout override. `None` keeps iroh's built-in defaults (30 s
    /// connection idle timeout, 15 s path idle timeout, 5 s keep-alive).
    pub idle_timeout: Option<Duration>,
}

/// The `relays` entry that turns relays off on a networked bind. It is not a URL, so it cannot be
/// confused with a relay.
pub const NO_RELAYS: &str = "none";

impl std::fmt::Debug for IrohConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("IrohConfig")
            .field("secret_key", &"<redacted>")
            .field("node_id", &node_id_of_secret(&self.secret_key))
            .field("bind", &self.bind)
            .field("relays", &self.relays)
            .field("idle_timeout", &self.idle_timeout)
            .finish()
    }
}

impl IrohConfig {
    /// A loopback-only endpoint with no relays and no address lookup: deterministic, for tests and
    /// same-host links.
    #[must_use]
    pub fn loopback(secret_key: [u8; 32]) -> Self {
        Self {
            secret_key,
            bind: SocketAddr::from((Ipv4Addr::LOCALHOST, 0)),
            relays: Vec::new(),
            idle_timeout: None,
        }
    }

    /// Sets the QUIC connection idle timeout override for this endpoint.
    #[must_use]
    pub const fn with_idle_timeout(mut self, timeout: Duration) -> Self {
        self.idle_timeout = Some(timeout);
        self
    }

    /// A fresh random secret key.
    #[must_use]
    pub fn random_secret_key() -> [u8; 32] {
        SecretKey::generate().to_bytes()
    }
}

/// Why an endpoint could not start.
#[derive(Debug, Error)]
pub enum IrohCarrierError {
    /// The bind address is not usable.
    #[error("bind address: {0}")]
    BindAddress(String),
    /// A relay URL does not parse.
    #[error("relay url {url}: {reason}")]
    RelayUrl {
        /// The URL as given.
        url: String,
        /// Why it was refused.
        reason: String,
    },
    /// The configured idle timeout is zero or exceeds QUIC's `VarInt` range.
    #[error("idle timeout: {0}")]
    IdleTimeout(String),
    /// The endpoint could not bind.
    #[error("bind: {0}")]
    Bind(String),
}

/// One node's iroh endpoint and router.
#[derive(Debug)]
pub struct IrohNode {
    endpoint: Endpoint,
    startup_id: Uuid,
    router: Router,
}

impl IrohNode {
    /// Binds the endpoint and starts serving `protocols`: the router accepts exactly their ALPNs,
    /// and their access hook runs in the endpoint's connection hook.
    ///
    /// # Errors
    ///
    /// [`IrohCarrierError`] when the configuration is unusable or the endpoint cannot bind.
    pub async fn bind(config: IrohConfig, protocols: Protocols) -> Result<Self, IrohCarrierError> {
        Self::bind_mode(config, protocols, false).await
    }

    /// Binds a fixed direct address without relays or address lookup.
    ///
    /// # Errors
    ///
    /// Rejects an unspecified IP, a zero port, or a failed bind.
    #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
    pub async fn bind_direct(
        config: IrohConfig,
        protocols: Protocols,
    ) -> Result<Self, IrohCarrierError> {
        if config.bind.ip().is_unspecified() || config.bind.port() == 0 {
            return Err(IrohCarrierError::BindAddress(
                "expected a fixed direct address".into(),
            ));
        }
        Self::bind_mode(config, protocols, true).await
    }

    async fn bind_mode(
        config: IrohConfig,
        protocols: Protocols,
        direct_only: bool,
    ) -> Result<Self, IrohCarrierError> {
        let protocols = Arc::new(protocols);
        let endpoint = bind_endpoint(&config, &protocols, direct_only).await?;
        let mut router = Router::builder(endpoint.clone());
        for alpn in protocols.alpns() {
            router = router.accept(alpn, link::RouterAdapter::new(Arc::clone(&protocols)));
        }
        Ok(Self {
            endpoint,
            startup_id: Uuid::new_v4(),
            router: router.spawn(),
        })
    }

    /// This node's NodeId.
    #[must_use]
    pub fn id(&self) -> NodeId {
        node_id(self.endpoint.id())
    }

    /// Where this node can be dialled: its NodeId and the direct addresses (and relay) the endpoint
    /// knows now. On an unspecified bind (`0.0.0.0`) the direct addresses are the host's interface
    /// addresses with the bound port, never `0.0.0.0` itself; `bind` already waited (bounded) for
    /// them and for the home relay, so a node that is online has both here.
    #[must_use]
    pub fn addr(&self) -> NodeAddr {
        let addr = self.endpoint.addr();
        let direct: Vec<SocketAddr> = addr.ip_addrs().copied().collect();
        #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
        let direct = {
            let mut direct = direct;
            for bound in self.endpoint.bound_sockets() {
                if !bound.ip().is_unspecified() && !direct.contains(&bound) {
                    direct.push(bound);
                }
            }
            direct
        };
        NodeAddr {
            id: node_id(addr.id),
            direct,
            relay: addr.relay_urls().next().map(ToString::to_string),
        }
    }

    /// A carrier that dials from this node's endpoint, so its links prove this node's NodeId.
    #[must_use]
    pub fn carrier(&self) -> IrohCarrier {
        IrohCarrier {
            endpoint: self.endpoint.clone(),
            startup_id: self.startup_id,
        }
    }

    /// Tells the endpoint the network may have changed (a platform's connectivity callback), so it
    /// re-probes its paths at once instead of waiting to notice. Harmless when nothing changed.
    pub async fn network_change(&self) {
        self.endpoint.network_change().await;
    }

    /// Waits for a reachable home relay within the caller's deadline.
    pub async fn wait_for_relay(&self, limit: Duration) -> bool {
        core_carrier::runtime::timeout(limit, self.endpoint.online())
            .await
            .is_ok()
    }

    /// Stops accepting, closes every connection and the endpoint.
    pub async fn shutdown(&self) {
        // A protocol handler that panicked is already gone; shutting down still closes the
        // endpoint.
        let _ = self.router.shutdown().await;
        self.endpoint.close().await;
    }
}

/// Builds and binds the endpoint `config` describes, with the node's access hook.
async fn bind_endpoint(
    config: &IrohConfig,
    protocols: &Protocols,
    direct_only: bool,
) -> Result<Endpoint, IrohCarrierError> {
    let relays = if direct_only {
        RelayMode::Disabled
    } else {
        bind::relay_mode(config)?
    };
    let transport = bind::transport_config(config)?;
    let networked = !direct_only && bind::is_networked(config);
    let relays_on = !matches!(relays, RelayMode::Disabled);
    let builder =
        Endpoint::builder(presets::Minimal).secret_key(SecretKey::from_bytes(&config.secret_key));
    #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
    let builder = builder
        // The mDNS dependency enables iroh default features. Keep gateway mapping off.
        .portmapper_config(iroh::endpoint::PortmapperConfig::Disabled)
        .clear_ip_transports()
        .bind_addr(config.bind)
        .map_err(|error| IrohCarrierError::BindAddress(error.to_string()))?;
    let mut builder = builder
        .hooks(hook::AccessHookAdapter::new(protocols.access()))
        .relay_mode(relays.clone());
    if let Some(transport) = transport {
        builder = builder.transport_config(transport);
    }
    if networked {
        builder = bind::with_address_lookup(builder, &relays);
        #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
        {
            builder = bind::with_lan_lookup(builder, protocols.alpns().next().is_some()).await;
        }
    }
    let endpoint = builder
        .bind()
        .await
        .map_err(|error| IrohCarrierError::Bind(error.to_string()))?;
    bind::settle(&endpoint, networked, relays_on).await;
    Ok(endpoint)
}

/// Dials nodes from one iroh endpoint.
#[derive(Clone, Debug)]
pub struct IrohCarrier {
    endpoint: Endpoint,
    startup_id: Uuid,
}

// Iroh counts datagrams across all connections and protocols, including
// retransmissions. Relay submissions are counted before delivery.
fn sent_bytes(socket: &SocketMetrics) -> Option<u64> {
    socket
        .send_ipv4
        .get()
        .checked_add(socket.send_ipv6.get())?
        .checked_add(socket.send_relay.get())
}

#[async_trait]
impl Carrier for IrohCarrier {
    fn local(&self) -> VerifiedPeer {
        VerifiedPeer::Node(node_id(self.endpoint.id()))
    }

    fn endpoint_counters(&self) -> Option<EndpointCounters> {
        Some(EndpointCounters {
            node_id: node_id(self.endpoint.id()),
            startup_id: self.startup_id.to_string(),
            bytes_sent: sent_bytes(&self.endpoint.metrics().socket)?,
        })
    }

    async fn dial(&self, target: &NodeAddr, alpn: &[u8]) -> Result<DialedLink, CarrierError> {
        let connection = self.connect(target, alpn).await?;
        link::dial_lanes(connection, target.id).await
    }

    async fn dial_stream(
        &self,
        target: &NodeAddr,
        alpn: &[u8],
    ) -> Result<StreamLink, CarrierError> {
        let connection = self.connect(target, alpn).await?;
        link::dial_stream(connection, target.id).await
    }
}

/// An independently demand-driven, fallible inbound lane.
pub struct ReceiveLane(link::StreamSource);

impl ReceiveLane {
    /// Reads the next frame, a clean EOF, or the terminal receive error.
    ///
    /// # Errors
    /// Returns a carrier error if decoding or reading the lane fails.
    pub async fn receive(&mut self) -> Result<Option<core_carrier::Frame>, CarrierError> {
        self.0.receive().await
    }
}

/// Independent receive lanes for clients that consume them at different rates.
pub struct SplitDial {
    /// The link's sending and lifetime controls.
    pub link: Arc<dyn core_carrier::Link>,
    /// Control responses.
    pub control: ReceiveLane,
    /// Unsolicited events.
    pub push: ReceiveLane,
}

impl IrohCarrier {
    /// Dials without merging or prefetching receive lanes.
    ///
    /// # Errors
    /// Returns a carrier error if connecting or opening the lanes fails.
    pub async fn dial_split(
        &self,
        target: &NodeAddr,
        alpn: &[u8],
    ) -> Result<SplitDial, CarrierError> {
        link::open_lanes(self.connect(target, alpn).await?, target.id).await
    }

    async fn connect(
        &self,
        target: &NodeAddr,
        alpn: &[u8],
    ) -> Result<iroh::endpoint::Connection, CarrierError> {
        let id = PublicKey::from_bytes(target.id.as_bytes()).map_err(|error| {
            CarrierError::Unreachable(format!("{} is not a node key: {error}", target.id))
        })?;
        let mut addr = EndpointAddr::new(id);
        for direct in &target.direct {
            addr = addr.with_ip_addr(*direct);
        }
        if let Some(relay) = &target.relay {
            let url = relay.parse::<RelayUrl>().map_err(|error| {
                CarrierError::Unreachable(format!("relay url {relay}: {error}"))
            })?;
            addr = addr.with_relay_url(url);
        }
        self.endpoint
            .connect(addr, alpn)
            .await
            .map_err(|error| connect_error(&error))
    }
}

/// The NodeId a secret key proves: its Ed25519 public key.
#[must_use]
pub fn node_id_of_secret(secret_key: &[u8; 32]) -> NodeId {
    node_id(SecretKey::from_bytes(secret_key).public())
}

/// The NodeId of an iroh endpoint id (the same 32 key bytes).
#[must_use]
pub fn node_id(key: PublicKey) -> NodeId {
    NodeId::from_bytes(*key.as_bytes())
}

fn connect_error(error: &ConnectError) -> CarrierError {
    let closed = match error {
        ConnectError::Connection { source, .. }
        | ConnectError::Connecting {
            source: ConnectingError::ConnectionError { source, .. },
            ..
        } => link::closure_of(source),
        _ => None,
    };
    match closed {
        Some(closure) if !matches!(closure, core_carrier::LinkClosure::Lost) => {
            CarrierError::Closed(closure)
        }
        _ => CarrierError::Unreachable(error.to_string()),
    }
}

#[cfg(test)]
mod debug_redaction_tests {
    use super::IrohConfig;

    #[test]
    fn debug_never_prints_the_secret_key() {
        let secret = [0x5a_u8; 32];
        let config = IrohConfig {
            secret_key: secret,
            bind: "127.0.0.1:0".parse().unwrap(),
            relays: Vec::new(),
            idle_timeout: None,
        };
        let shown = format!("{config:?}");
        assert!(shown.contains("<redacted>"), "{shown}");
        let as_list = format!("{secret:?}");
        assert!(
            !shown.contains(&as_list),
            "the raw key bytes leaked: {shown}"
        );
        assert!(
            !shown.contains("90, 90, 90"),
            "no run of key bytes either: {shown}"
        );
        assert!(
            shown.contains("node_id"),
            "the public NodeId is shown instead: {shown}"
        );
    }
}

#[cfg(test)]
mod bind_endpoint_tests {
    use core_carrier::Protocols;

    use super::{IrohConfig, NO_RELAYS, bind_endpoint, sent_bytes};

    #[test]
    fn sent_totals_include_both_ip_families_and_relays_without_wrapping() {
        let socket = iroh::metrics::EndpointMetrics::default().socket;
        assert_eq!(sent_bytes(&socket), Some(0));
        socket.send_ipv4.inc_by(3);
        socket.send_ipv6.inc_by(5);
        socket.send_relay.inc_by(7);
        assert_eq!(sent_bytes(&socket), Some(15));
        socket.send_relay.inc_by(u64::MAX - 7);
        assert_eq!(sent_bytes(&socket), None);
    }

    fn config(bind: &str, relays: &[&str]) -> IrohConfig {
        IrohConfig {
            secret_key: IrohConfig::random_secret_key(),
            bind: bind.parse().unwrap(),
            relays: relays.iter().map(|relay| (*relay).to_owned()).collect(),
            idle_timeout: None,
        }
    }

    async fn lookup_services(config: &IrohConfig) -> usize {
        let endpoint = bind_endpoint(config, &Protocols::none(), false)
            .await
            .unwrap();
        let services = endpoint.address_lookup().unwrap().len();
        endpoint.close().await;
        services
    }

    #[tokio::test]
    async fn a_loopback_bind_has_no_address_lookup() {
        assert_eq!(lookup_services(&config("127.0.0.1:0", &[])).await, 0);
        assert_eq!(lookup_services(&config("[::1]:0", &[])).await, 0);
    }

    #[tokio::test]
    async fn direct_only_non_loopback_has_no_lookup_or_relay() {
        let route = std::net::UdpSocket::bind("0.0.0.0:0").unwrap();
        route.connect("192.0.2.1:9").unwrap();
        let local = route.local_addr().unwrap();
        assert!(!local.ip().is_loopback());
        drop(route);
        let endpoint = bind_endpoint(
            &config(&local.to_string(), &[NO_RELAYS]),
            &Protocols::none(),
            true,
        )
        .await
        .unwrap();
        let lookups = endpoint.address_lookup().unwrap().len();
        let relays = endpoint.addr().relay_urls().count();
        endpoint.close().await;
        assert_eq!(lookups, 0);
        assert_eq!(relays, 0);
    }

    #[tokio::test]
    async fn a_networked_dialler_resolves_known_lan_peers_without_relays() {
        // Local DNS-SD, pkarr resolver and DNS lookup. No pkarr publisher.
        assert_eq!(lookup_services(&config("0.0.0.0:0", &[NO_RELAYS])).await, 3);
    }
}
