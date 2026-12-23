use crate::negotiation::auth_allows_frame_parts;
use async_channel::{Receiver, Sender};
use core_carrier::{
    AppClose, Carrier, Frame, Link, NodeAddr, Protocols, StreamHandler, StreamLink,
};
use core_carrier_iroh::{IrohConfig, IrohNode, ReceiveLane, node_id_of_secret};
use core_proto::{
    NodeId,
    alpn::Alpn,
    codec::{FrameDecoder, Limits, encode_frame},
};
use n0_future::{StreamExt, task::AbortOnDropHandle};
use std::{
    cell::{Cell, RefCell},
    rc::Rc,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};
use tokio::io::{AsyncReadExt, AsyncWriteExt, WriteHalf};
use wasm_bindgen::{JsError, JsValue, prelude::wasm_bindgen};
use wasm_streams::ReadableStream;

use crate::budget::{Credit, Lane, MIB, Process};

type Event = Result<String, String>;
type EventReceiver = Receiver<(Event, Credit)>;
struct Queue {
    lane: Rc<Lane>,
    rx: EventReceiver,
}
impl Drop for Queue {
    fn drop(&mut self) {
        self.lane.close();
        self.rx.close();
        while self.rx.try_recv().is_ok() {}
    }
}
thread_local! { static PROCESS: Rc<Process> = Rc::new(Process::default()); }
fn queue(control: bool, limit: usize) -> (Sender<(Event, Credit)>, Queue) {
    let (tx, rx) = async_channel::bounded(128);
    let lane = PROCESS.with(|process| Lane::new(Rc::clone(process), control, limit));
    (tx, Queue { lane, rx })
}
async fn enqueue(tx: &Sender<(Event, Credit)>, lane: &Rc<Lane>, event: Event) -> bool {
    let bytes = match &event {
        Ok(s) | Err(s) => s.capacity(),
    };
    let Some(credit) = lane.reserve(bytes).await else {
        return false;
    };
    tx.send((event, credit)).await.is_ok()
}

const JOIN_ALPN: &[u8] = b"meridian/join/1";

#[wasm_bindgen(start)]
fn start() {
    console_error_panic_hook::set_once();
}

fn key(bytes: &[u8]) -> Result<[u8; 32], JsError> {
    bytes
        .try_into()
        .map_err(|_| JsError::new("identity secret key must be 32 bytes"))
}

#[wasm_bindgen(js_name = identityNodeId)]
pub fn identity_node_id(bytes: &[u8]) -> Result<String, JsError> {
    Ok(node_id_of_secret(&key(bytes)?).to_string())
}

async fn bind(secret_key: [u8; 32], protocols: Protocols) -> Result<IrohNode, JsError> {
    let mut config = IrohConfig::loopback(secret_key);
    config.bind = std::net::SocketAddr::from(([0, 0, 0, 0], 0));
    IrohNode::bind(config, protocols)
        .await
        .map_err(|e| js_error("binding browser endpoint", e))
}

/// Clones of an Iroh endpoint share its shutdown. Only the original session may close it.
/// A reservation covers the entire dial, including the gap before JavaScript receives the child.
#[derive(Default)]
struct EndpointUse {
    slot: Rc<RefCell<Option<Sender<()>>>>,
    cancelled: Option<Receiver<()>>,
    closed: Cell<bool>,
}

impl EndpointUse {
    fn is_primary(&self) -> bool {
        self.cancelled.is_none()
    }

    fn active(&self) -> bool {
        !self.closed.get()
            && self
                .cancelled
                .as_ref()
                .is_none_or(|signal| !signal.is_closed())
    }

    fn borrow(&self) -> Option<(Self, Receiver<()>)> {
        let can_lend = self.is_primary() && self.active();
        if !can_lend || self.slot.borrow().is_some() {
            return None;
        }
        let (cancel, signal) = async_channel::bounded(1);
        *self.slot.borrow_mut() = Some(cancel);
        let child = Self {
            slot: Rc::clone(&self.slot),
            cancelled: Some(signal.clone()),
            closed: Cell::new(false),
        };
        Some((child, signal))
    }

    fn cancel_child(&self) {
        if self.is_primary()
            && let Some(cancel) = self.slot.borrow().as_ref()
        {
            cancel.close();
        }
    }

    fn release(&self) {
        if self.closed.replace(true) {
            return;
        }
        if self.is_primary() {
            self.cancel_child();
        } else {
            *self.slot.borrow_mut() = None;
        }
    }
}

impl Drop for EndpointUse {
    fn drop(&mut self) {
        self.release();
    }
}

fn read_only_command(payload: &str) -> bool {
    let Ok(frame) = serde_json::from_str::<serde_json::Value>(payload) else {
        return false;
    };
    match frame["type"].as_str() {
        Some("auth") => {
            (frame.get("token").is_none() || frame["token"] == "")
                && frame["peer_name"].is_null()
                && (frame["capabilities"].is_null()
                    || frame["capabilities"]
                        .as_array()
                        .is_some_and(|caps| caps.iter().all(|cap| cap == "frame_part")))
        }
        Some("admin_rpc") => matches!(
            frame["method"].as_str(),
            Some("node.placement.get" | "feed.subscribe")
        ),
        _ => false,
    }
}

fn take_events(
    receiver: &mut Option<EventReceiver>,
    owner: &Queue,
    channel: &str,
) -> Result<web_sys::ReadableStream, JsError> {
    let receiver = receiver
        .take()
        .ok_or_else(|| JsError::new(&format!("{channel} events already taken")))?;
    let cancel = Queue {
        lane: Rc::clone(&owner.lane),
        rx: owner.rx.clone(),
    };
    let stream = receiver.map(move |(event, credit)| {
        let _keep_cancel_guard = &cancel;
        let value = match event {
            Ok(frame) => Ok(JsValue::from_str(&frame)),
            Err(error) => Err(JsValue::from_str(&error)),
        };
        drop(credit);
        value
    });
    Ok(ReadableStream::from_stream(stream).into_raw())
}

pub(crate) fn js_error(context: &str, error: impl std::fmt::Display) -> JsError {
    JsError::new(&format!("{context}: {error}"))
}

fn target(text: &str) -> Result<NodeId, JsError> {
    let text = text.trim();
    let text = text.strip_prefix("iroh://").unwrap_or(text);
    text.split_once('@')
        .map_or(text, |(id, _)| id)
        .parse()
        .map_err(|e| js_error("invalid Iroh endpoint id", e))
}

#[wasm_bindgen]
pub struct IrohAppServerSession {
    lease: EndpointUse,
    node: Arc<IrohNode>,
    host: NodeId,
    link: Arc<dyn Link>,
    parts: Arc<AtomicBool>,
    control: Option<EventReceiver>,
    push: Option<EventReceiver>,
    reader: RefCell<Vec<AbortOnDropHandle<()>>>,
    queues: RefCell<Vec<Queue>>,
}

// A full queue suspends only its own reader; no frame is dropped to make room.
fn pump(
    mut lane: ReceiveLane,
    advertised: Option<Arc<AtomicBool>>,
) -> (Queue, AbortOnDropHandle<()>) {
    let is_control = advertised.is_some();
    let (tx, queue) = queue(is_control, if is_control { MIB } else { 2 * MIB });
    let credit = Rc::clone(&queue.lane);
    let task = n0_future::task::spawn(async move {
        while credit.ready().await {
            match lane.receive().await {
                Ok(Some(frame)) => {
                    let frame = frame.into_string();
                    if let Some((flag, allowed)) =
                        advertised.as_ref().zip(auth_allows_frame_parts(&frame))
                    {
                        flag.store(allowed, Ordering::Release);
                    }
                    if !enqueue(&tx, &credit, Ok(frame)).await {
                        return;
                    }
                }
                Ok(None) => return,
                Err(error) => {
                    let _ = enqueue(&tx, &credit, Err(error.to_string())).await;
                    return;
                }
            }
        }
    });
    (queue, AbortOnDropHandle::new(task))
}

impl IrohAppServerSession {
    async fn dial(
        node: Arc<IrohNode>,
        addr: NodeAddr,
        lease: EndpointUse,
    ) -> Result<Self, JsError> {
        let dial = node
            .carrier()
            .dial_split(&addr, Alpn::AppServer.as_bytes())
            .await
            .map_err(|e| js_error("connecting to Iroh App Server", e))?;
        let parts = Arc::new(AtomicBool::new(false));
        let (control, control_reader) = pump(dial.control, Some(Arc::clone(&parts)));
        let (push, push_reader) = pump(dial.push, None);
        Ok(Self {
            lease,
            node,
            host: addr.id,
            link: dial.link,
            parts,
            control: Some(control.rx.clone()),
            push: Some(push.rx.clone()),
            queues: RefCell::new(vec![control, push]),
            reader: RefCell::new(vec![control_reader, push_reader]),
        })
    }
}

impl IrohAppServerSession {
    fn can_send_command(&self, payload: &str) -> bool {
        if !self.lease.active() {
            return false;
        }
        self.lease.is_primary() || read_only_command(payload)
    }
}

#[wasm_bindgen]
impl IrohAppServerSession {
    pub async fn connect(
        ticket_or_url: &str,
        secret_key: Option<Vec<u8>>,
    ) -> Result<IrohAppServerSession, JsError> {
        let host = target(ticket_or_url)?;
        let secret = match secret_key {
            Some(bytes) => key(&bytes)?,
            None => IrohConfig::random_secret_key(),
        };
        Self::dial(
            Arc::new(bind(secret, Protocols::none()).await?),
            NodeAddr::new(host),
            EndpointUse::default(),
        )
        .await
    }

    #[cfg(feature = "loopback-proof")]
    pub async fn connect_loopback(id: &str, port: u16) -> Result<IrohAppServerSession, JsError> {
        let relay = format!("http://127.0.0.1:{port}");
        let mut config = IrohConfig::loopback([42; 32]);
        config.relays = vec![relay.clone()];
        let node = IrohNode::bind(config, Protocols::none())
            .await
            .map_err(|e| js_error("binding loopback browser", e))?;
        let mut addr = NodeAddr::new(target(id)?);
        addr.relay = Some(relay);
        Self::dial(Arc::new(node), addr, EndpointUse::default()).await
    }

    #[cfg(feature = "loopback-proof")]
    pub async fn proof_call(&self, request: &str) -> Result<String, JsError> {
        let mut call = self
            .link
            .open_call(Frame::new(request))
            .await
            .map_err(|e| js_error("opening call", e))?;
        call.sink
            .finish()
            .await
            .map_err(|e| js_error("finishing call", e))?;
        call.source
            .recv()
            .await
            .map(Frame::into_string)
            .ok_or_else(|| JsError::new("no call response"))
    }

    #[cfg(feature = "loopback-proof")]
    pub fn proof_push_bytes(&self) -> usize {
        self.queues.borrow().get(1).map_or(0, |q| q.lane.bytes())
    }

    pub fn open_sibling(&self, text: &str) -> Result<js_sys::Promise, JsError> {
        let remote = target(text)?;
        let canonical = remote.to_string() == text;
        let distinct_peer = remote != self.host && remote != self.node.id();
        let valid_target = canonical && distinct_peer;
        if !valid_target || self.link.closure().is_some() {
            return Err(JsError::new("invalid sibling endpoint"));
        }
        let (lease, cancelled) = self
            .lease
            .borrow()
            .ok_or_else(|| JsError::new("endpoint unavailable"))?;
        let node = Arc::clone(&self.node);
        let parent = Arc::clone(&self.link);
        Ok(wasm_bindgen_futures::future_to_promise(async move {
            let interrupted = async {
                let _ = cancelled.recv().await;
                Err(JsError::new("sibling dial cancelled"))
            };
            let child =
                n0_future::future::or(interrupted, Self::dial(node, NodeAddr::new(remote), lease))
                    .await?;
            if !child.lease.active() || parent.closure().is_some() {
                child.close().await;
                return Err(JsError::new("primary session closed").into());
            }
            Ok(child.into())
        }))
    }

    pub fn cancel_sibling(&self) {
        self.lease.cancel_child();
    }

    pub async fn send_control(&self, payload: &str) -> Result<(), JsError> {
        if !self.can_send_command(payload) {
            return Err(JsError::new("command unavailable on this session"));
        }
        if !self.parts.load(Ordering::Acquire) && payload.len() > Limits::PRE_AUTH.max_frame_bytes()
        {
            return Err(JsError::new(
                "frame too large before frame_part negotiation",
            ));
        }
        self.link
            .send_control(Frame::new(payload))
            .await
            .map_err(|e| js_error("writing control frame", e))
    }

    pub fn take_control_events(&mut self) -> Result<web_sys::ReadableStream, JsError> {
        take_events(
            &mut self.control,
            self.queues
                .borrow()
                .first()
                .ok_or_else(|| JsError::new("closed"))?,
            "control",
        )
    }
    pub fn take_stream_events(&mut self) -> Result<web_sys::ReadableStream, JsError> {
        take_events(
            &mut self.push,
            self.queues
                .borrow()
                .get(1)
                .ok_or_else(|| JsError::new("closed"))?,
            "stream",
        )
    }

    pub async fn open_canvas_relay(&self) -> Result<IrohCanvasRelayStream, JsError> {
        if !self.lease.is_primary() || !self.lease.active() {
            return Err(JsError::new("canvas relay requires the primary session"));
        }
        let link = self
            .node
            .carrier()
            .dial_stream(&NodeAddr::new(self.host), Alpn::CanvasRelay.as_bytes())
            .await
            .map_err(|e| js_error("connecting to canvas relay", e))?;
        Ok(IrohCanvasRelayStream {
            side: FramedSide::new(link, 8 * 1024 * 1024),
        })
    }

    pub async fn close(&self) {
        self.detach();
        if self.lease.is_primary() {
            self.node.shutdown().await;
        }
    }
}

impl IrohAppServerSession {
    fn detach(&self) {
        self.lease.release();
        self.reader.borrow_mut().clear();
        self.queues.borrow_mut().clear();
        self.link.close(AppClose::new(0, "browser client closed"));
    }
}

impl Drop for IrohAppServerSession {
    fn drop(&mut self) {
        let needs_shutdown = self.lease.is_primary() && self.lease.active();
        self.detach();
        if needs_shutdown {
            shutdown_on_drop(&self.node);
        }
    }
}

fn shutdown_on_drop(node: &Arc<IrohNode>) {
    let node = Arc::clone(node);
    wasm_bindgen_futures::spawn_local(async move {
        node.shutdown().await;
    });
}

struct FramedSide {
    control: Arc<dyn core_carrier::LinkControl>,
    send: tokio::sync::Mutex<WriteHalf<Box<dyn core_carrier::ByteStream>>>,
    events: Option<EventReceiver>,
    reader: Option<AbortOnDropHandle<()>>,
    limits: Limits,
    queue: Option<Queue>,
}

async fn read_side(
    mut recv: impl tokio::io::AsyncRead + Unpin,
    tx: Sender<(Event, Credit)>,
    credit: Rc<Lane>,
    limits: Limits,
) {
    let mut decoder = FrameDecoder::new(limits);
    let mut buffer = [0; 8192];
    while credit.ready().await {
        let frames = match recv.read(&mut buffer).await {
            Ok(0) => return report_side_error(&tx, &credit, decoder.finish()).await,
            Ok(n) => decoder.push(&buffer[..n]).map_err(|err| err.to_string()),
            Err(err) => Err(err.to_string()),
        };
        if !enqueue_side_frames(&tx, &credit, frames).await {
            return;
        }
    }
}

async fn report_side_error(
    tx: &Sender<(Event, Credit)>,
    credit: &Rc<Lane>,
    result: Result<(), core_proto::codec::FrameError>,
) {
    if let Err(error) = result {
        let _ = enqueue(tx, credit, Err(error.to_string())).await;
    }
}

async fn enqueue_side_frames(
    tx: &Sender<(Event, Credit)>,
    credit: &Rc<Lane>,
    frames: Result<Vec<String>, String>,
) -> bool {
    let frames = match frames {
        Ok(frames) => frames,
        Err(error) => {
            let _ = enqueue(tx, credit, Err(error)).await;
            return false;
        }
    };
    for frame in frames {
        if !enqueue(tx, credit, Ok(frame)).await {
            return false;
        }
    }
    true
}

impl FramedSide {
    fn new(link: StreamLink, max: usize) -> Self {
        let (recv, send) = tokio::io::split(link.stream);
        let limits = Limits::new(max, max).expect("valid protocol limit");
        let (tx, queue) = queue(false, 3 * MIB);
        let credit = Rc::clone(&queue.lane);
        let reader =
            AbortOnDropHandle::new(n0_future::task::spawn(read_side(recv, tx, credit, limits)));
        Self {
            control: link.control,
            send: tokio::sync::Mutex::new(send),
            events: Some(queue.rx.clone()),
            queue: Some(queue),
            reader: Some(reader),
            limits,
        }
    }

    async fn send(&self, payload: &str) -> Result<(), JsError> {
        let frame = encode_frame(payload, self.limits).map_err(|e| JsError::new(&e.to_string()))?;
        self.send
            .lock()
            .await
            .write_all(&frame)
            .await
            .map_err(|e| js_error("writing frame", e))
    }

    fn close(&mut self, reason: &str) {
        self.reader.take();
        self.queue.take();
        self.control.close(AppClose::new(0, reason));
    }

    fn take_events(&mut self, channel: &str) -> Result<web_sys::ReadableStream, JsError> {
        let queue = self.queue.as_ref().ok_or_else(|| JsError::new("closed"))?;
        take_events(&mut self.events, queue, channel)
    }
}

#[wasm_bindgen]
pub struct IrohCanvasRelayStream {
    side: FramedSide,
}

#[wasm_bindgen]
impl IrohCanvasRelayStream {
    pub async fn send(&self, payload: &str) -> Result<(), JsError> {
        self.side.send(payload).await
    }
    pub fn take_events(&mut self) -> Result<web_sys::ReadableStream, JsError> {
        self.side.take_events("canvas relay")
    }
    pub fn close(&mut self) {
        self.side.close("canvas relay closed");
    }
}

struct JoinHandler(Sender<StreamLink>);

#[async_trait::async_trait]
impl StreamHandler for JoinHandler {
    async fn serve(&self, link: StreamLink) {
        let control = Arc::clone(&link.control);
        if self.0.try_send(link).is_ok() {
            control.closed().await;
        }
    }
}

#[wasm_bindgen]
pub struct IrohJoinListener {
    node: Arc<IrohNode>,
    incoming: Receiver<StreamLink>,
}

#[wasm_bindgen]
impl IrohJoinListener {
    pub async fn bind(secret_key: Vec<u8>) -> Result<IrohJoinListener, JsError> {
        let mut config = IrohConfig::loopback(key(&secret_key)?);
        config.bind = std::net::SocketAddr::from(([0, 0, 0, 0], 0));
        Self::bind_config(config).await
    }

    #[cfg(feature = "loopback-proof")]
    pub async fn proof_bind(port: u16) -> Result<IrohJoinListener, JsError> {
        let mut config = IrohConfig::loopback([44; 32]);
        config.relays = vec![format!("http://127.0.0.1:{port}")];
        Self::bind_config(config).await
    }

    pub fn node_id(&self) -> String {
        self.node.id().to_string()
    }
    pub fn relay_url(&self) -> Option<String> {
        self.node.addr().relay
    }
    pub async fn accept(&self) -> Result<IrohJoinChannel, JsError> {
        let link = self
            .incoming
            .recv()
            .await
            .map_err(|_| JsError::new("join listener closed"))?;
        Ok(IrohJoinChannel {
            side: FramedSide::new(link, 4096),
        })
    }
    pub async fn close(&self) {
        self.stop_accepting();
        self.node.shutdown().await;
    }
}

#[wasm_bindgen]
pub struct IrohJoinChannel {
    side: FramedSide,
}

#[wasm_bindgen]
impl IrohJoinChannel {
    pub fn remote_node_id(&self) -> String {
        self.side
            .control
            .remote()
            .node_id()
            .map(ToString::to_string)
            .unwrap_or_default()
    }
    pub async fn send(&self, payload: &str) -> Result<(), JsError> {
        self.side.send(payload).await
    }
    pub fn take_events(&mut self) -> Result<web_sys::ReadableStream, JsError> {
        self.side.take_events("join")
    }
    pub fn close(&mut self) {
        self.side.close("join closed");
    }
}

impl IrohJoinListener {
    async fn bind_config(config: IrohConfig) -> Result<Self, JsError> {
        let (tx, incoming) = async_channel::bounded(1);
        let protocols = Protocols::builder()
            .accept_stream(JOIN_ALPN, JoinHandler(tx))
            .build();
        let node = IrohNode::bind(config, protocols)
            .await
            .map_err(|error| js_error("binding browser endpoint", error))?;
        if !node.wait_for_relay(std::time::Duration::from_secs(5)).await {
            node.shutdown().await;
            return Err(JsError::new("sign-in relay did not become reachable"));
        }
        Ok(Self {
            node: Arc::new(node),
            incoming,
        })
    }
    fn stop_accepting(&self) {
        self.incoming.close();
        while let Ok(link) = self.incoming.try_recv() {
            link.control.close(AppClose::new(0, "join closed"));
        }
    }
}

impl Drop for IrohJoinListener {
    fn drop(&mut self) {
        let needs_shutdown = !self.incoming.is_closed();
        self.stop_accepting();
        if needs_shutdown {
            shutdown_on_drop(&self.node);
        }
    }
}

impl Drop for IrohJoinChannel {
    fn drop(&mut self) {
        self.side.close("join closed");
    }
}

impl Drop for IrohCanvasRelayStream {
    fn drop(&mut self) {
        self.side.close("canvas relay closed");
    }
}
