//! Tests: held-agents-v1 over the exported surface. Each node's listener is told the agent's holder
//! once the placement copy reaches it, then the new holder after a move, without a read being
//! asked for (HA-6, HA-7, HA-9).

use std::sync::mpsc::{Receiver, Sender, channel};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use super::move_pair;
use crate::{CatalogHolding, HeldAgentsListener};

const AGENT: &str = "agent-held";

struct Holdings(Mutex<Sender<Vec<CatalogHolding>>>);

impl HeldAgentsListener for Holdings {
    fn on_held_agents(&self, holdings: Vec<CatalogHolding>) {
        let _ = self
            .0
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .send(holdings);
    }
}

/// The first delivery on `views` in which the agent's holder is `holder`, on a blocking thread.
async fn held_by(
    views: Receiver<Vec<CatalogHolding>>,
    holder: String,
) -> (Receiver<Vec<CatalogHolding>>, CatalogHolding) {
    tokio::task::spawn_blocking(move || {
        loop {
            let holdings = views
                .recv_timeout(Duration::from_secs(30))
                .unwrap_or_else(|_| panic!("no delivery naming {holder}"));
            if let Some(row) = holdings
                .into_iter()
                .find(|row| row.agent_id == AGENT && row.holder_node_id.as_deref() == Some(&holder))
            {
                return (views, row);
            }
        }
    })
    .await
    .expect("listener thread")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn each_nodes_listener_follows_the_agents_holder_through_a_move() {
    let pair = move_pair(AGENT, None).await;
    let (sender, views) = channel();
    let _stream = pair
        .b
        .subscribe_held_agents(Arc::new(Holdings(Mutex::new(sender))))
        .expect("subscribe");

    let (views, before) = held_by(views, pair.id_a.clone()).await;
    assert_eq!((before.name.as_str(), before.epoch_n), (AGENT, Some(1)));

    pair.a
        .move_agent(AGENT.into(), pair.id_b.clone())
        .await
        .expect("move");
    let (_views, after) = held_by(views, pair.id_b.clone()).await;
    assert_eq!(after.epoch_n, Some(2));
    let read = pair.a.held_agents().await.expect("held agents");
    assert!(
        read.iter().any(|row| row.agent_id == AGENT),
        "a one-shot read lists it too"
    );

    pair.a.stop().await.expect("stop a");
    pair.b.stop().await.expect("stop b");
}
