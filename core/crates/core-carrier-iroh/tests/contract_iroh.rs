//! The node-carrier v1 contract suite on the Iroh carrier: three loopback endpoints (node, shell,
//! outsider) with relays and address lookup disabled, so nothing leaves the host. A loopback UDP
//! proxy between `shell` and `node` with a short `idle_timeout` lets `a_transport_loss_is_lost`
//! drop packets silently without closing either endpoint.

use std::io::ErrorKind;
use std::net::{Ipv4Addr, SocketAddr, UdpSocket};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::contract::{ContractHarness, HarnessEndpoints};
use core_carrier::{AcceptedLink, Carrier, LinkClosure, NodeAddr, ProtocolHandler, Protocols};
use core_carrier_iroh::{IrohConfig, IrohNode, node_id_of_secret};

const TEST_IDLE_TIMEOUT: Duration = Duration::from_millis(600);

/// Loopback UDP forwarder whose forwarding can be cut silently (simulating blackholed transport).
struct UdpCutProxy {
    addr: SocketAddr,
    forward: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
}

struct ProxyWorker {
    socket: UdpSocket,
    target: SocketAddr,
    client: Option<SocketAddr>,
}

impl ProxyWorker {
    fn forward(&mut self, from: SocketAddr, payload: &[u8]) {
        if from == self.target {
            if let Some(peer) = self.client {
                let _ = self.socket.send_to(payload, peer);
            }
            return;
        }
        self.client = Some(from);
        let _ = self.socket.send_to(payload, self.target);
    }

    fn run(mut self, forward: &AtomicBool, stop: &AtomicBool) {
        let mut buf = vec![0_u8; 65_535];
        while !stop.load(Ordering::Relaxed) {
            let (len, from) = match self.socket.recv_from(&mut buf) {
                Ok(packet) => packet,
                Err(err)
                    if matches!(
                        err.kind(),
                        ErrorKind::WouldBlock | ErrorKind::TimedOut | ErrorKind::Interrupted
                    ) =>
                {
                    continue;
                }
                Err(_) => break,
            };
            if forward.load(Ordering::Acquire) {
                self.forward(from, &buf[..len]);
            }
        }
    }
}

impl UdpCutProxy {
    fn start(target: SocketAddr) -> Self {
        let socket = UdpSocket::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0)))
            .expect("bind loopback udp proxy");
        socket
            .set_read_timeout(Some(Duration::from_millis(20)))
            .expect("set read timeout");
        let addr = socket.local_addr().expect("proxy local addr");
        let forward = Arc::new(AtomicBool::new(true));
        let stop = Arc::new(AtomicBool::new(false));
        let thread_forward = Arc::clone(&forward);
        let thread_stop = Arc::clone(&stop);
        let worker = ProxyWorker {
            socket,
            target,
            client: None,
        };
        std::thread::spawn(move || {
            worker.run(&thread_forward, &thread_stop);
        });
        Self {
            addr,
            forward,
            stop,
        }
    }

    fn sever_handle(&self) -> Arc<AtomicBool> {
        Arc::clone(&self.forward)
    }

    fn stop_handle(&self) -> Arc<AtomicBool> {
        Arc::clone(&self.stop)
    }
}

#[derive(Clone, Copy, Debug, Default)]
struct IrohHarness;

async fn loopback(protocols: Protocols, idle_timeout: Option<Duration>) -> IrohNode {
    let mut config = IrohConfig::loopback(IrohConfig::random_secret_key());
    if let Some(timeout) = idle_timeout {
        config = config.with_idle_timeout(timeout);
    }
    IrohNode::bind(config, protocols)
        .await
        .expect("bind a loopback endpoint")
}

#[async_trait]
impl ContractHarness for IrohHarness {
    async fn start(&self, protocols: Protocols) -> HarnessEndpoints {
        let node = loopback(protocols, Some(TEST_IDLE_TIMEOUT)).await;
        let shell = loopback(Protocols::none(), Some(TEST_IDLE_TIMEOUT)).await;
        let outsider = loopback(Protocols::none(), Some(TEST_IDLE_TIMEOUT)).await;
        let real_addr = node.addr();
        let target = *real_addr
            .direct
            .first()
            .expect("the loopback node has a direct address");
        let proxy = UdpCutProxy::start(target);
        let sever_flag = proxy.sever_handle();
        let stop_flag = proxy.stop_handle();
        let node_addr = NodeAddr {
            id: real_addr.id,
            direct: vec![proxy.addr],
            relay: None,
        };
        let nobody = node_id_of_secret(&IrohConfig::random_secret_key());
        HarnessEndpoints {
            shell: Arc::new(shell.carrier()),
            outsider: Some(Arc::new(outsider.carrier())),
            node: node_addr,
            unreachable: NodeAddr::new(nobody),
            sever: Some(Box::new(move || {
                sever_flag.store(false, Ordering::Release);
            })),
            stop: Box::new(move || {
                Box::pin(async move {
                    stop_flag.store(true, Ordering::Release);
                    node.shutdown().await;
                    shell.shutdown().await;
                    outsider.shutdown().await;
                })
            }),
        }
    }
}

core_carrier::node_carrier_contract_tests!(IrohHarness);

struct HoldOpen;

#[async_trait]
impl ProtocolHandler for HoldOpen {
    async fn serve(&self, accepted: AcceptedLink) {
        let _ = accepted.link.closed().await;
    }
}

#[tokio::test]
async fn healthy_idle_link_survives_idle_timeout_while_severed_link_is_lost() {
    let node = loopback(
        Protocols::builder()
            .accept(b"baken/test-idle/1", HoldOpen)
            .build(),
        Some(TEST_IDLE_TIMEOUT),
    )
    .await;
    let shell = loopback(Protocols::none(), Some(TEST_IDLE_TIMEOUT)).await;
    let target = *node.addr().direct.first().expect("node direct addr");
    let proxy = UdpCutProxy::start(target);
    let node_addr = NodeAddr {
        id: node.id(),
        direct: vec![proxy.addr],
        relay: None,
    };

    let dialed = shell
        .carrier()
        .dial(&node_addr, b"baken/test-idle/1")
        .await
        .expect("dial through proxy");

    // Wait longer than TEST_IDLE_TIMEOUT with no app traffic: scaled keep-alives keep it open.
    tokio::time::sleep(TEST_IDLE_TIMEOUT * 2).await;
    assert_eq!(
        dialed.link.closure(),
        None,
        "healthy idle link should stay open beyond idle_timeout"
    );

    // Cut the UDP path silently without closing either endpoint; must trip well before iroh's 30 s default.
    proxy.sever_handle().store(false, Ordering::Release);
    let closed = tokio::time::timeout(Duration::from_secs(10), dialed.link.closed())
        .await
        .expect("link should close after idle_timeout");
    assert_eq!(closed, LinkClosure::Lost);

    proxy.stop_handle().store(true, Ordering::Release);
    node.shutdown().await;
    shell.shutdown().await;
}
