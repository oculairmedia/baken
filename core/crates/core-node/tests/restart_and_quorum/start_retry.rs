//! Recovery tests for a runtime that refuses the first attach after installation.
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, PoisonError};
use std::time::Duration;

use core_carrier::{Carrier, NodeAddr, StreamLink, VerifiedPeer};
use core_node::{MoveOptions, wire::LOG_ALPN};
use tokio::io::AsyncReadExt as _;

use super::{
    Cbor, Cluster, FakeHost, Gate, SealedMove, connect, crash_after_seal, create_on, eventually,
    fixture, id, layout, pending_install, probe_peer, quorum_of_three, record, seal_in_both, tip,
    view,
};

impl FakeHost {
    fn refusing(detach_fails: bool) -> Arc<Self> {
        let host = Arc::new(Self::default());
        host.refuse_start.store(true, Ordering::SeqCst);
        host.refuse_stop.store(detach_fails, Ordering::SeqCst);
        host
    }

    fn blocked_start() -> Arc<Self> {
        Arc::new(Self {
            refuse_start: AtomicBool::new(true),
            release_refusal: Some(tokio::sync::Notify::new()),
            ..Self::default()
        })
    }

    fn fail_once_then_allow_start(&self) {
        self.refuse_start.store(false, Ordering::SeqCst);
        self.release_refusal
            .as_ref()
            .expect("blocked start")
            .notify_one();
    }

    fn count(&self, prefix: &str) -> usize {
        self.calls
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .iter()
            .filter(|s| s.starts_with(prefix))
            .count()
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn receiver_retries_only_startup_and_preserves_the_completed_install() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let SealedMove { agent, target, .. } = crash_after_seal(&cluster).await;
    let b = cluster
        .start_with_host(2, Some(target), FakeHost::refusing(false))
        .await;
    eventually("host refusal and detach", || b.host.count("stop ") > 0).await;
    let opened = record(&b, &agent).expect("open");
    assert_eq!(opened.epoch.claimant, id(2));
    assert_eq!(b.node.gate(&agent).expect("closed"), Gate::Moving);
    assert!(b.node.agent(&agent).flush().await.is_err());
    assert!(pending_install(&b, &agent).is_none());
    let memory = layout::to_native(&b.backend, &fixture().repo).join("x0-codeword.md");
    assert_eq!(
        std::fs::read_to_string(&memory).expect("installed"),
        "The codeword is HERON.\n"
    );
    std::fs::write(&memory, b"preserve after install").expect("local edit");
    b.host.refuse_start.store(false, Ordering::SeqCst);
    eventually("the same epoch to start", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    assert_eq!(record(&b, &agent).expect("placement").epoch, opened.epoch);
    assert_eq!(b.host.count("start "), 1);
    assert_eq!(
        std::fs::read(&memory).expect("preserved"),
        b"preserve after install"
    );
    b.node.agent(&agent).flush().await.expect("writer active");
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn uncertain_detach_keeps_the_gate_closed_and_does_not_retry() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let SealedMove { agent, target, .. } = crash_after_seal(&cluster).await;
    let b = cluster
        .start_with_host(2, Some(target), FakeHost::refusing(true))
        .await;
    eventually("uncertain detach", || b.host.count("stop ") > 0).await;
    b.host.refuse_start.store(false, Ordering::SeqCst);
    tokio::time::sleep(Duration::from_secs(2)).await;
    assert_eq!(b.host.count("refused"), 1);
    assert!(!b.host.started());
    assert_eq!(b.node.gate(&agent).expect("closed"), Gate::Moving);
    assert!(b.node.agent(&agent).flush().await.is_err());
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_new_epoch_wins_over_a_scheduled_restart() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let old = record(&a, &agent).expect("former holder");
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;
    let peer = probe_peer::NewHolder::claim(&cluster, &agent, &store.backup(), &old);
    let a = cluster
        .start_with_host(1, Some(store), FakeHost::refusing(false))
        .await;
    eventually("the first start to fail", || a.host.count("stop ") > 0).await;
    let mut link = peer.handshake(&cluster).await;
    peer.advertise(&mut link).await;
    a.host.refuse_start.store(false, Ordering::SeqCst);
    // An inventory has arrived but the signed epoch has not. Do not time out past its evidence.
    tokio::time::sleep(Duration::from_secs(2)).await;
    assert!(!a.host.started());
    peer.deliver(&mut link).await;
    assert_eq!(a.node.gate(&agent).expect("fenced"), Gate::NotHolder);
    assert_eq!(record(&a, &agent), Some(peer.placement));
    assert!(a.node.agent(&agent).flush().await.is_err());
    drop(link);
    a.node.shutdown().await;
    assert!(!a.host.started());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_higher_inventory_during_the_failed_start_survives_detach_and_backoff() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let old = record(&a, &agent).expect("former holder");
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;
    let peer = probe_peer::NewHolder::claim(&cluster, &agent, &store.backup(), &old);
    let a = cluster
        .start_with_host(1, Some(store), FakeHost::blocked_start())
        .await;
    eventually("start call in progress", || a.host.count("refused") == 1).await;

    let mut link = peer.handshake(&cluster).await;
    peer.advertise(&mut link).await;
    assert_eq!(a.host.count("stop "), 0, "inventory preceded detach");
    a.host.fail_once_then_allow_start();
    eventually("failed start detached", || a.host.count("stop ") == 1).await;
    tokio::time::sleep(Duration::from_secs(2)).await;
    assert_eq!(a.node.gate(&agent).expect("waiting"), Gate::Moving);
    assert!(a.node.agent(&agent).flush().await.is_err());
    assert!(
        !a.host.started(),
        "the advertised successor is still pending"
    );

    peer.deliver(&mut link).await;
    assert_eq!(record(&a, &agent), Some(peer.placement));
    assert_eq!(a.node.gate(&agent).expect("fenced"), Gate::NotHolder);
    drop(link);
    a.node.shutdown().await;
    assert!(!a.host.started());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_live_voter_does_not_have_to_redial_for_a_retry() {
    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(BTreeMap::from([(5, quorum_of_three())]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;

    let b = cluster.start(2, Some(Arc::new(store.backup()))).await;
    let a = cluster
        .start_with_host(1, Some(store), FakeHost::blocked_start())
        .await;
    connect(&b, &a).await;
    eventually("one session answered the initial probe", || {
        a.host.count("refused") == 1
    })
    .await;
    a.host.fail_once_then_allow_start();
    eventually("the original voter session to authorize retry", || {
        a.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    assert_eq!(a.host.count("stop "), 1);
    assert_eq!(a.host.count("start "), 1);
    a.node.agent(&agent).flush().await.expect("writer active");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_disconnected_voter_no_longer_authorizes_a_retry() {
    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(BTreeMap::from([(5, quorum_of_three())]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let store = Arc::clone(&a.store);
    a.node.shutdown().await;

    let b = cluster.start(2, Some(Arc::new(store.backup()))).await;
    let a = cluster
        .start_with_host(1, Some(store), FakeHost::blocked_start())
        .await;
    connect(&b, &a).await;
    eventually("A to reach the first attach", || {
        a.host.count("refused") == 1
    })
    .await;
    b.node.shutdown().await;
    a.host.fail_once_then_allow_start();
    eventually("A to detach", || a.host.count("stop ") == 1).await;
    tokio::time::sleep(Duration::from_secs(2)).await;
    assert!(!a.host.started());
    assert_eq!(a.node.gate(&agent).expect("no majority"), Gate::Moving);
    assert!(a.node.agent(&agent).flush().await.is_err());

    let c = cluster.start(3, Some(Arc::new(a.store.backup()))).await;
    connect(&c, &a).await;
    eventually("a fresh majority", || {
        a.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    assert_eq!(a.host.count("start "), 1);
    a.node.shutdown().await;
    c.node.shutdown().await;
}

/// Receipt of the opening hello proves the actor's startup watch has an unresolved
/// inventory. Retaining the stream makes the interruption independent of the retry timer.
async fn pending_inventory(cluster: &Cluster, receiver: u8) -> StreamLink {
    let peer = cluster.network.carrier(VerifiedPeer::Node(id(3)));
    let mut link = peer
        .dial_stream(&NodeAddr::new(id(receiver)), LOG_ALPN)
        .await
        .expect("open peer inventory");
    tokio::time::timeout(Duration::from_secs(10), link.stream.read_u8())
        .await
        .expect("hello deadline")
        .expect("first hello byte");
    link
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_successful_attach_without_its_voter_waits_for_new_proof_and_retries_only_startup() {
    interrupted_attach(false).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_successful_attach_without_its_voter_never_retries_an_uncertain_detach() {
    interrupted_attach(true).await;
}

async fn interrupted_attach(uncertain_stop: bool) {
    let temp = tempfile::tempdir().expect("tempdir");
    let policy = Cbor::Map(BTreeMap::from([(5, quorum_of_three())]));
    let cluster = Cluster::new(temp.path(), Some(policy));
    let SealedMove {
        agent,
        source,
        target,
        ..
    } = crash_after_seal(&cluster).await;
    let host = Arc::new(FakeHost {
        release_success: Some(tokio::sync::Notify::new()),
        refuse_stop: AtomicBool::new(uncertain_stop),
        ..FakeHost::default()
    });
    let b = cluster.start_with_host(2, Some(target), host).await;
    let a = cluster.start(1, Some(source)).await;
    connect(&a, &b).await;
    eventually("B's first attach", || b.host.count("attaching") == 1).await;
    let opened = record(&b, &agent).expect("claimed");
    assert!(pending_install(&b, &agent).is_none());

    let pending = pending_inventory(&cluster, 2).await;
    a.node.shutdown().await;
    b.host
        .release_success
        .as_ref()
        .expect("attach")
        .notify_one();
    eventually("withdrawn attachment", || b.host.count("stop ") == 1).await;
    assert!(b.node.agent(&agent).flush().await.is_err());
    assert_eq!(b.host.count("start "), 1);
    assert_eq!(record(&b, &agent), Some(opened.clone()));
    assert_eq!(b.node.gate(&agent).expect("not serving"), Gate::Moving);
    let memory = layout::to_native(&b.backend, &fixture().repo).join("x0-codeword.md");
    std::fs::write(&memory, b"edit after attach").expect("local edit");

    drop(pending);
    let c = cluster.start(3, Some(Arc::new(b.store.backup()))).await;
    connect(&c, &b).await;
    if uncertain_stop {
        tokio::time::sleep(Duration::from_secs(2)).await;
        assert_eq!(b.host.count("start "), 1);
        assert_eq!(b.node.gate(&agent).expect("uncertain"), Gate::Moving);
        assert!(b.node.agent(&agent).flush().await.is_err());
    } else {
        eventually("recovered with a fresh majority", || {
            b.node.gate(&agent).ok() == Some(Gate::Active)
        })
        .await;
        assert_eq!(b.host.count("start "), 2);
        b.node.agent(&agent).flush().await.expect("serving");
    }
    assert_eq!(b.host.count("stop "), 1);
    assert_eq!(record(&b, &agent).expect("placement").epoch, opened.epoch);
    assert_eq!(
        std::fs::read(&memory).expect("preserved"),
        b"edit after attach"
    );
    b.node.shutdown().await;
    c.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_new_live_move_retires_the_restart_parked_for_an_older_epoch() {
    let temp = tempfile::tempdir().expect("tempdir");
    let cluster = Cluster::new(temp.path(), None);
    let a = cluster.start(1, None).await;
    let agent = create_on(&a, &fixture()).await;
    let before_seal = Arc::clone(&a.store);
    a.node.shutdown().await;

    // B has the real signed handoff. A returns with a pre-seal copy of its store.
    let target = Arc::new(before_seal.backup());
    let members = view(cluster.constellation, &cluster.ops);
    seal_in_both(&members, &agent, &before_seal.backup(), &target);
    let b = cluster.start(2, Some(target)).await;
    eventually("B to accept the sealed handoff", || {
        b.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    let a = cluster
        .start_with_host(1, Some(before_seal), FakeHost::blocked_start())
        .await;
    eventually("A to attempt its old epoch", || {
        a.host.count("refused") == 1
    })
    .await;
    let pending = pending_inventory(&cluster, 1).await;
    a.host.fail_once_then_allow_start();
    eventually("A to detach and park its retry", || {
        a.host.count("stop ") == 1
    })
    .await;
    connect(&b, &a).await;
    eventually("A to learn B's signed open", || {
        tip(&a, &agent) == tip(&b, &agent) && a.node.gate(&agent).ok() == Some(Gate::NotHolder)
    })
    .await;

    let options = MoveOptions {
        quiesce_timeout_ms: 10_000,
        stop_turn: false,
    };
    let epoch = tokio::time::timeout(
        Duration::from_secs(30),
        b.node.agent(&agent).move_to_epoch(id(1), options),
    )
    .await
    .expect("move deadline")
    .expect("B moved the writer back to A");
    assert_eq!(epoch.claimant, id(1));
    assert_eq!(record(&a, &agent).expect("new owner").epoch, epoch);
    assert!(a.node.agent(&agent).flush().await.is_err());
    assert!(pending_install(&a, &agent).is_none());
    assert_eq!(a.host.count("start "), 0, "inventory still outstanding");
    assert_eq!(a.node.gate(&agent).expect("closed"), Gate::Moving);

    drop(pending);
    eventually("new epoch admitted", || {
        a.node.gate(&agent).ok() == Some(Gate::Active)
    })
    .await;
    tokio::time::sleep(Duration::from_secs(2)).await;
    a.node
        .agent(&agent)
        .flush()
        .await
        .expect("still serving the new epoch");
    assert_eq!(record(&a, &agent).expect("writer").epoch, epoch);
    assert_eq!(
        a.host.count("start "),
        1,
        "no second attach from the old probe"
    );
    assert_eq!(
        a.host.count("stop "),
        1,
        "only the failed initial attempt detached"
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}
