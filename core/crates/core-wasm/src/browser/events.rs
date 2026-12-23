use crate::{
    budget::{Credit, Lane, MIB, Process},
    negotiation::auth_allows_frame_parts,
};
use async_channel::{Receiver, Sender};
use core_carrier_iroh::ReceiveLane;
use n0_future::{StreamExt, task::AbortOnDropHandle};
use std::{
    rc::Rc,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};
use wasm_bindgen::{JsError, JsValue};
use wasm_streams::ReadableStream;

pub(super) type Event = Result<String, String>;
pub(super) type EventReceiver = Receiver<(Event, Credit)>;
pub(super) struct Queue {
    pub(super) lane: Rc<Lane>,
    pub(super) rx: EventReceiver,
}
impl Drop for Queue {
    fn drop(&mut self) {
        self.lane.close();
        self.rx.close();
        while self.rx.try_recv().is_ok() {}
    }
}
thread_local! { static PROCESS: Rc<Process> = Rc::new(Process::default()); }
pub(super) fn queue(control: bool, limit: usize) -> (Sender<(Event, Credit)>, Queue) {
    let (tx, rx) = async_channel::bounded(128);
    let lane = PROCESS.with(|process| Lane::new(Rc::clone(process), control, limit));
    (tx, Queue { lane, rx })
}
pub(super) async fn enqueue(tx: &Sender<(Event, Credit)>, lane: &Rc<Lane>, event: Event) -> bool {
    let bytes = match &event {
        Ok(s) | Err(s) => s.capacity(),
    };
    let Some(credit) = lane.reserve(bytes).await else {
        return false;
    };
    tx.send((event, credit)).await.is_ok()
}

pub(super) fn take_events(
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

pub(super) fn js_error(context: &str, error: impl std::fmt::Display) -> JsError {
    JsError::new(&format!("{context}: {error}"))
}
// A full queue suspends only its own reader; no frame is dropped to make room.
pub(super) fn pump(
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
