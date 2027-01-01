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

/// A push receive whose task holds the lane. The probe takes the lock for a moment; a task that
/// tries it just then reports `Busy`, as it must, and is started again.
async fn pending_push(
    link: &CarrierLink,
) -> std::pin::Pin<Box<impl Future<Output = Result<Option<Vec<u8>>, CarrierFailure>> + use<>>> {
    loop {
        let mut pending = Box::pin(link.receive_lane(Arc::clone(&link.push)));
        loop {
            tokio::select! {
                result = &mut pending => match result {
                    Err(CarrierFailure::Busy) => break,
                    other => panic!("receive completed early: {other:?}"),
                },
                () = tokio::task::yield_now() => {},
            }
            if link.push.try_lock().is_err() {
                return pending;
            }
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
        assert!(matches!(
            incoming.send_push(large.clone()).await,
            Err(CarrierFailure::TooLarge)
        ));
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
        // No greeting here: the refusal may close this link before a first frame could leave.
        let excess = client.dial(server.address(), ALPN.to_vec()).await.unwrap();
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

#[tokio::test]
async fn revocation_narrows_open_lanes() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let incoming = server.listener().unwrap().accept().await.unwrap();
        incoming.set_peer_frame_parts(true);
        incoming.receive_control().await.unwrap();
        let call = link.open_call(b"request".to_vec()).await.unwrap();
        let peer = incoming.accept_call().await.unwrap();
        peer.receive().await.unwrap();
        incoming.set_peer_frame_parts(false);
        let plain = b"still within the pre-auth bound".to_vec();
        link.send_control(plain.clone()).await.unwrap();
        assert_eq!(
            incoming.receive_control().await.unwrap(),
            Some(plain.clone())
        );
        call.send(plain.clone()).await.unwrap();
        assert_eq!(peer.receive().await.unwrap(), Some(plain));
        let large = vec![b'x'; core_proto::codec::MAX_FRAME_BYTES + 1];
        let (_, control) =
            tokio::join!(link.send_control(large.clone()), incoming.receive_control());
        assert!(matches!(control, Err(CarrierFailure::ProtocolViolation)));
        let (_, call) = tokio::join!(call.send(large), peer.receive());
        assert!(matches!(call, Err(CarrierFailure::ProtocolViolation)));
    }))
    .await;
}

#[tokio::test]
async fn close_reports_the_wire_code() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let incoming = server.listener().unwrap().accept().await.unwrap();
        link.close(u64::MAX, String::new());
        assert_eq!(
            link.closed().await.unwrap(),
            incoming.closed().await.unwrap()
        );
    }))
    .await;
}

fn bulk() -> Vec<u8> {
    vec![b'x'; MAX_REASSEMBLED_BYTES]
}

#[tokio::test]
async fn concurrent_lane_writes_return_busy() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let incoming = server.listener().unwrap().accept().await.unwrap();
        incoming.set_peer_frame_parts(true);
        let mut outgoing = Box::pin(link.send_control(bulk()));
        let mut control = Box::pin(incoming.send_control(bulk()));
        let mut push = Box::pin(incoming.send_push(bulk()));
        assert!(
            std::future::poll_fn(|cx| std::task::Poll::Ready(
                outgoing.as_mut().poll(cx).is_pending()
            ))
            .await
        );
        assert!(
            std::future::poll_fn(|cx| std::task::Poll::Ready(
                control.as_mut().poll(cx).is_pending()
            ))
            .await
        );
        assert!(
            std::future::poll_fn(|cx| std::task::Poll::Ready(push.as_mut().poll(cx).is_pending()))
                .await
        );
        let (a, b, c) = tokio::join!(
            link.send_control(vec![]),
            incoming.send_control(vec![]),
            incoming.send_push(vec![])
        );
        assert!(matches!(
            (a, b, c),
            (
                Err(CarrierFailure::Busy),
                Err(CarrierFailure::Busy),
                Err(CarrierFailure::Busy)
            )
        ));
    }))
    .await;
}

#[tokio::test]
async fn cancel_blocked_call_send() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let incoming = server.listener().unwrap().accept().await.unwrap();
        let call = link.open_call(b"request".to_vec()).await.unwrap();
        let peer = incoming.accept_call().await.unwrap();
        assert_eq!(peer.receive().await.unwrap(), Some(b"request".to_vec()));
        let mut send = Box::pin(call.send(bulk()));
        loop {
            tokio::select! {
                result = &mut send => panic!("send completed early: {result:?}"),
                () = tokio::task::yield_now() => {},
            }
            if call.sink.try_lock().is_err() {
                break;
            }
        }
        call.cancel();
        assert!(matches!(send.await, Err(CarrierFailure::Canceled)));
        assert!(peer.receive().await.is_err());
        link.send_control(b"alive".to_vec()).await.unwrap();
    }))
    .await;
}

#[tokio::test]
async fn accept_skips_a_closed_queued_peer() {
    bounded(Box::pin(async {
        let (server, client, link) = serving_pair().await;
        let listener = server.listener().unwrap();
        listener.wait_for_queued(1).await;
        link.close(0, "closed".into());
        listener.wait_for_first_closed().await;
        let next = dial_serving(&client, &server).await;
        next.send_control(b"live".to_vec()).await.unwrap();
        let accepted = listener.accept().await.unwrap();
        accepted.receive_control().await.unwrap();
        assert_eq!(
            accepted.receive_control().await.unwrap(),
            Some(b"live".to_vec())
        );
    }))
    .await;
}

#[tokio::test]
async fn cancel_accept_at_arrival() {
    bounded(Box::pin(async {
        let (server, client, _link) = serving_pair().await;
        let listener = server.listener().unwrap();
        let _first = listener.accept().await.unwrap();
        let mut accept = Box::pin(listener.accept());
        assert!(
            std::future::poll_fn(|cx| std::task::Poll::Ready(
                accept.as_mut().poll(cx).is_pending()
            ))
            .await
        );
        let mut arrivals = listener.arrivals();
        let next = dial_serving(&client, &server).await;
        arrivals.changed().await.unwrap();
        drop(accept);
        let accepted = listener.accept().await.unwrap();
        assert_eq!(
            accepted.receive_control().await.unwrap(),
            Some(b"hello".to_vec())
        );
        drop(next);
    }))
    .await;
}

#[tokio::test]
async fn arrival_after_listener_close_is_refused() {
    bounded(Box::pin(async {
        let (server, client, _link) = serving_pair().await;
        let listener = server.listener().unwrap();
        let _first = listener.accept().await.unwrap();
        let arriving = client.dial(server.address(), ALPN.to_vec()).await.unwrap();
        listener.stop_accepting();
        let _ = arriving.send_control(b"arriving".to_vec()).await;
        assert_eq!(
            arriving.closed().await.unwrap(),
            CarrierClosure::AppClosed {
                code: 4504,
                reason: "listener_closed".into()
            }
        );
    }))
    .await;
}

#[tokio::test]
async fn peer_stop_is_canceled_without_closing_link() {
    bounded(Box::pin(async {
        let (server, _client, link) = serving_pair().await;
        let incoming = server.listener().unwrap().accept().await.unwrap();
        let call = link.open_call(b"request".to_vec()).await.unwrap();
        let peer = incoming.accept_call().await.unwrap();
        assert_eq!(peer.receive().await.unwrap(), Some(b"request".to_vec()));
        peer.cancel();
        assert!(matches!(
            call.send(bulk()).await,
            Err(CarrierFailure::Canceled)
        ));
        link.send_control(b"alive".to_vec()).await.unwrap();
        incoming.receive_control().await.unwrap();
        assert_eq!(
            incoming.receive_control().await.unwrap(),
            Some(b"alive".to_vec())
        );
    }))
    .await;
}

#[tokio::test]
async fn canceled_write_releases_its_lane_permit() {
    bounded(Box::pin(async {
        let (_node, _endpoint, link) = pair().await;
        let writer = &link.control_writer;
        let (entered, ready) = tokio::sync::oneshot::channel();
        let mut pending = Box::pin(writer.send(&link.runtime, vec![], |_| async move {
            entered.send(()).unwrap();
            std::future::pending().await
        }));
        tokio::select! {
            result = &mut pending => panic!("write completed early: {result:?}"),
            result = ready => result.unwrap(),
        }
        assert!(matches!(
            link.send_control(vec![]).await,
            Err(CarrierFailure::Busy)
        ));
        drop(pending);
        drop(writer.0.lock().await);
        link.send_control(b"after cancel".to_vec()).await.unwrap();
        assert_eq!(
            link.receive_control().await.unwrap(),
            Some(b"after cancel".to_vec())
        );
    }))
    .await;
}
