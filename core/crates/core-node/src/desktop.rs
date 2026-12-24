//! A single-use direct endpoint generation. Stop it before replacing the session.
use super::{
    handlers::{JOIN_ALPN, ManagedAccess},
    lock,
};
use core_carrier::{ByteStream, Carrier, NodeAddr, StreamHandler, StreamLink};
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicBool, Ordering},
};
use std::time::Duration;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    sync::mpsc,
    time::timeout,
};

const LIMIT: Duration = Duration::from_secs(8);

/// Ordered lifecycle notifications, including exactly one terminal disconnect.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Event {
    /// Peer proved the expected attempt.
    Matched,
    /// Exchange failed or timed out.
    Mismatched,
    /// This generation is permanently fenced.
    Disconnected,
}
#[derive(PartialEq, Eq)]
enum Phase {
    Waiting,
    Exchanging,
    Matched,
    Authorized(std::collections::BTreeMap<super::LogId, String>),
    Ended,
}

/// One attempt, shared between the inbound hook, outbound carrier and join watcher.
pub struct Session {
    pub(super) gate: Arc<ManagedAccess>,
    remote: NodeAddr,
    expected: [u8; 96],
    dialer: bool,
    phase: Mutex<Phase>,
    events: mpsc::UnboundedSender<Event>,
    receiver: tokio::sync::Mutex<mpsc::UnboundedReceiver<Event>>,
    ended: tokio::sync::watch::Sender<bool>,
}
impl Session {
    /// Pin a session and add operation (canonical lowercase hex) to one direct peer.
    #[must_use]
    pub fn new(remote: NodeAddr, session: &str, add: &str, dialer: bool) -> Option<Arc<Self>> {
        if session.len() != 32
            || add.len() != 64
            || !session
                .bytes()
                .chain(add.bytes())
                .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
            || remote.direct.len() != 1
            || remote.relay.is_some()
        {
            return None;
        }
        let mut expected = [0; 96];
        expected[..32].copy_from_slice(session.as_bytes());
        expected[32..].copy_from_slice(add.as_bytes());
        let (events, receiver) = mpsc::unbounded_channel();
        Some(Arc::new(Self {
            gate: Arc::new(ManagedAccess {
                peer: remote.id,
                authorized: AtomicBool::new(false),
            }),
            remote,
            expected,
            dialer,
            phase: Mutex::new(Phase::Waiting),
            events,
            receiver: tokio::sync::Mutex::new(receiver),
            ended: tokio::sync::watch::Sender::new(false),
        }))
    }
    /// Is this the pinned generation?
    #[must_use]
    pub fn matches(&self, id: &str) -> bool {
        self.expected[..32] == *id.as_bytes()
    }
    /// Only the exact pin may be dialled, and only after owner authorization.
    #[must_use]
    pub fn permits(&self, peer: &NodeAddr) -> bool {
        self.remote == *peer && self.gate.authorized.load(Ordering::Acquire)
    }
    /// Admit ordinary traffic only after a successful join.
    #[must_use]
    pub fn authorize(&self) -> bool {
        let mut phase = lock(&self.phase);
        if *phase != Phase::Matched {
            return false;
        }
        *phase = Phase::Authorized(std::collections::BTreeMap::new());
        self.gate.authorized.store(true, Ordering::Release);
        true
    }
    /// Publish only for a live authorized attempt.
    #[must_use]
    pub fn set_readiness(&self, agent: &super::AgentId, state: &str) -> bool {
        if !matches!(
            state,
            "READY"
                | "NOT_ADMITTED"
                | "NOT_LINKED"
                | "WRITER_UNAVAILABLE"
                | "NOT_CAUGHT_UP"
                | "RUNTIME_MISMATCH"
                | "PROVIDER_UNAVAILABLE"
        ) {
            return false;
        }
        let mut phase = lock(&self.phase);
        let Phase::Authorized(entries) = &mut *phase else {
            return false;
        };
        entries.insert(core_log::hashes::log_id(agent), state.to_owned());
        true
    }
    /// Revoke access and wake the endpoint shutdown watcher.
    pub fn end(&self) {
        self.finish(false);
    }
    fn finish(&self, failed: bool) {
        let mut phase = lock(&self.phase);
        if *phase == Phase::Ended {
            return;
        }
        *phase = Phase::Ended;
        self.gate.authorized.store(false, Ordering::Release);
        if failed {
            let _ = self.events.send(Event::Mismatched);
        }
        self.ended.send_replace(true);
        let _ = self.events.send(Event::Disconnected);
    }
    /// Wait for the next transition; none after the terminal event.
    pub async fn next(&self) -> Option<Event> {
        let mut rx = self.receiver.lock().await;
        if *self.ended.borrow() && rx.is_empty() {
            return None;
        }
        rx.recv().await
    }
    /// Wait for revocation or connection loss.
    pub async fn ended(&self) {
        let _ = self.ended.subscribe().wait_for(|ended| *ended).await;
    }
    fn reserve(&self, dialer: bool) -> bool {
        let mut phase = lock(&self.phase);
        if self.dialer != dialer || *phase != Phase::Waiting {
            return false;
        }
        *phase = Phase::Exchanging;
        true
    }
    /// Run on the endpoint runtime until the authenticated channel ends.
    pub async fn dial(&self, carrier: &dyn Carrier) {
        if !self.reserve(true) {
            return;
        }
        match timeout(LIMIT, carrier.dial_stream(&self.remote, JOIN_ALPN)).await {
            Ok(Ok(link)) => self.run(link).await,
            _ => self.finish(true),
        }
    }
    async fn run(&self, mut link: StreamLink) {
        if link.control.remote().node_id() != Some(&self.remote.id)
            || !exchange(&mut *link.stream, &self.expected, self.dialer).await
        {
            self.finish(true);
            return;
        }
        {
            let mut phase = lock(&self.phase);
            if *phase != Phase::Exchanging {
                return;
            }
            *phase = Phase::Matched;
            let _ = self.events.send(Event::Matched);
        }
        // The stream stays open as a liveness witness. Any further byte is a replay.
        tokio::select! {_=link.stream.read_u8()=>{},_=link.control.closed()=>{},()=self.ended()=>{}}
        self.end();
    }
}
pub(super) struct Join(pub(super) Arc<Session>);
#[async_trait::async_trait]
impl StreamHandler for Join {
    async fn serve(&self, link: StreamLink) {
        if self.0.reserve(false) {
            self.0.run(link).await;
        }
    }
}

// Request: u16 BE size, session and add. Response: 0 (reject) or 1 plus the exact echo.
async fn exchange(io: &mut dyn ByteStream, expected: &[u8; 96], dialer: bool) -> bool {
    let exchange = async {
        let mut frame = [0; 96];
        if dialer {
            io.write_u16(96).await?;
            io.write_all(expected).await?;
            io.flush().await?;
            if io.read_u8().await? != 1 {
                return Ok(false);
            }
            io.read_exact(&mut frame).await?;
            Ok(frame == *expected)
        } else {
            let valid = io.read_u16().await? == 96 && {
                io.read_exact(&mut frame).await?;
                frame == *expected
            };
            io.write_u8(u8::from(valid)).await?;
            if valid {
                io.write_all(expected).await?;
            }
            io.flush().await?;
            Ok::<_, std::io::Error>(valid)
        }
    };
    matches!(timeout(LIMIT, exchange).await, Ok(Ok(true)))
}
/// Keep the vote and enqueue atomic with withdrawal and link loss.
pub(crate) fn vote<T>(
    session: Option<&Arc<Session>>,
    agent: super::LogId,
    send: impl FnOnce(Option<String>) -> T,
) -> T {
    let Some(session) = session else {
        return send(None);
    };
    let phase = lock(&session.phase);
    let state = match &*phase {
        Phase::Authorized(entries) => entries.get(&agent).map_or("NOT_LINKED", String::as_str),
        _ => "NOT_LINKED",
    };
    send((state != "READY").then(|| format!("desktop_{}", state.to_ascii_lowercase())))
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncWriteExt;
    #[tokio::test(start_paused = true)]
    async fn bounded_join() {
        let expected = [97; 96];
        for changed in [0, 32, 96] {
            let (mut tx, mut rx) = tokio::io::duplex(256);
            let mut data = expected.to_vec();
            if changed == 96 {
                data.push(1);
            } else {
                data[changed] = 98;
            }
            tx.write_u16(u16::try_from(data.len()).expect("length"))
                .await
                .expect("length");
            tx.write_all(&data).await.expect("send");
            assert!(!exchange(&mut rx, &expected, false).await);
        }
        let (_tx, mut rx) = tokio::io::duplex(256);
        assert!(!exchange(&mut rx, &expected, false).await);
    }
}
