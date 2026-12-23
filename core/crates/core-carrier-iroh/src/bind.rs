//! How a node's endpoint is built from its [`IrohConfig`]: which relays it uses, whether it
//! publishes and looks up addresses, and the bounded wait for its addresses once it is bound.
//!
//! A loopback bind is a same-host link (tests, the desktop diagnostic node): no relays unless the
//! config names some, and no address lookup, so nothing leaves the host. Any other bind (a LAN
//! address or the unspecified address) is a networked node: it uses n0's default relays unless the
//! config names relays or opts out with [`NO_RELAYS`], publishes its home relay to n0's pkarr
//! service, and resolves known peers via pkarr, DNS and local multicast DNS.

use std::time::Duration;

#[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
use iroh::address_lookup::DnsAddressLookup;
use iroh::address_lookup::{PkarrPublisher, PkarrResolver};
use iroh::endpoint::{Builder, IdleTimeout, QuicTransportConfig, default_relay_mode};
use iroh::{Endpoint, RelayMode, RelayUrl};

use crate::{IrohCarrierError, IrohConfig, NO_RELAYS};

/// How long a networked bind waits for its first local interface addresses.
#[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
const DIRECT_WAIT: Duration = Duration::from_secs(3);

/// How long a bind with relays waits for the home relay handshake: one net report's budget.
const RELAY_WAIT: Duration = Duration::from_secs(iroh::NET_REPORT_TIMEOUT);

/// Iroh's built-in per-path idle timeout cap (15 s) and keep-alive cap (5 s).
const PATH_IDLE_CAP: Duration = Duration::from_secs(15);
const KEEP_ALIVE_CAP: Duration = Duration::from_secs(5);
const MIN_KEEP_ALIVE: Duration = Duration::from_millis(10);

/// Builds the custom QUIC transport config when [`IrohConfig::idle_timeout`] is set.
///
/// # Errors
///
/// [`IrohCarrierError::IdleTimeout`] when the timeout is zero or exceeds QUIC's `VarInt` range.
pub(crate) fn transport_config(
    config: &IrohConfig,
) -> Result<Option<QuicTransportConfig>, IrohCarrierError> {
    let Some(timeout) = config.idle_timeout else {
        return Ok(None);
    };
    if timeout < Duration::from_millis(1) {
        return Err(IrohCarrierError::IdleTimeout(
            "idle_timeout must be at least 1 ms".to_owned(),
        ));
    }
    let idle = IdleTimeout::try_from(timeout)
        .map_err(|error| IrohCarrierError::IdleTimeout(error.to_string()))?;
    let mut builder = QuicTransportConfig::builder().max_idle_timeout(Some(idle));
    if timeout < PATH_IDLE_CAP {
        builder = builder.default_path_max_idle_timeout(timeout);
    }
    let keep_alive = (timeout / 3).max(MIN_KEEP_ALIVE);
    if keep_alive < KEEP_ALIVE_CAP {
        builder = builder
            .keep_alive_interval(keep_alive)
            .default_path_keep_alive_interval(keep_alive);
    }
    Ok(Some(builder.build()))
}

/// Whether `config` binds a networked endpoint (anything but loopback).
pub(crate) fn is_networked(config: &IrohConfig) -> bool {
    cfg!(all(target_family = "wasm", target_os = "unknown"))
        || !config.bind.ip().to_canonical().is_loopback()
}

/// The relay mode `config` asks for.
///
/// # Errors
///
/// [`IrohCarrierError::RelayUrl`] when a named relay does not parse.
pub(crate) fn relay_mode(config: &IrohConfig) -> Result<RelayMode, IrohCarrierError> {
    match config.relays.as_slice() {
        [only] if only == NO_RELAYS => Ok(RelayMode::Disabled),
        [] if is_networked(config) => Ok(default_relay_mode()),
        [] => Ok(RelayMode::Disabled),
        urls => parse_relays(urls).map(RelayMode::custom),
    }
}

fn parse_relays(urls: &[String]) -> Result<Vec<RelayUrl>, IrohCarrierError> {
    urls.iter()
        .map(|url| {
            url.parse::<RelayUrl>()
                .map_err(|error| IrohCarrierError::RelayUrl {
                    url: url.clone(),
                    reason: error.to_string(),
                })
        })
        .collect()
}

/// Adds iroh's address lookup services to a networked endpoint: the pkarr resolver and DNS lookup
/// always, the pkarr publisher only when the endpoint has relays (it publishes the home relay
/// only, never IP addresses, so with no relay it would have nothing to publish).
pub(crate) fn with_address_lookup(builder: Builder, relays: &RelayMode) -> Builder {
    let builder = builder.address_lookup(PkarrResolver::n0_dns());
    #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
    let builder = builder.address_lookup(DnsAddressLookup::n0_dns());
    if matches!(relays, RelayMode::Disabled) {
        builder
    } else {
        builder.address_lookup(PkarrPublisher::n0_dns())
    }
}

/// Local DNS-SD resolves known endpoint IDs even without a relay. Only listeners announce.
/// Multicast may be unavailable on a particular interface or disallowed by the host.
#[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
pub(crate) async fn with_lan_lookup(builder: Builder, listening: bool) -> Builder {
    let options = iroh_mdns_peer_lookup::Options::new()
        .announce(listening)
        .build();
    let lookup = iroh_mdns_peer_lookup::lookup(options);
    match core_carrier::runtime::timeout(Duration::from_secs(1), lookup).await {
        Ok(Ok(service)) => builder.address_lookup(service),
        _ => builder,
    }
}

/// Waits, bounded, until the endpoint's address is worth handing out: on a networked bind until
/// it knows a local interface address (an unspecified bind learns them just after the bind), and
/// with relays until the home relay finished its handshake. Returns early on every timeout: an
/// offline node still starts, with whatever address it has.
pub(crate) async fn settle(endpoint: &Endpoint, networked: bool, relays: bool) {
    #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
    let direct = async {
        if networked {
            let _ = core_carrier::runtime::timeout(DIRECT_WAIT, first_direct_addr(endpoint)).await;
        }
    };
    let relay = async {
        if relays {
            let _ = core_carrier::runtime::timeout(RELAY_WAIT, endpoint.online()).await;
        }
    };
    #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
    tokio::join!(direct, relay);
    #[cfg(all(target_family = "wasm", target_os = "unknown"))]
    {
        let _ = networked;
        relay.await;
    }
}

#[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
async fn first_direct_addr(endpoint: &Endpoint) {
    use iroh::Watcher;

    let mut watcher = endpoint.watch_addr();
    loop {
        if watcher
            .get()
            .ip_addrs()
            .any(|addr| !addr.ip().is_unspecified())
        {
            return;
        }
        if watcher.updated().await.is_err() {
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use iroh::Endpoint;
    use iroh::endpoint::presets;

    use super::{RelayMode, is_networked, relay_mode, transport_config, with_address_lookup};
    use crate::{IrohCarrierError, IrohConfig, NO_RELAYS};

    async fn lookup_services(relays: RelayMode) -> usize {
        let builder = Endpoint::builder(presets::Minimal)
            .clear_ip_transports()
            .bind_addr("127.0.0.1:0".parse::<std::net::SocketAddr>().unwrap())
            .unwrap()
            .relay_mode(relays.clone());
        let endpoint = with_address_lookup(builder, &relays).bind().await.unwrap();
        let services = endpoint.address_lookup().unwrap().len();
        endpoint.close().await;
        services
    }

    #[tokio::test]
    async fn pkarr_publishes_only_when_relays_are_on() {
        assert_eq!(lookup_services(RelayMode::Disabled).await, 2);
        let relay: iroh::RelayUrl = "http://127.0.0.1:9".parse().unwrap();
        assert_eq!(lookup_services(RelayMode::custom([relay])).await, 3);
    }

    fn config(bind: &str, relays: &[&str]) -> IrohConfig {
        IrohConfig {
            secret_key: [7; 32],
            bind: bind.parse().unwrap(),
            relays: relays.iter().map(|relay| (*relay).to_owned()).collect(),
            idle_timeout: None,
        }
    }

    #[test]
    fn loopback_binds_are_not_networked_and_have_no_default_relays() {
        let loopback = config("127.0.0.1:0", &[]);
        assert!(!is_networked(&loopback));
        assert_eq!(relay_mode(&loopback).unwrap(), RelayMode::Disabled);
        assert!(!is_networked(&config("[::1]:0", &[])));
        assert!(!is_networked(&config("[::ffff:127.0.0.1]:0", &[])));
    }

    #[test]
    fn a_networked_bind_without_relays_uses_the_default_relays() {
        let any = config("0.0.0.0:0", &[]);
        assert!(is_networked(&any));
        assert!(matches!(
            relay_mode(&any).unwrap(),
            RelayMode::Default | RelayMode::Staging
        ));
    }

    #[test]
    fn the_no_relays_entry_disables_relays_on_any_bind() {
        assert_eq!(
            relay_mode(&config("0.0.0.0:0", &[NO_RELAYS])).unwrap(),
            RelayMode::Disabled
        );
    }

    #[test]
    fn named_relays_are_used_and_a_bad_one_is_refused() {
        let named = config("127.0.0.1:0", &["https://relay.example.org"]);
        assert!(matches!(relay_mode(&named).unwrap(), RelayMode::Custom(_)));
        assert!(relay_mode(&config("0.0.0.0:0", &["not a url"])).is_err());
    }

    #[test]
    fn idle_timeout_defaults_to_none_and_rejects_zero() {
        let default = config("127.0.0.1:0", &[]);
        assert!(transport_config(&default).unwrap().is_none());

        let zero = default.clone().with_idle_timeout(Duration::ZERO);
        assert!(matches!(
            transport_config(&zero),
            Err(IrohCarrierError::IdleTimeout(_))
        ));

        let sub_ms = default
            .clone()
            .with_idle_timeout(Duration::from_micros(500));
        assert!(matches!(
            transport_config(&sub_ms),
            Err(IrohCarrierError::IdleTimeout(_))
        ));

        let one_ms = default.clone().with_idle_timeout(Duration::from_millis(1));
        assert!(transport_config(&one_ms).unwrap().is_some());

        let short = default.with_idle_timeout(Duration::from_millis(500));
        assert!(transport_config(&short).unwrap().is_some());
    }
}
