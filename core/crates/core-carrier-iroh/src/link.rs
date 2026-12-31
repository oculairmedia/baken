//! Both ends of an Iroh link: lanes as QUIC streams, frames as core-proto's codec.

use std::collections::VecDeque;
use std::fmt;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::{
    AcceptedLink, AppClose, CallLane, CallSource, CarrierError, DialedLink, Frame, FrameSink,
    FrameSource, InboundSource, Lane, Link, LinkClosure, LinkControl, NodeAddr, PeerLink,
    Protocols, StreamLink, VerifiedPeer,
};
use core_proto::NodeId;
use core_proto::capability::FRAME_PART;
use core_proto::codec::{FrameDecoder, Limits, encode_frame, encode_frame_parts};
use iroh::endpoint::{Connection, ConnectionError, RecvStream, SendStream, VarInt, WriteError};
use iroh::protocol::{AcceptError, ProtocolHandler};
use tokio::sync::{Mutex, mpsc, watch};

use crate::node_id;

/// Largest chunk read from a stream at once.
const READ_CHUNK: usize = 64 * 1024;

/// How long a node waits for a dialler's control and push lanes after the handshake.
const LANE_SETUP: Duration = Duration::from_secs(15);

/// How a link ended, from a connection error: an application close is passed through unchanged,
/// except `(0, "")`, which iroh emits on implicit endpoint shutdown (`Endpoint::close()`) rather
/// than an orderly `(0, "closed")` detach and therefore maps to [`LinkClosure::Lost`]; a local
/// close is `None` (the closing end recorded its own closure); anything else is
/// [`LinkClosure::Lost`].
#[must_use]
pub fn closure_of(error: &ConnectionError) -> Option<LinkClosure> {
    match error {
        ConnectionError::ApplicationClosed(close)
            if close.error_code.into_inner() == 0 && close.reason.is_empty() =>
        {
            Some(LinkClosure::Lost)
        }
        ConnectionError::ApplicationClosed(close) => Some(LinkClosure::App(AppClose::new(
            close.error_code.into_inner(),
            String::from_utf8_lossy(&close.reason),
        ))),
        ConnectionError::LocallyClosed => None,
        _ => Some(LinkClosure::Lost),
    }
}

/// What both ends of one link share: the connection and its closure.
struct State {
    connection: Connection,
    closure: watch::Sender<Option<LinkClosure>>,
}

impl State {
    fn remote_addr(&self) -> Option<NodeAddr> {
        let mut addr = NodeAddr::new(node_id(self.connection.remote_id()));
        for path in self.connection.paths().iter() {
            match path.remote_addr() {
                iroh::TransportAddr::Ip(ip) => addr.direct.push(*ip),
                iroh::TransportAddr::Relay(relay) => addr.relay = Some(relay.to_string()),
                _ => {}
            }
        }
        (!addr.direct.is_empty() || addr.relay.is_some()).then_some(addr)
    }

    fn new(connection: Connection) -> Arc<Self> {
        let (closure, _) = watch::channel(None);
        let state = Arc::new(Self {
            connection,
            closure,
        });
        let watcher = Arc::clone(&state);
        core_carrier::runtime::spawn(async move {
            let error = watcher.connection.closed().await;
            watcher.record(closure_of(&error).unwrap_or(LinkClosure::Lost));
        });
        state
    }

    /// Records the connection's closure if it has already closed (no wait; the watcher task records it
    /// too, and the first record wins).
    fn record_if_closed(&self) {
        if let Some(error) = self.connection.close_reason() {
            self.record(closure_of(&error).unwrap_or(LinkClosure::Lost));
        }
    }

    /// Sets the closure once.
    fn record(&self, closure: LinkClosure) {
        self.closure.send_if_modified(|current| {
            if current.is_some() {
                false
            } else {
                *current = Some(closure);
                true
            }
        });
    }

    fn closure(&self) -> Option<LinkClosure> {
        self.closure.borrow().clone()
    }

    fn ensure_open(&self) -> Result<(), CarrierError> {
        self.closure()
            .map_or(Ok(()), |closure| Err(CarrierError::Closed(closure)))
    }

    fn close(&self, mut close: AppClose) {
        if self.closure().is_some() {
            return;
        }
        let code = VarInt::from_u64(close.code).unwrap_or(VarInt::MAX);
        close.code = code.into_inner();
        let reason = close.reason.clone();
        let closure = if code.into_inner() == 0 && reason.is_empty() {
            LinkClosure::Lost
        } else {
            LinkClosure::App(close)
        };
        self.record(closure);
        self.connection.close(code, reason.as_bytes());
    }

    async fn closed(&self) -> LinkClosure {
        let mut receiver = self.closure.subscribe();
        match receiver.wait_for(Option::is_some).await {
            Ok(closure) => closure.clone().unwrap_or(LinkClosure::Lost),
            Err(_) => LinkClosure::Lost,
        }
    }

    /// The carrier error for a failed write.
    fn write_error(&self, error: &WriteError) -> CarrierError {
        match error {
            WriteError::ConnectionLost(lost) => {
                if let Some(closure) = closure_of(lost) {
                    self.record(closure);
                }
                CarrierError::Closed(self.closure().unwrap_or(LinkClosure::Lost))
            }
            _ => match self.closure() {
                Some(closure) => CarrierError::Closed(closure),
                None if matches!(error, WriteError::Stopped(_)) => CarrierError::LaneStopped,
                None => CarrierError::Finished,
            },
        }
    }

    fn opening_error(&self, error: &ConnectionError) -> CarrierError {
        if let Some(closure) = closure_of(error) {
            self.record(closure);
        }
        CarrierError::Closed(self.closure().unwrap_or(LinkClosure::Lost))
    }
}

/// Whether frames may go out as `frame_part`s, and how much a reader may reassemble.
#[derive(Clone)]
struct Encoding {
    peer_frame_part: Arc<AtomicBool>,
}

impl Encoding {
    fn new(peer_frame_part: bool) -> Self {
        Self {
            peer_frame_part: Arc::new(AtomicBool::new(peer_frame_part)),
        }
    }

    fn parts_allowed(&self) -> bool {
        self.peer_frame_part.load(Ordering::Acquire)
    }

    fn encode(&self, frame: &Frame) -> Result<Vec<Vec<u8>>, CarrierError> {
        let encoded = if self.parts_allowed() {
            encode_frame_parts(frame.as_str(), Limits::DEFAULT)
        } else {
            encode_frame(frame.as_str(), Limits::DEFAULT).map(|bytes| vec![bytes])
        };
        encoded.map_err(|error| CarrierError::FrameTooLarge(error.to_string()))
    }

    fn limits(&self) -> Limits {
        if self.parts_allowed() {
            Limits::DEFAULT
        } else {
            Limits::PRE_AUTH
        }
    }
}

/// The writing half of one stream.
struct StreamSink {
    send: Mutex<SendStream>,
    state: Arc<State>,
    encoding: Encoding,
    control: bool,
    stopped: AtomicBool,
}

impl StreamSink {
    fn new(send: SendStream, state: &Arc<State>, encoding: &Encoding, control: bool) -> Self {
        Self {
            send: Mutex::new(send),
            state: Arc::clone(state),
            encoding: encoding.clone(),
            control,
            stopped: AtomicBool::new(false),
        }
    }

    fn ensure_writable(&self) -> Result<(), CarrierError> {
        self.state.ensure_open()?;
        if self.stopped.load(Ordering::Relaxed) {
            return Err(CarrierError::LaneStopped);
        }
        Ok(())
    }

    async fn write(&self, frame: &Frame) -> Result<(), CarrierError> {
        self.state.ensure_open()?;
        let mut send = self.send.lock().await;
        self.ensure_writable()?;
        let parts = self.encoding.encode(frame)?;
        let mut write = FrameWrite {
            send: &mut send,
            started: false,
            control: self.control.then_some(self.state.as_ref()),
        };
        for part in parts {
            if let Err(error) = write.part(&part).await {
                if matches!(error, WriteError::Stopped(_)) {
                    // STOP_SENDING already terminated this lane, not the connection.
                    self.stopped.store(true, Ordering::Relaxed);
                    write.started = false;
                }
                return Err(self.state.write_error(&error));
            }
        }
        write.started = false;
        Ok(())
    }
}

/// Reset before releasing the stream lock if a logical frame is left incomplete.
struct FrameWrite<'a> {
    send: &'a mut SendStream,
    started: bool,
    control: Option<&'a State>,
}

impl FrameWrite<'_> {
    async fn part(&mut self, mut bytes: &[u8]) -> Result<(), WriteError> {
        while !bytes.is_empty() {
            // Unlike write_all, write cannot consume bytes when it returns Pending.
            let written = self.send.write(bytes).await?;
            self.started = true;
            bytes = &bytes[written..];
        }
        Ok(())
    }
}

impl Drop for FrameWrite<'_> {
    fn drop(&mut self) {
        if self.started {
            let _ = self.send.reset(VarInt::from_u32(0));
            if let Some(state) = self.control {
                // Keep the peer's own close if one already arrived.
                state.record_if_closed();
                state.close(AppClose::new(0, ""));
            }
        }
    }
}

#[async_trait]
impl FrameSink for StreamSink {
    async fn reset(&self) {
        let _ = self.send.lock().await.reset(VarInt::from_u32(0));
    }

    async fn send(&self, frame: Frame) -> Result<(), CarrierError> {
        self.write(&frame).await
    }

    async fn finish(&self) -> Result<(), CarrierError> {
        self.state.ensure_open()?;
        let mut send = self.send.lock().await;
        self.ensure_writable()?;
        send.finish().map_err(|_| CarrierError::Finished)
    }
}

/// The reading half of one stream. A protocol error in the stream ends it (the source completes).
pub(crate) struct StreamSource {
    recv: RecvStream,
    state: Arc<State>,
    decoder: Option<FrameDecoder>,
    pending: VecDeque<Frame>,
    encoding: Encoding,
    failure: Option<CarrierError>,
}

impl StreamSource {
    fn new(recv: RecvStream, state: &Arc<State>, encoding: &Encoding) -> Self {
        Self {
            recv,
            state: Arc::clone(state),
            decoder: Some(FrameDecoder::new(encoding.limits())),
            pending: VecDeque::new(),
            encoding: encoding.clone(),
            failure: None,
        }
    }
}

impl StreamSource {
    pub(crate) async fn receive(&mut self) -> Result<Option<Frame>, CarrierError> {
        self.state.record_if_closed();
        self.state.ensure_open()?;
        if let Some(error) = &self.failure {
            return Err(error.clone());
        }
        let result = self.read_frame().await;
        if let Err(error) = &result {
            self.failure = Some(error.clone());
        }
        result
    }

    /// Samples the reassembly limit before decoding each chunk. A concurrent update takes
    /// effect on the next chunk if decoding has started. A partial frame exceeding the
    /// new bound is rejected on the next part; already decoded frames remain deliverable.
    async fn read_frame(&mut self) -> Result<Option<Frame>, CarrierError> {
        loop {
            if let Some(frame) = self.pending.pop_front() {
                return Ok(Some(frame));
            }
            let Some(decoder) = self.decoder.as_mut() else {
                return Ok(None);
            };
            match self.recv.read_chunk(READ_CHUNK).await {
                Ok(Some(chunk)) => {
                    decoder.set_limits(self.encoding.limits());
                    let frames = decoder.push(&chunk);
                    self.accept_decoded(frames)?;
                }
                Ok(None) => return self.finish_receive(),
                Err(error) => return self.receive_failure(&error),
            }
        }
    }

    fn accept_decoded(
        &mut self,
        frames: Result<Vec<String>, core_proto::codec::FrameError>,
    ) -> Result<(), CarrierError> {
        match frames {
            Ok(frames) => self.pending.extend(frames.into_iter().map(Frame::from)),
            Err(error) => {
                self.decoder = None;
                let _ = self.recv.stop(VarInt::from_u32(0));
                return Err(CarrierError::Frame(error.to_string()));
            }
        }
        Ok(())
    }

    fn finish_receive(&mut self) -> Result<Option<Frame>, CarrierError> {
        self.state.record_if_closed();
        self.state.ensure_open()?;
        self.decoder
            .take()
            .expect("active decoder")
            .finish()
            .map(|()| None)
            .map_err(|error| CarrierError::Frame(error.to_string()))
    }

    fn receive_failure(
        &mut self,
        error: &impl std::fmt::Display,
    ) -> Result<Option<Frame>, CarrierError> {
        self.decoder = None;
        self.state.record_if_closed();
        match self.state.closure() {
            Some(closure) => Err(CarrierError::Closed(closure)),
            None => Err(CarrierError::Frame(error.to_string())),
        }
    }
}

#[async_trait]
impl FrameSource for StreamSource {
    async fn receive(&mut self) -> Result<Option<Frame>, CarrierError> {
        StreamSource::receive(self).await
    }

    async fn recv(&mut self) -> Option<Frame> {
        self.receive().await.ok().flatten()
    }
}

/// Opens the dialler's lanes on a fresh connection: the control stream, then the push stream with
/// its send half finished at once (that FIN is what lets the node accept both).
pub(crate) async fn open_lanes(
    connection: Connection,
    expected: NodeId,
) -> Result<crate::SplitDial, CarrierError> {
    let remote = node_id(connection.remote_id());
    if remote != expected {
        connection.close(VarInt::from_u32(0), b"closed");
        return Err(CarrierError::Unreachable(format!(
            "dialled {expected}, reached {remote}"
        )));
    }
    let alpn = connection.alpn().to_vec();
    let state = State::new(connection);
    let (control_send, control_recv) = state
        .connection
        .open_bi()
        .await
        .map_err(|error| state.opening_error(&error))?;
    let (mut push_send, push_recv) = state
        .connection
        .open_bi()
        .await
        .map_err(|error| state.opening_error(&error))?;
    push_send.finish().map_err(|_| CarrierError::Finished)?;

    // A dialler always reassembles parts and may always send them (it advertises `frame_part`).
    let encoding = Encoding::new(true);
    let control = crate::ReceiveLane(StreamSource::new(control_recv, &state, &encoding));
    let push = crate::ReceiveLane(StreamSource::new(push_recv, &state, &encoding));
    let link = Arc::new(DialEnd {
        control: StreamSink::new(control_send, &state, &encoding, true),
        state,
        remote: VerifiedPeer::Node(remote),
        alpn,
        encoding,
        _push_send: push_send,
    });
    Ok(crate::SplitDial {
        link,
        control,
        push,
    })
}

pub(crate) async fn dial_lanes(
    connection: Connection,
    expected: NodeId,
) -> Result<DialedLink, CarrierError> {
    let crate::SplitDial {
        link,
        control,
        push,
    } = open_lanes(connection, expected).await?;
    let (tx, rx) = mpsc::unbounded_channel();
    for (lane, mut source) in [(Lane::Control, control), (Lane::Push, push)] {
        let tx = tx.clone();
        core_carrier::runtime::spawn(async move {
            while let Ok(Some(frame)) = source.receive().await {
                if tx.send((lane, frame)).is_err() {
                    break;
                }
            }
        });
    }
    Ok(DialedLink {
        link,
        inbound: Box::new(Inbound(rx)),
    })
}

struct Inbound(mpsc::UnboundedReceiver<(Lane, Frame)>);

#[async_trait]
impl InboundSource for Inbound {
    async fn recv(&mut self) -> Option<(Lane, Frame)> {
        self.0.recv().await
    }
}

/// The dialling end.
struct DialEnd {
    state: Arc<State>,
    remote: VerifiedPeer,
    alpn: Vec<u8>,
    control: StreamSink,
    encoding: Encoding,
    // Held so the finished push stream is not reset by a drop before the node accepts it.
    _push_send: SendStream,
}

impl Drop for DialEnd {
    fn drop(&mut self) {
        // A link nobody holds any more is a detach.
        self.state.close(AppClose::closed());
    }
}

#[async_trait]
impl LinkControl for DialEnd {
    fn remote(&self) -> VerifiedPeer {
        self.remote
    }

    fn alpn(&self) -> &[u8] {
        &self.alpn
    }

    fn close(&self, close: AppClose) {
        self.state.close(close);
    }

    fn closure(&self) -> Option<LinkClosure> {
        self.state.record_if_closed();
        self.state.closure()
    }

    async fn closed(&self) -> LinkClosure {
        self.state.closed().await
    }
}

#[async_trait]
impl Link for DialEnd {
    async fn send_control(&self, frame: Frame) -> Result<(), CarrierError> {
        self.control.write(&frame).await
    }

    async fn open_call(&self, request: Frame) -> Result<CallLane, CarrierError> {
        self.state.ensure_open()?;
        let (send, recv) = self
            .state
            .connection
            .open_bi()
            .await
            .map_err(|error| self.state.opening_error(&error))?;
        let sink = StreamSink::new(send, &self.state, &self.encoding, false);
        sink.write(&request).await?;
        Ok(CallLane {
            sink: Box::new(sink),
            source: Box::new(StreamSource::new(recv, &self.state, &self.encoding)),
        })
    }
}

/// Serves one ALPN's connections from iroh's router through the node's [`Protocols`].
pub(crate) struct RouterAdapter {
    protocols: Arc<Protocols>,
}

impl RouterAdapter {
    pub(crate) fn new(protocols: Arc<Protocols>) -> Self {
        Self { protocols }
    }
}

impl fmt::Debug for RouterAdapter {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter
            .debug_struct("RouterAdapter")
            .field("protocols", &self.protocols)
            .finish()
    }
}

impl ProtocolHandler for RouterAdapter {
    async fn accept(&self, connection: Connection) -> Result<(), AcceptError> {
        let remote = VerifiedPeer::Node(node_id(connection.remote_id()));
        let alpn = connection.alpn().to_vec();
        if self.protocols.is_stream(&alpn) {
            // A byte-stream protocol: the dialler's first stream is the whole link.
            let Ok(Ok((send, recv))) =
                core_carrier::runtime::timeout(LANE_SETUP, connection.accept_bi()).await
            else {
                return Ok(());
            };
            let link = StreamLink {
                control: Arc::new(StreamEnd {
                    state: State::new(connection),
                    remote,
                    alpn,
                }),
                stream: Box::new(tokio::io::join(recv, send)),
            };
            self.protocols.serve_stream(link).await;
            return Ok(());
        }
        let lanes = core_carrier::runtime::timeout(LANE_SETUP, async {
            let control = connection.accept_bi().await?;
            let push = connection.accept_bi().await?;
            Ok::<_, ConnectionError>((control, push))
        })
        .await;
        let Ok(Ok(((control_send, control_recv), (push_send, mut push_recv)))) = lanes else {
            // No session lanes: the dialler is gone or never opened them.
            return Ok(());
        };
        // The push lane's receive half carries only the dialler's FIN; read at most one byte.
        core_carrier::runtime::spawn(async move {
            let mut byte = [0_u8; 1];
            let _ = push_recv.read(&mut byte).await;
        });
        let state = State::new(connection);
        let encoding = Encoding::new(false);
        let link = Arc::new(ServeEnd {
            control: StreamSink::new(control_send, &state, &encoding, true),
            push: StreamSink::new(push_send, &state, &encoding, false),
            state: Arc::clone(&state),
            remote,
            alpn,
            encoding: encoding.clone(),
        });
        let accepted = AcceptedLink {
            link,
            control: Box::new(StreamSource::new(control_recv, &state, &encoding)),
            calls: Box::new(Calls { state, encoding }),
        };
        self.protocols.serve(accepted).await;
        Ok(())
    }
}

/// The call lanes a dialler opens: every stream after the control and push lanes.
struct Calls {
    state: Arc<State>,
    encoding: Encoding,
}

#[async_trait]
impl CallSource for Calls {
    async fn accept(&mut self) -> Option<CallLane> {
        let (send, recv) = self.state.connection.accept_bi().await.ok()?;
        Some(CallLane {
            sink: Box::new(StreamSink::new(send, &self.state, &self.encoding, false)),
            source: Box::new(StreamSource::new(recv, &self.state, &self.encoding)),
        })
    }
}

/// The serving (node) end.
struct ServeEnd {
    state: Arc<State>,
    remote: VerifiedPeer,
    alpn: Vec<u8>,
    control: StreamSink,
    push: StreamSink,
    encoding: Encoding,
}

#[async_trait]
impl LinkControl for ServeEnd {
    fn remote_addr(&self) -> Option<NodeAddr> {
        self.state.remote_addr()
    }

    fn remote(&self) -> VerifiedPeer {
        self.remote
    }

    fn alpn(&self) -> &[u8] {
        &self.alpn
    }

    fn close(&self, close: AppClose) {
        self.state.close(close);
    }

    fn closure(&self) -> Option<LinkClosure> {
        self.state.record_if_closed();
        self.state.closure()
    }

    async fn closed(&self) -> LinkClosure {
        self.state.closed().await
    }
}

#[async_trait]
impl PeerLink for ServeEnd {
    async fn send_control(&self, frame: Frame) -> Result<(), CarrierError> {
        self.control.write(&frame).await
    }

    async fn push(&self, frame: Frame) -> Result<(), CarrierError> {
        self.push.write(&frame).await
    }

    fn on_peer_capabilities(&self, capabilities: &[String]) {
        let frame_part = capabilities
            .iter()
            .any(|capability| capability == FRAME_PART);
        self.encoding
            .peer_frame_part
            .store(frame_part, Ordering::Release);
    }
}

/// Opens a byte-stream link on a fresh connection: its first bidirectional stream.
pub(crate) async fn dial_stream(
    connection: Connection,
    expected: NodeId,
) -> Result<StreamLink, CarrierError> {
    let remote = node_id(connection.remote_id());
    if remote != expected {
        connection.close(VarInt::from_u32(0), b"closed");
        return Err(CarrierError::Unreachable(format!(
            "dialled {expected}, reached {remote}"
        )));
    }
    let alpn = connection.alpn().to_vec();
    let state = State::new(connection);
    let (send, recv) = state
        .connection
        .open_bi()
        .await
        .map_err(|error| state.opening_error(&error))?;
    Ok(StreamLink {
        control: Arc::new(StreamEnd {
            state,
            remote: VerifiedPeer::Node(remote),
            alpn,
        }),
        stream: Box::new(tokio::io::join(recv, send)),
    })
}

/// Either end of a byte-stream link. Dropping it is a detach (`0 closed`).
struct StreamEnd {
    state: Arc<State>,
    remote: VerifiedPeer,
    alpn: Vec<u8>,
}

impl Drop for StreamEnd {
    fn drop(&mut self) {
        self.state.close(AppClose::closed());
    }
}

#[async_trait]
impl LinkControl for StreamEnd {
    fn remote_addr(&self) -> Option<NodeAddr> {
        self.state.remote_addr()
    }

    fn remote(&self) -> VerifiedPeer {
        self.remote
    }

    fn alpn(&self) -> &[u8] {
        &self.alpn
    }

    fn close(&self, close: AppClose) {
        self.state.close(close);
    }

    fn closure(&self) -> Option<LinkClosure> {
        self.state.record_if_closed();
        self.state.closure()
    }

    async fn closed(&self) -> LinkClosure {
        self.state.closed().await
    }
}

#[cfg(test)]
mod closure_tests {
    use iroh::endpoint::{ApplicationClose, ConnectionError, VarInt};

    use super::*;

    fn app_closed(code: u32, reason: &'static [u8]) -> ConnectionError {
        ConnectionError::ApplicationClosed(ApplicationClose {
            error_code: VarInt::from_u32(code),
            reason: reason.into(),
        })
    }

    #[test]
    fn empty_code_zero_close_maps_to_lost() {
        assert_eq!(closure_of(&app_closed(0, b"")), Some(LinkClosure::Lost));
    }

    #[test]
    fn orderly_closed_reason_is_preserved() {
        assert_eq!(
            closure_of(&app_closed(0, b"closed")),
            Some(LinkClosure::App(AppClose::closed()))
        );
    }

    #[test]
    fn nonzero_app_close_is_preserved_even_with_empty_reason() {
        assert_eq!(
            closure_of(&app_closed(4403, b"peer_revoked")),
            Some(LinkClosure::App(AppClose::new(4403, "peer_revoked")))
        );
        assert_eq!(
            closure_of(&app_closed(4403, b"")),
            Some(LinkClosure::App(AppClose::new(4403, "")))
        );
    }

    #[test]
    fn transport_timeout_and_local_close_map_as_expected() {
        assert_eq!(
            closure_of(&ConnectionError::TimedOut),
            Some(LinkClosure::Lost)
        );
        assert_eq!(closure_of(&ConnectionError::LocallyClosed), None);
    }
}

#[cfg(all(test, not(target_family = "wasm")))]
mod receive_tests {
    use super::*;
    use iroh::{Endpoint, RelayMode, endpoint::presets};

    #[tokio::test]
    async fn split_lanes_preserve_decode_and_receive_failures() {
        let alpn = b"split-receive-test";
        let server = Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Disabled)
            .alpns(vec![alpn.to_vec()])
            .bind()
            .await
            .unwrap();
        let client = Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Disabled)
            .bind()
            .await
            .unwrap();
        let addr = server.addr();
        let (dial, accepted) = tokio::join!(client.connect(addr, alpn), async {
            server.accept().await.unwrap().await.unwrap()
        });
        let dial = open_lanes(dial.unwrap(), crate::node_id(server.id()))
            .await
            .unwrap();
        let mut control = dial.control;
        let mut push = dial.push;
        dial.link.send_control(Frame::new("request")).await.unwrap();
        let (mut control_send, _control_recv) = accepted.accept_bi().await.unwrap();
        let (mut push_send, _push_recv) = accepted.accept_bi().await.unwrap();
        // Push is deliberately unread while control receives a valid frame and then a bad one.
        push_send.write_all(&[0, 0, 0, 1, b'p']).await.unwrap();
        control_send.write_all(&[0, 0, 0, 1, b'c']).await.unwrap();
        assert_eq!(control.receive().await.unwrap().unwrap().as_str(), "c");
        control_send.write_all(&[0, 0, 0, 1, 0xff]).await.unwrap();
        assert!(
            matches!(control.receive().await, Err(CarrierError::Frame(reason)) if reason.contains("UTF-8"))
        );
        assert_eq!(push.receive().await.unwrap().unwrap().as_str(), "p");
        push_send.reset(VarInt::from_u32(9)).unwrap();
        assert!(matches!(push.receive().await, Err(CarrierError::Frame(_))));
    }
}

#[cfg(all(test, not(target_family = "wasm")))]
mod send_tests {
    use super::*;
    use core_proto::codec::MAX_FRAME_BYTES;
    use iroh::{
        Endpoint, RelayMode,
        endpoint::{QuicTransportConfig, presets},
    };
    use std::{future::poll_fn, task::Poll};

    async fn bounded<T>(future: impl Future<Output = T>) -> T {
        tokio::time::timeout(Duration::from_secs(10), future)
            .await
            .expect("loopback operation timed out")
    }

    async fn pending(future: impl Future) {
        let mut future = std::pin::pin!(future);
        poll_fn(|cx| {
            assert!(future.as_mut().poll(cx).is_pending(), "write did not block");
            Poll::Ready(())
        })
        .await;
    }

    async fn lane(
        window: usize,
        parts: bool,
        control: bool,
    ) -> (StreamSink, Connection, Endpoint, Endpoint) {
        let alpn = b"cancel-frame-test";
        let transport = QuicTransportConfig::builder()
            .stream_receive_window(VarInt::from_u32(window.try_into().unwrap()))
            .build();
        let server = Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Disabled)
            .transport_config(transport)
            .alpns(vec![alpn.to_vec()])
            .bind()
            .await
            .unwrap();
        let client = Endpoint::builder(presets::Minimal)
            .relay_mode(RelayMode::Disabled)
            .bind()
            .await
            .unwrap();
        let (dial, peer) = bounded(async {
            tokio::join!(client.connect(server.addr(), alpn), async {
                server.accept().await.unwrap().await.unwrap()
            })
        })
        .await;
        let dial = dial.unwrap();
        let (send, _) = dial.open_bi().await.unwrap();
        let sink = StreamSink::new(send, &State::new(dial), &Encoding::new(parts), control);
        (sink, peer, server, client)
    }

    #[tokio::test]
    async fn small_multipart_fits_before_auth_and_after_revocation() {
        bounded(Box::pin(async {
            let (sink, peer, _server, _client) = lane(MAX_FRAME_BYTES, true, false).await;
            let limits = Limits::new(4, MAX_FRAME_BYTES).unwrap();
            let parts = encode_frame_parts("small multipart", limits).unwrap();
            let mut wire = sink.send.lock().await;
            wire.write_all(&parts.concat()).await.unwrap();
            let (_, recv) = peer.accept_bi().await.unwrap();
            let encoding = Encoding::new(false);
            let mut source = StreamSource::new(recv, &State::new(peer), &encoding);
            assert_eq!(
                source.receive().await.unwrap().unwrap().as_str(),
                "small multipart"
            );
            encoding.peer_frame_part.store(true, Ordering::Release);
            wire.write_all(&parts.concat()).await.unwrap();
            assert_eq!(
                source.receive().await.unwrap().unwrap().as_str(),
                "small multipart"
            );
            encoding.peer_frame_part.store(false, Ordering::Release);
            wire.write_all(&parts.concat()).await.unwrap();
            assert_eq!(
                source.receive().await.unwrap().unwrap().as_str(),
                "small multipart"
            );
        }))
        .await;
    }

    #[tokio::test]
    async fn peer_stop_does_not_close_the_link() {
        let (sink, peer, _server, _client) = lane(1024, false, true).await;
        let ((), error) = bounded(async {
            tokio::join!(
                async {
                    let (_, mut recv) = peer.accept_bi().await.unwrap();
                    recv.stop(VarInt::from_u32(9)).unwrap();
                },
                sink.send(Frame::new("x".repeat(2048)))
            )
        })
        .await;
        assert_eq!(
            error.unwrap_err().to_string(),
            "peer stopped reading the lane"
        );
        assert!(matches!(
            sink.send(Frame::new("again")).await,
            Err(CarrierError::LaneStopped)
        ));
        assert_eq!(sink.state.closure(), None);
        let (other, _) = sink.state.connection.open_bi().await.unwrap();
        StreamSink::new(other, &sink.state, &sink.encoding, false)
            .send(Frame::new("still open"))
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn cancel_while_waiting_for_lock() {
        let (sink, peer, _server, _client) = lane(1024, false, false).await;
        let lock = sink.send.lock().await;
        pending(sink.send(Frame::new("discard"))).await;
        drop(lock);
        sink.send(Frame::new("next")).await.unwrap();
        let (_, mut recv) = bounded(peer.accept_bi()).await.unwrap();
        let mut wire = [0; 8];
        bounded(recv.read_exact(&mut wire)).await.unwrap();
        assert_eq!(&wire, b"\0\0\0\x04next");
    }

    async fn cancel_blocked(sink: &StreamSink, peer: &Connection, frame: Frame) -> RecvStream {
        let mut send = std::pin::pin!(sink.send(frame));
        pending(send.as_mut()).await;
        // Acceptance requires the peer to have received stream data. It does not replenish credit.
        let (_, recv) = bounded(peer.accept_bi()).await.unwrap();
        pending(send.as_mut()).await;
        recv
    }

    async fn check_reset(mut recv: RecvStream) {
        let result = bounded(recv.read_to_end(2 * MAX_FRAME_BYTES)).await;
        assert!(
            matches!(
                result,
                Err(iroh::endpoint::ReadToEndError::Read(
                    iroh::endpoint::ReadError::Reset(_)
                ))
            ),
            "expected reset, got {result:?}"
        );
    }

    #[tokio::test]
    async fn cancel_partial_then_send() {
        let (sink, peer, _server, _client) = lane(1024, false, false).await;
        let recv = cancel_blocked(&sink, &peer, Frame::new("x".repeat(2048))).await;
        assert!(matches!(
            bounded(sink.send(Frame::new("next"))).await,
            Err(CarrierError::Finished)
        ));
        check_reset(recv).await;
    }

    #[tokio::test]
    async fn cancel_between_parts() {
        let text = "x".repeat(MAX_FRAME_BYTES + 32);
        let parts = encode_frame_parts(&text, Limits::DEFAULT).unwrap();
        let (sink, peer, _server, _client) = lane(parts[0].len(), true, false).await;
        let recv = cancel_blocked(&sink, &peer, Frame::new(text)).await;
        assert!(matches!(
            bounded(sink.send(Frame::new("next"))).await,
            Err(CarrierError::Finished)
        ));
        check_reset(recv).await;
    }

    #[tokio::test]
    async fn cancel_then_finish() {
        let (sink, peer, _server, _client) = lane(1024, false, false).await;
        let recv = cancel_blocked(&sink, &peer, Frame::new("x".repeat(2048))).await;
        assert!(matches!(sink.finish().await, Err(CarrierError::Finished)));
        check_reset(recv).await;
    }

    #[tokio::test]
    async fn cancel_control_closes_as_lost() {
        let (sink, peer, _server, _client) = lane(1024, false, true).await;
        let _recv = cancel_blocked(&sink, &peer, Frame::new("x".repeat(2048))).await;
        assert_eq!(bounded(sink.state.closed()).await, LinkClosure::Lost);
        assert_eq!(
            closure_of(&bounded(peer.closed()).await),
            Some(LinkClosure::Lost)
        );
        assert!(matches!(
            sink.send(Frame::new("next")).await,
            Err(CarrierError::Closed(LinkClosure::Lost))
        ));
        assert!(matches!(
            sink.finish().await,
            Err(CarrierError::Closed(LinkClosure::Lost))
        ));
    }

    #[tokio::test]
    async fn cancel_control_keeps_a_received_peer_close() {
        let (sink, peer, _server, _client) = lane(1024, false, true).await;
        let mut send = Box::pin(sink.send(Frame::new("x".repeat(2048))));
        pending(send.as_mut()).await;
        let (_, _recv) = bounded(peer.accept_bi()).await.unwrap();
        pending(send.as_mut()).await;
        peer.close(VarInt::from_u32(7), b"going away");
        // The close has arrived, but neither the writer nor the watcher has recorded it.
        bounded(sink.state.connection.closed()).await;
        sink.state.closure.send_replace(None);
        drop(send);
        assert_eq!(
            sink.state.closure(),
            Some(LinkClosure::App(AppClose::new(7, "going away")))
        );
    }

    #[tokio::test]
    async fn peer_lost_while_write_blocked() {
        let (sink, peer, _server, _client) = lane(1024, false, false).await;
        let mut send = std::pin::pin!(sink.send(Frame::new("x".repeat(2048))));
        pending(send.as_mut()).await;
        let (_, _recv) = bounded(peer.accept_bi()).await.unwrap();
        pending(send.as_mut()).await;
        peer.close(VarInt::from_u32(0), b"");
        assert!(matches!(
            bounded(send).await,
            Err(CarrierError::Closed(LinkClosure::Lost))
        ));
    }
}
