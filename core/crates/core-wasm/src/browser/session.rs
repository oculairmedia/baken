use super::{
    bind,
    events::{EventReceiver, Queue, js_error, pump, take_events},
    key, shutdown_on_drop,
    side::{FramedSide, IrohCanvasRelayStream},
};
use async_channel::{Receiver, Sender};
use core_carrier::{AppClose, Carrier, Frame, Link, NodeAddr, Protocols};
use core_carrier_iroh::{IrohConfig, IrohNode};
use core_proto::{NodeId, alpn::Alpn, codec::Limits};
use n0_future::task::AbortOnDropHandle;
use std::{
    cell::{Cell, RefCell},
    rc::Rc,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};
use wasm_bindgen::{JsError, prelude::wasm_bindgen};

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
