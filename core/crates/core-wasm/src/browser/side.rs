use super::events::{Event, EventReceiver, Queue, enqueue, js_error, queue, take_events};
use crate::budget::{Credit, Lane, MIB};
use async_channel::Sender;
use core_carrier::{AppClose, StreamLink};
use core_proto::codec::{FrameDecoder, Limits, encode_frame};
use n0_future::task::AbortOnDropHandle;
use std::{rc::Rc, sync::Arc};
use tokio::io::{AsyncReadExt, AsyncWriteExt, WriteHalf};
use wasm_bindgen::{JsError, prelude::wasm_bindgen};

pub(super) struct FramedSide {
    pub(super) control: Arc<dyn core_carrier::LinkControl>,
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
    pub(super) fn new(link: StreamLink, max: usize) -> Self {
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

    pub(super) async fn send(&self, payload: &str) -> Result<(), JsError> {
        let mut send = self.send.lock().await;
        if let Some(closure) = self.control.closure() {
            return Err(js_error("writing frame", closure));
        }
        let frame = encode_frame(payload, self.limits).map_err(|e| JsError::new(&e.to_string()))?;
        let mut pending = SideWrite(None);
        let mut bytes = frame.as_slice();
        while !bytes.is_empty() {
            let written = send
                .write(bytes)
                .await
                .map_err(|e| js_error("writing frame", e))?;
            if written == 0 {
                return Err(JsError::new("writing frame: stream closed"));
            }
            pending.0 = Some(self.control.as_ref());
            bytes = &bytes[written..];
        }
        pending.0 = None;
        Ok(())
    }

    pub(super) fn close(&mut self, reason: &str) {
        self.reader.take();
        self.queue.take();
        self.control.close(AppClose::new(0, reason));
    }

    pub(super) fn take_events(
        &mut self,
        channel: &str,
    ) -> Result<web_sys::ReadableStream, JsError> {
        let queue = self.queue.as_ref().ok_or_else(|| JsError::new("closed"))?;
        take_events(&mut self.events, queue, channel)
    }
}

// A byte-stream frame cannot be resumed by the next caller. Close as lost.
struct SideWrite<'a>(Option<&'a dyn core_carrier::LinkControl>);

impl Drop for SideWrite<'_> {
    fn drop(&mut self) {
        if let Some(control) = self.0 {
            control.close(AppClose::new(0, ""));
        }
    }
}

#[wasm_bindgen]
pub struct IrohCanvasRelayStream {
    pub(super) side: FramedSide,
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

impl Drop for IrohCanvasRelayStream {
    fn drop(&mut self) {
        self.side.close("canvas relay closed");
    }
}
