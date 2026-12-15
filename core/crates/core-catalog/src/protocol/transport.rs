//! Carrier registration, link admission and repository shutdown.

use std::sync::{Arc, PoisonError};
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::{
    AccessDecision, AccessHook, AppClose, Carrier, NodeAddr, StreamHandler, StreamLink,
    VerifiedPeer,
};
use core_proto::closure::Closure;
use core_store::Store;
use futures::StreamExt;
use samod::Transport;

use super::{ALPN, CatalogAccess, CatalogNode, CatalogProtocol, Driver};
use crate::error::CatalogError;
use crate::gate::DocGate;
use crate::policy::{Standing, closures};

impl<S: Store + 'static> CatalogNode<S> {
    /// The access hook for the node's [`core_carrier::Protocols`].
    #[must_use]
    pub fn access_hook(&self) -> CatalogAccess {
        CatalogAccess {
            policy: self.shared.policy.subscribe(),
        }
    }

    /// The stream handler for [`ALPN`].
    #[must_use]
    pub fn handler(&self) -> CatalogProtocol<S> {
        CatalogProtocol { node: self.clone() }
    }

    /// Dials `target` through `carrier` and keeps a samod connection to it (samod redials with
    /// backoff when the link is lost or closed).
    ///
    /// # Errors
    ///
    /// [`CatalogError::Stopped`] when the repository stopped.
    pub fn dial(
        &self,
        carrier: Arc<dyn Carrier>,
        target: NodeAddr,
    ) -> Result<samod::DialerHandle, CatalogError> {
        let mut active = self
            .shared
            .dialers
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        let dialers = active.as_mut().ok_or(CatalogError::Stopped)?;
        let dialer = CarrierDialer {
            carrier,
            target,
            node: self.clone(),
        };
        let handle = self
            .shared
            .repo
            .dial(
                samod::BackoffConfig {
                    initial_delay: Duration::from_millis(200),
                    max_delay: Duration::from_secs(30),
                    max_retries: None,
                },
                Arc::new(dialer),
            )
            .map_err(|_| CatalogError::Stopped)?;
        dialers.push(handle.clone());
        Ok(handle)
    }

    /// Closes every open link and stops the repository.
    pub async fn stop(&self) {
        // A registered CarrierDialer owns a catalog clone. Unregister it before stopping the
        // repository so its retry loop cannot keep the node store open after shutdown.
        let dialers = self
            .shared
            .dialers
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take();
        for dialer in dialers.into_iter().flatten() {
            dialer.close();
        }
        let links: Vec<_> = self
            .shared
            .links
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .drain(..)
            .collect();
        for link in links {
            link.close(AppClose::closed());
        }
        self.shared.repo.stop().await;
        self.shared.tasks.shutdown().await;
    }

    /// Runs the gate between `link` and samod: returns samod's transport for the link and spawns
    /// the driver that moves frames until the link closes.
    fn drive(&self, link: StreamLink) -> Result<Transport, Closure> {
        let Some(principal) = link.control.remote().node_id().copied() else {
            return Err(closures::PEER_NOT_ALLOWED);
        };
        let mut policy = self.shared.policy.subscribe();
        let admitted = policy.borrow_and_update().standing(&principal);
        if admitted == Standing::Refused {
            return Err(closures::PEER_NOT_ALLOWED);
        }
        let (to_samod, from_link) = futures::channel::mpsc::unbounded::<Vec<u8>>();
        let (to_link, from_samod) = futures::channel::mpsc::unbounded::<Vec<u8>>();
        let transport = Transport::new(from_link.map(Ok::<_, std::convert::Infallible>), to_link);
        self.shared
            .links
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(Arc::clone(&link.control));
        let driver = Driver {
            shared: Arc::clone(&self.shared),
            principal,
            gate: DocGate::new(&self.shared.ours, &principal),
            admitted,
        };
        tokio::spawn(driver.run(link, policy, to_samod, from_samod));
        Ok(transport)
    }
}

#[async_trait]
impl AccessHook for CatalogAccess {
    async fn check(&self, peer: &VerifiedPeer, alpn: &[u8]) -> AccessDecision {
        if alpn != ALPN {
            return AccessDecision::Admit;
        }
        let admitted = match peer {
            VerifiedPeer::LocalShell => false,
            VerifiedPeer::Node(id) => self.policy.borrow().admits(id),
        };
        if admitted {
            AccessDecision::Admit
        } else {
            AccessDecision::Reject(closures::PEER_NOT_ALLOWED.into())
        }
    }
}

#[async_trait]
impl<S: Store + 'static> StreamHandler for CatalogProtocol<S> {
    async fn serve(&self, link: StreamLink) {
        let control = Arc::clone(&link.control);
        let url = format!("iroh://{}", control.remote());
        let transport = match self.node.drive(link) {
            Ok(transport) => transport,
            Err(close) => {
                control.close(close.into());
                return;
            }
        };
        let Ok(url) = url.parse() else {
            control.close(closures::MALFORMED_FRAME.into());
            return;
        };
        let Ok(acceptor) = self.node.shared.repo.make_acceptor(url) else {
            control.close(AppClose::closed());
            return;
        };
        if acceptor.accept(transport).is_err() {
            control.close(AppClose::closed());
            return;
        }
        // The acceptor waits for the dialler to close.
        control.closed().await;
    }
}

/// samod's dialer over a core-carrier byte-stream link.
struct CarrierDialer<S> {
    carrier: Arc<dyn Carrier>,
    target: NodeAddr,
    node: CatalogNode<S>,
}

impl<S: Store + 'static> samod::Dialer for CarrierDialer<S> {
    fn url(&self) -> samod::Url {
        format!("iroh://{}", self.target.id)
            .parse()
            .expect("an iroh URL parses")
    }

    fn connect(
        &self,
    ) -> futures::future::BoxFuture<
        'static,
        Result<Transport, Box<dyn std::error::Error + Send + Sync + 'static>>,
    > {
        let carrier = Arc::clone(&self.carrier);
        let target = self.target.clone();
        let node = self.node.clone();
        Box::pin(async move {
            let link = carrier.dial_stream(&target, ALPN).await?;
            let control = Arc::clone(&link.control);
            node.drive(link).map_err(|close| {
                control.close(close.into());
                Box::new(core_carrier::CarrierError::Closed(close.into()))
                    as Box<dyn std::error::Error + Send + Sync>
            })
        })
    }
}
