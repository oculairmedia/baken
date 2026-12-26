use super::*;

struct Echo;

#[async_trait::async_trait]
impl core_carrier::ProtocolHandler for Echo {
    async fn serve(&self, mut accepted: core_carrier::AcceptedLink) {
        accepted.link.on_peer_capabilities(&["frame_part".into()]);
        if let Some(frame) = accepted.control.recv().await {
            accepted.link.send_control(frame).await.unwrap();
            accepted.link.push(Frame::from("one")).await.unwrap();
            accepted.link.push(Frame::from("two")).await.unwrap();
        }
        if let Some(mut call) = accepted.calls.accept().await {
            let request = call.source.recv().await.unwrap();
            assert!(call.source.recv().await.is_none());
            call.sink.send(request).await.unwrap();
            call.sink.finish().await.unwrap();
        }
        accepted.link.closed().await;
    }
}

const ALPN: &[u8] = b"/letta/appserver/0";

async fn pair() -> (IrohNode, Arc<CarrierEndpoint>, Arc<CarrierLink>) {
    let protocols = Protocols::builder().accept(ALPN, Echo).build();
    let node = IrohNode::bind(IrohConfig::loopback([41; 32]), protocols)
        .await
        .unwrap();
    let endpoint = CarrierEndpoint::start(vec![42; 32], "127.0.0.1:0".into())
        .await
        .unwrap();
    let link = endpoint
        .dial(PeerAddress::from_core(&node.addr()), ALPN.to_vec())
        .await
        .unwrap();
    (node, endpoint, link)
}

#[tokio::test]
async fn dial_sends_and_receives_control() {
    tokio::time::timeout(std::time::Duration::from_secs(10), async {
        let (_node, _endpoint, link) = pair().await;
        link.send_control(b"hello".to_vec()).await.unwrap();
        assert_eq!(
            link.receive_control().await.unwrap(),
            Some(b"hello".to_vec())
        );
    })
    .await
    .unwrap();
}

async fn bounded<T>(future: impl Future<Output = T>) -> T {
    tokio::time::timeout(std::time::Duration::from_secs(15), future)
        .await
        .unwrap()
}

#[tokio::test]
async fn push_is_received_one_frame_per_call() {
    bounded(Box::pin(async {
        let (_node, _endpoint, link) = pair().await;
        link.send_control(b"start".to_vec()).await.unwrap();
        assert_eq!(link.receive_push().await.unwrap(), Some(b"one".to_vec()));
        assert_eq!(link.receive_push().await.unwrap(), Some(b"two".to_vec()));
    }))
    .await;
}

#[tokio::test]
async fn call_lane_half_closes() {
    bounded(Box::pin(async {
        let (_node, _endpoint, link) = pair().await;
        link.send_control(b"start".to_vec()).await.unwrap();
        let call = link.open_call(b"request".to_vec()).await.unwrap();
        call.finish().await.unwrap();
        assert_eq!(call.receive().await.unwrap(), Some(b"request".to_vec()));
        assert_eq!(call.receive().await.unwrap(), None);
    }))
    .await;
}

async fn pending_push(
    link: &CarrierLink,
) -> std::pin::Pin<Box<impl Future<Output = Result<Option<Vec<u8>>, CarrierFailure>> + use<>>> {
    let mut pending = Box::pin(link.receive_lane(Arc::clone(&link.push)));
    loop {
        tokio::select! {
            result = &mut pending => panic!("receive completed early: {result:?}"),
            () = tokio::task::yield_now() => {},
        }
        if link.push.try_lock().is_err() {
            return pending;
        }
    }
}

#[tokio::test]
async fn cancelled_receive_stops_its_task() {
    bounded(Box::pin(async {
        let (_node, _endpoint, link) = pair().await;
        let pending = pending_push(&link).await;
        drop(pending);
        drop(link.push.lock().await);
        link.send_control(b"start".to_vec()).await.unwrap();
        assert_eq!(link.receive_push().await.unwrap(), Some(b"one".to_vec()));
    }))
    .await;
}

#[tokio::test]
async fn dropping_the_link_ends_a_pending_receive() {
    bounded(Box::pin(async {
        let (_node, _endpoint, link) = pair().await;
        let pending = pending_push(&link).await;
        drop(link);
        assert!(matches!(pending.await, Err(CarrierFailure::Closed { .. })));
    }))
    .await;
}

#[tokio::test]
async fn close_twice_is_harmless() {
    bounded(Box::pin(async {
        let (_node, _endpoint, link) = pair().await;
        let pending = pending_push(&link).await;
        link.close(4403, "peer_revoked".into());
        link.close(0, "closed".into());
        assert_eq!(
            link.closed().await.unwrap(),
            CarrierClosure::AppClosed {
                code: 4403,
                reason: "peer_revoked".into()
            }
        );
        assert!(matches!(pending.await, Err(CarrierFailure::Closed { .. })));
    }))
    .await;
}

#[tokio::test]
async fn peer_loss_is_reported_as_lost() {
    bounded(Box::pin(async {
        let (node, _endpoint, link) = pair().await;
        let pending = pending_push(&link).await;
        node.shutdown().await;
        assert_eq!(link.closed().await.unwrap(), CarrierClosure::Lost);
        assert!(matches!(pending.await, Err(CarrierFailure::Lost)));
    }))
    .await;
}

#[tokio::test]
async fn large_control_frame_arrives_whole() {
    bounded(Box::pin(async {
        let (_node, _endpoint, link) = pair().await;
        let large = vec![b'x'; core_proto::codec::MAX_FRAME_BYTES + 1];
        link.send_control(large.clone()).await.unwrap();
        assert_eq!(link.receive_control().await.unwrap(), Some(large));
    }))
    .await;
}

#[tokio::test]
async fn dropping_endpoint_ends_live_links() {
    bounded(Box::pin(async {
        let (_node, endpoint, link) = pair().await;
        drop(endpoint);
        let _closure = link.closed().await.unwrap();
    }))
    .await;
}

async fn serving_pair() -> (Arc<CarrierEndpoint>, Arc<CarrierEndpoint>, Arc<CarrierLink>) {
    let server = CarrierEndpoint::start_serving(vec![45; 32], "127.0.0.1:0".into(), ALPN.to_vec())
        .await
        .unwrap();
    let client = CarrierEndpoint::start(vec![46; 32], "127.0.0.1:0".into())
        .await
        .unwrap();
    let link = dial_serving(&client, &server).await;
    (server, client, link)
}

async fn dial_serving(client: &CarrierEndpoint, server: &CarrierEndpoint) -> Arc<CarrierLink> {
    let link = client.dial(server.address(), ALPN.to_vec()).await.unwrap();
    link.send_control(b"hello".to_vec()).await.unwrap();
    link
}

#[tokio::test]
async fn cancel_resets_peer_read_instead_of_fin() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let incoming = server.listener().unwrap().accept().await.unwrap();
        let call = link.open_call(b"request".to_vec()).await.unwrap();
        let peer = incoming.accept_call().await.unwrap();
        assert_eq!(peer.receive().await.unwrap(), Some(b"request".to_vec()));
        call.cancel();
        assert!(matches!(
            peer.receive().await,
            Err(CarrierFailure::ProtocolViolation)
        ));
        assert!(peer.receive().await.is_err());
        link.send_control(b"still alive".to_vec()).await.unwrap();
        assert_eq!(
            incoming.receive_control().await.unwrap(),
            Some(b"hello".to_vec())
        );
        assert_eq!(
            incoming.receive_control().await.unwrap(),
            Some(b"still alive".to_vec())
        );
    }))
    .await;
}

#[tokio::test]
async fn serving_parts_are_gated_and_unread_bulk_does_not_block_control() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let incoming = server.listener().unwrap().accept().await.unwrap();
        let large = vec![b'x'; 4 * core_proto::codec::MAX_FRAME_BYTES];
        assert!(incoming.send_push(large.clone()).await.is_err());
        incoming.set_peer_frame_parts(true);
        let bulk = Arc::clone(&incoming);
        let payload = large.clone();
        let pending = tokio::spawn(async move { bulk.send_push(payload).await });
        incoming
            .send_control(b"independent".to_vec())
            .await
            .unwrap();
        assert_eq!(
            link.receive_control().await.unwrap(),
            Some(b"independent".to_vec())
        );
        assert_eq!(link.receive_push().await.unwrap(), Some(large));
        pending.await.unwrap().unwrap();
    }))
    .await;
}

#[tokio::test]
async fn listener_queue_refuses_excess_and_closes_waiting_links() {
    bounded(Box::pin(async {
        let (server, client, first) = serving_pair().await;
        let listener = server.listener().unwrap();
        let mut queued = vec![first];
        for _ in 1..16 {
            queued.push(dial_serving(&client, &server).await);
        }
        listener.wait_for_queued(16).await;
        let excess = dial_serving(&client, &server).await;
        assert_eq!(
            excess.closed().await.unwrap(),
            CarrierClosure::AppClosed {
                code: 4503,
                reason: "busy".into()
            }
        );
        listener.stop_accepting();
        for link in queued {
            assert_eq!(
                link.closed().await.unwrap(),
                CarrierClosure::AppClosed {
                    code: 4504,
                    reason: "listener_closed".into()
                }
            );
        }
        assert!(matches!(
            listener.accept().await,
            Err(CarrierFailure::Closed { .. })
        ));
    }))
    .await;
}

#[tokio::test]
async fn dropping_server_closes_queued_links() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let listener = server.listener().unwrap();
        listener.wait_for_queued(1).await;
        drop(server);
        assert_eq!(
            link.closed().await.unwrap(),
            CarrierClosure::AppClosed {
                code: 4504,
                reason: "listener_closed".into()
            }
        );
    }))
    .await;
}
