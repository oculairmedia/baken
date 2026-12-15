use std::{
    cell::{Cell, RefCell},
    rc::Rc,
    str::FromStr,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

use async_channel::{Receiver, Sender};
use iroh::{
    Endpoint, EndpointId,
    endpoint::{Connection, RecvStream, SendStream},
};
use n0_future::{
    StreamExt,
    task::{self, AbortOnDropHandle},
};
use tokio::sync::Mutex;
use wasm_bindgen::{JsError, JsValue, prelude::wasm_bindgen};
use wasm_streams::ReadableStream;

use crate::frame::{FrameDecoder, encode_frame, encode_frame_parts};
use crate::negotiation::auth_allows_frame_parts;
use crate::relay::IrohCanvasRelayStream;

const APP_SERVER_ALPN: &[u8] = b"/letta/appserver/0";
const READ_CHUNK_BYTES: usize = 64 * 1024;
pub(crate) const EVENT_QUEUE_CAPACITY: usize = 128;

pub(crate) type FrameEvent = Result<String, String>;
pub(crate) type EventReceiver = Receiver<FrameEvent>;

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
        if !self.is_primary() || !self.active() || self.slot.borrow().is_some() {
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

#[wasm_bindgen]
pub struct IrohAppServerSession {
    lease: EndpointUse,
    endpoint: Endpoint,
    /// The host this session dialled: side protocols (the canvas relay) dial it again from
    /// [endpoint], so the host admits them for this session's authenticated identity.
    host: EndpointId,
    connection: Connection,
    control_send: Arc<Mutex<SendStream>>,
    /// Set by the control reader from the server's `auth_response`.
    frame_parts_allowed: Arc<AtomicBool>,
    control_events: Option<EventReceiver>,
    stream_events: Option<EventReceiver>,
    reader_tasks: RefCell<Vec<AbortOnDropHandle<()>>>,
}

#[wasm_bindgen]
impl IrohAppServerSession {
    /// Dials the App Server. `secret_key` is the page's persistent identity
    /// (letta-mobile-wisqe S1): with it the browser keeps one NodeId across
    /// reloads, so a host can pair it. `None` keeps the old ephemeral key.
    pub async fn connect(
        ticket_or_url: &str,
        secret_key: Option<Vec<u8>>,
    ) -> Result<IrohAppServerSession, JsError> {
        let endpoint_id = parse_endpoint_id(ticket_or_url)?;
        let mut builder =
            Endpoint::builder(iroh::endpoint::presets::N0).alpns(vec![APP_SERVER_ALPN.to_vec()]);
        if let Some(bytes) = secret_key {
            let key = crate::identity::parse_secret_key(&bytes)
                .map_err(|message| js_error("loading browser identity", message))?;
            builder = builder.secret_key(key);
        }
        let endpoint = builder
            .bind()
            .await
            .map_err(|error| js_error("binding browser Iroh endpoint", error))?;
        Self::dial(endpoint, endpoint_id, EndpointUse::default()).await
    }

    /// Lend this endpoint for one independent, credential-free read session. The target must
    /// be the exact public key selected by the caller, never a relay hint or a host URL.
    pub fn open_sibling(&self, target: &str) -> Result<js_sys::Promise, JsError> {
        let remote = parse_endpoint_id(target)?;
        if remote.to_string() != target
            || remote == self.host
            || remote == self.endpoint.id()
            || self.connection.close_reason().is_some()
        {
            return Err(JsError::new("invalid sibling endpoint"));
        }
        // Reserve synchronously, before the promise can be cancelled or a second dial attempted.
        let (lease, cancelled) = self
            .lease
            .borrow()
            .ok_or_else(|| JsError::new("endpoint unavailable"))?;
        let endpoint = self.endpoint.clone();
        let parent = self.connection.clone();
        Ok(wasm_bindgen_futures::future_to_promise(async move {
            let interrupted = async {
                let _ = cancelled.recv().await;
                Err(JsError::new("sibling dial cancelled"))
            };
            let child =
                n0_future::future::or(interrupted, Self::dial(endpoint, remote, lease)).await?;
            if !child.lease.active() || parent.close_reason().is_some() {
                child.close().await;
                return Err(JsError::new("primary session closed").into());
            }
            Ok(child.into())
        }))
    }

    /// Interrupt a pending borrow without closing the primary's control or event streams.
    pub fn cancel_sibling(&self) {
        self.lease.cancel_child();
    }
}

impl IrohAppServerSession {
    async fn dial(
        endpoint: Endpoint,
        endpoint_id: EndpointId,
        lease: EndpointUse,
    ) -> Result<Self, JsError> {
        let connection = endpoint
            .connect(endpoint_id, APP_SERVER_ALPN)
            .await
            .map_err(|error| js_error("connecting to Iroh App Server", error))?;

        let (control_send, control_recv) = connection
            .open_bi()
            .await
            .map_err(|error| js_error("opening control stream", error))?;
        let (mut stream_send, stream_recv) = connection
            .open_bi()
            .await
            .map_err(|error| js_error("opening event stream", error))?;
        stream_send
            .finish()
            .map_err(|error| js_error("finishing event stream send half", error))?;

        let (control_tx, control_rx) = async_channel::bounded(EVENT_QUEUE_CAPACITY);
        let (stream_tx, stream_rx) = async_channel::bounded(EVENT_QUEUE_CAPACITY);
        let frame_parts_allowed = Arc::new(AtomicBool::new(false));
        let reader_tasks = vec![
            spawn_reader(
                control_recv,
                control_tx,
                FrameDecoder::new(),
                Some(Arc::clone(&frame_parts_allowed)),
            ),
            spawn_reader(stream_recv, stream_tx, FrameDecoder::new(), None),
        ];

        Ok(Self {
            lease,
            endpoint,
            host: endpoint_id,
            connection,
            control_send: Arc::new(Mutex::new(control_send)),
            frame_parts_allowed,
            control_events: Some(control_rx),
            stream_events: Some(stream_rx),
            reader_tasks: RefCell::new(reader_tasks),
        })
    }
}

#[wasm_bindgen]
impl IrohAppServerSession {
    /// Writes [payload] as one control frame, or, once the server's `auth_response` advertised
    /// `frame_part` and the payload is over 1 MiB, as ordered parts, all under one lock so no other
    /// frame lands between them.
    pub async fn send_control(&self, payload: &str) -> Result<(), JsError> {
        if !self.lease.active() || (!self.lease.is_primary() && !read_only_command(payload)) {
            return Err(JsError::new("command unavailable on this session"));
        }
        let frames = if self.frame_parts_allowed.load(Ordering::Acquire) {
            encode_frame_parts(payload)
        } else {
            encode_frame(payload).map(|frame| vec![frame])
        }
        .map_err(|error| JsError::new(&error.to_string()))?;
        let mut send = self.control_send.lock().await;
        for frame in frames {
            send.write_all(&frame)
                .await
                .map_err(|error| js_error("writing control frame", error))?;
        }
        Ok(())
    }

    pub fn take_control_events(&mut self) -> Result<web_sys::ReadableStream, JsError> {
        take_events(&mut self.control_events, "control")
    }

    pub fn take_stream_events(&mut self) -> Result<web_sys::ReadableStream, JsError> {
        take_events(&mut self.stream_events, "stream")
    }

    /// letta-mobile-ckmub.17.9: one canvas relay stream to this session's host, dialled from the
    /// same endpoint on the relay's own ALPN (the host demultiplexes by ALPN).
    pub async fn open_canvas_relay(&self) -> Result<IrohCanvasRelayStream, JsError> {
        if !self.lease.is_primary() || !self.lease.active() {
            return Err(JsError::new("canvas relay requires the primary session"));
        }
        IrohCanvasRelayStream::open(&self.endpoint, self.host).await
    }

    /// Shared access lets close interrupt a pending send or dial without a JS mutable-borrow conflict.
    pub async fn close(&self) {
        self.lease.release();
        self.reader_tasks.borrow_mut().clear();
        self.connection.close(0u8.into(), b"browser client closed");
        if self.lease.is_primary() {
            self.endpoint.close().await;
        }
    }
}

fn parse_endpoint_id(ticket_or_url: &str) -> Result<EndpointId, JsError> {
    let body = ticket_or_url
        .trim()
        .strip_prefix("iroh://")
        .unwrap_or(ticket_or_url.trim());
    let endpoint_id = body.split_once('@').map_or(body, |(node, _)| node);
    EndpointId::from_str(endpoint_id)
        .map_err(|error| JsError::new(&format!("invalid Iroh endpoint id: {error}")))
}

/// [frame_parts_allowed] is given for the control stream only, where the `auth_response` arrives.
pub(crate) fn spawn_reader(
    recv: RecvStream,
    sender: Sender<FrameEvent>,
    decoder: FrameDecoder,
    frame_parts_allowed: Option<Arc<AtomicBool>>,
) -> AbortOnDropHandle<()> {
    AbortOnDropHandle::new(task::spawn(read_frames(
        recv,
        sender,
        decoder,
        frame_parts_allowed,
    )))
}

/// Records what a successful `auth_response` says about `frame_part`; other frames change nothing.
fn note_auth_response(frame_parts_allowed: &AtomicBool, frame: &str) {
    if let Some(allows) = auth_allows_frame_parts(frame) {
        frame_parts_allowed.store(allows, Ordering::Release);
    }
}

async fn read_frames(
    mut recv: RecvStream,
    sender: Sender<FrameEvent>,
    mut decoder: FrameDecoder,
    frame_parts_allowed: Option<Arc<AtomicBool>>,
) {
    let result = async {
        while let Some(chunk) = recv
            .read_chunk(READ_CHUNK_BYTES)
            .await
            .map_err(|error| format!("reading framed stream: {error}"))?
        {
            let frames = decoder.push(&chunk).map_err(|error| error.to_string())?;
            for frame in frames {
                if let Some(allowed) = &frame_parts_allowed {
                    note_auth_response(allowed, &frame);
                }
                sender
                    .send(Ok(frame))
                    .await
                    .map_err(|_| "frame receiver closed".to_string())?;
            }
        }
        decoder.finish().map_err(|error| error.to_string())
    }
    .await;

    if let Err(error) = result {
        let _ = sender.send(Err(error)).await;
    }
}

pub(crate) fn take_events(
    receiver: &mut Option<EventReceiver>,
    channel: &str,
) -> Result<web_sys::ReadableStream, JsError> {
    let receiver = receiver
        .take()
        .ok_or_else(|| JsError::new(&format!("{channel} events already taken")))?;
    let stream = receiver.map(|event| match event {
        Ok(frame) => Ok(JsValue::from_str(&frame)),
        Err(error) => Err(JsValue::from_str(&error)),
    });
    Ok(ReadableStream::from_stream(stream).into_raw())
}

pub(crate) fn js_error(context: &str, error: impl std::fmt::Display) -> JsError {
    JsError::new(&format!("{context}: {error}"))
}

#[cfg(test)]
mod tests {
    use super::{APP_SERVER_ALPN, EndpointUse, read_only_command};

    #[test]
    fn app_server_alpn_matches_native_contract() {
        assert_eq!(APP_SERVER_ALPN, b"/letta/appserver/0");
    }

    #[test]
    fn the_primary_lends_once_and_only_a_current_child_can_release_its_slot() {
        let primary = EndpointUse::default();
        let (first, _) = primary.borrow().unwrap();
        assert!(primary.borrow().is_none());
        assert!(first.borrow().is_none());
        assert!(!first.is_primary());
        first.release();
        assert!(!first.active());
        assert!(primary.active());
        let (next, _) = primary.borrow().unwrap();
        drop(first);
        assert!(primary.borrow().is_none());
        assert!(next.active());
        drop(next);
        assert!(primary.borrow().is_some());
    }

    #[test]
    fn cancellation_interrupts_only_the_held_dial_and_shutdown_is_final() {
        let primary = EndpointUse::default();
        let (pending, cancelled) = primary.borrow().unwrap();
        primary.cancel_child();
        assert!(cancelled.is_closed());
        assert!(!pending.active());
        assert!(primary.borrow().is_none());
        drop(pending);
        let (attached, signal) = primary.borrow().unwrap();
        primary.release();
        assert!(!primary.active());
        assert!(!attached.active());
        assert!(signal.is_closed());
        drop(attached);
        assert!(primary.borrow().is_none());
    }

    #[test]
    fn dropping_a_failed_open_releases_its_reservation() {
        let primary = EndpointUse::default();
        let attempt = primary.borrow().unwrap();
        drop(attempt);
        let (child, _) = primary.borrow().unwrap();
        drop(primary);
        assert!(!child.active());
    }

    #[test]
    fn sibling_has_only_the_existing_auth_and_read_commands() {
        for command in [
            r#"{"type":"auth","token":"","capabilities":["frame_part"]}"#,
            r#"{"type":"auth"}"#,
            r#"{"type":"admin_rpc","method":"node.placement.get"}"#,
            r#"{"type":"admin_rpc","method":"feed.subscribe"}"#,
        ] {
            assert!(read_only_command(command));
        }
        for command in [
            r#"{"type":"auth","token":"credential"}"#,
            r#"{"type":"auth","capabilities":["app_tool_relay_v1"]}"#,
            r#"{"type":"admin_rpc","method":"node.agent.move"}"#,
            r#"{"type":"input"}"#,
            "invalid",
        ] {
            assert!(!read_only_command(command));
        }
    }
}
