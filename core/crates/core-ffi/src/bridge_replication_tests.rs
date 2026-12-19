//! Tests: replication-v1 over the exported surface. A holder and a replica on one in-process
//! network: the replica's stream names the holder and is current; a stop ends the stream with
//! `on_closed` and releases the listener; a cancel releases it without `on_closed`.

use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use super::{eventually, move_pair};
use crate::{CoreError, ReplicationListener, ReplicationStatus};

enum Delivery {
    Status(Option<ReplicationStatus>),
    Closed,
}

struct Statuses(Mutex<Sender<Delivery>>);

impl Statuses {
    fn send(&self, delivery: Delivery) {
        let _ = self
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .send(delivery);
    }
}

impl ReplicationListener for Statuses {
    fn on_status(&self, status: Option<ReplicationStatus>) {
        self.send(Delivery::Status(status));
    }

    fn on_closed(&self) {
        self.send(Delivery::Closed);
    }
}

fn listener() -> (Arc<Statuses>, Receiver<Delivery>) {
    let (sender, deliveries) = channel();
    (Arc::new(Statuses(Mutex::new(sender))), deliveries)
}

/// The first status on `deliveries` that `accept` takes.
fn await_status(
    deliveries: &Receiver<Delivery>,
    accept: impl Fn(&ReplicationStatus) -> bool,
) -> ReplicationStatus {
    loop {
        match deliveries
            .recv_timeout(Duration::from_secs(20))
            .expect("a status in time")
        {
            Delivery::Status(Some(status)) if accept(&status) => return status,
            Delivery::Status(_) => {}
            Delivery::Closed => panic!("the stream closed before the status arrived"),
        }
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_replica_names_the_holder_and_a_stop_ends_the_stream_cleanly() {
    const AGENT: &str = "agent-replication";
    let pair = move_pair(AGENT, None).await;
    let (statuses, deliveries) = listener();
    let stream = pair
        .b
        .subscribe_replication(
            AGENT.into(),
            Arc::clone(&statuses) as Arc<dyn ReplicationListener>,
        )
        .expect("subscribe");
    let holder = pair
        .a
        .placement(AGENT.into())
        .await
        .expect("placement")
        .expect("held");
    let current = tokio::task::spawn_blocking(move || {
        let status = await_status(&deliveries, |status| status.behind == 0);
        (status, deliveries)
    })
    .await
    .expect("deliveries");
    let (status, deliveries) = current;
    assert_eq!(status.agent_id, AGENT);
    assert_eq!(status.holder.as_deref(), Some(pair.id_a.as_str()));
    assert_eq!(status.state, "active");
    assert_eq!(status.epoch, holder.epoch_n);
    assert_eq!(status.local_tip_seq, holder.tip_seq);

    pair.b.stop().await.expect("stop b");
    let closed = tokio::task::spawn_blocking(move || {
        loop {
            match deliveries.recv_timeout(Duration::from_secs(20)) {
                Ok(Delivery::Closed) => break true,
                Ok(Delivery::Status(_)) => {}
                Err(_) => break false,
            }
        }
    })
    .await
    .expect("deliveries");
    assert!(closed, "a stop ends the stream with on_closed");
    eventually("the stream task to end", || {
        let finished = stream.is_finished();
        async move { finished }
    })
    .await;
    assert_eq!(
        Arc::strong_count(&statuses),
        1,
        "no listener is left behind"
    );
    assert!(matches!(
        pair.b.subscribe_replication(AGENT.into(), statuses),
        Err(CoreError::NotRunning)
    ));
    pair.a.stop().await.expect("stop a");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_cancel_releases_the_listener_without_closing() {
    const AGENT: &str = "agent-replication-cancel";
    let pair = move_pair(AGENT, None).await;
    let (statuses, deliveries) = listener();
    let stream = pair
        .a
        .subscribe_replication(
            AGENT.into(),
            Arc::clone(&statuses) as Arc<dyn ReplicationListener>,
        )
        .expect("subscribe");
    let id_a = pair.id_a.clone();
    let deliveries = tokio::task::spawn_blocking(move || {
        let status = await_status(&deliveries, |_| true);
        assert_eq!(
            status.holder.as_deref(),
            Some(id_a.as_str()),
            "the holder reads itself"
        );
        assert_eq!(status.behind, 0);
        deliveries
    })
    .await
    .expect("deliveries");
    stream.cancel();
    eventually("the cancelled task to end", || {
        let finished = stream.is_finished();
        async move { finished }
    })
    .await;
    assert_eq!(
        Arc::strong_count(&statuses),
        1,
        "a cancel drops the listener"
    );
    assert!(
        !deliveries
            .try_iter()
            .any(|delivery| matches!(delivery, Delivery::Closed)),
        "a cancel is not a close"
    );
    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
}
