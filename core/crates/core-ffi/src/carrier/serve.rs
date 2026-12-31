//! Bounded handoff of admitted framed links.

use std::collections::VecDeque;
use std::sync::Mutex as SyncMutex;

use core_carrier::{AcceptedLink, AppClose, CallSource, CarrierError, FrameSource, PeerLink};
use std::sync::Arc;
use tokio::sync::{Mutex, watch};

use super::{
    CarrierCall, CarrierClosure, CarrierFailure, LaneWriter, OwnedRuntime, bytes, known_reason, run,
};

const QUEUE_CAPACITY: usize = 16;
const BUSY_CODE: u64 = 4503;
const LISTENER_CLOSED_CODE: u64 = 4504;

pub(super) fn listener_reason(code: u64, reason: &str) -> Option<&'static str> {
    match (code, reason) {
        (BUSY_CODE, "busy") => Some("busy"),
        (LISTENER_CLOSED_CODE, "listener_closed") => Some("listener_closed"),
        _ => None,
    }
}

fn listener_closed() -> AppClose {
    AppClose::new(LISTENER_CLOSED_CODE, "listener_closed")
}

type Queue = Option<VecDeque<AcceptedLink>>;

pub(super) struct Admission {
    queue: SyncMutex<Queue>,
    ready: watch::Sender<()>,
}

impl Admission {
    pub(super) fn new() -> Arc<Self> {
        Arc::new(Self {
            queue: SyncMutex::new(Some(VecDeque::new())),
            ready: watch::channel(()).0,
        })
    }

    fn enqueue(&self, accepted: AcceptedLink) -> Result<(), AppClose> {
        let mut queue = self.queue.lock().expect("accept queue");
        let queue = queue.as_mut().ok_or_else(listener_closed)?;
        if queue.len() == QUEUE_CAPACITY {
            return Err(AppClose::new(BUSY_CODE, "busy"));
        }
        queue.push_back(accepted);
        self.ready.send_replace(());
        Ok(())
    }

    pub(super) fn close(&self) {
        let queued = self.queue.lock().expect("accept queue").take();
        self.ready.send_replace(());
        for accepted in queued.into_iter().flatten() {
            accepted.link.close(listener_closed());
        }
    }

    async fn accept(&self) -> Result<AcceptedLink, CarrierFailure> {
        let mut ready = self.ready.subscribe();
        loop {
            let accepted = self
                .queue
                .lock()
                .expect("accept queue")
                .as_mut()
                .ok_or_else(|| CarrierError::Closed(listener_closed().into()))?
                .pop_front();
            if let Some(accepted) = accepted {
                if accepted.link.closure().is_none() {
                    return Ok(accepted);
                }
                continue;
            }
            ready
                .changed()
                .await
                .map_err(|_| CarrierFailure::Internal)?;
        }
    }
}

pub(super) struct Route(pub(super) Arc<Admission>);

#[async_trait::async_trait]
impl core_carrier::ProtocolHandler for Route {
    async fn serve(&self, accepted: AcceptedLink) {
        let link = Arc::clone(&accepted.link);
        if let Err(close) = self.0.enqueue(accepted) {
            link.close(close);
            return;
        }
        link.closed().await;
    }
}

/// The framed listener configured at endpoint startup.
#[derive(uniffi::Object)]
pub struct CarrierListener {
    runtime: Arc<OwnedRuntime>,
    admission: Arc<Admission>,
    accepting: Mutex<()>,
}

impl CarrierListener {
    pub(super) fn new(runtime: Arc<OwnedRuntime>, admission: Arc<Admission>) -> Self {
        Self {
            runtime,
            admission,
            accepting: Mutex::new(()),
        }
    }
}

#[uniffi::export]
impl CarrierListener {
    /// Pulls the next admitted link. Only one accept may be pending.
    ///
    /// # Errors
    /// Returns `Busy` for a second accept or `Closed` when the listener has closed.
    pub async fn accept(&self) -> Result<Arc<CarrierIncomingLink>, CarrierFailure> {
        let _accept = self
            .accepting
            .try_lock()
            .map_err(|_| CarrierFailure::Busy)?;
        // Pop on the caller's poll, with no await between dequeue and publication.
        let accepted = self.admission.accept().await?;
        Ok(Arc::new(CarrierIncomingLink::new(
            Arc::clone(&self.runtime),
            accepted,
        )))
    }

    /// Stops accepting and closes all links still waiting in the queue.
    pub fn stop_accepting(&self) {
        self.admission.close();
    }
}

impl Drop for CarrierListener {
    fn drop(&mut self) {
        self.stop_accepting();
    }
}

/// The serving end of a framed link.
#[derive(uniffi::Object)]
pub struct CarrierIncomingLink {
    runtime: Arc<OwnedRuntime>,
    link: Arc<dyn PeerLink>,
    control: Arc<Mutex<Box<dyn FrameSource>>>,
    calls: Arc<Mutex<Box<dyn CallSource>>>,
    control_writer: LaneWriter,
    push_writer: LaneWriter,
}

impl CarrierIncomingLink {
    fn new(runtime: Arc<OwnedRuntime>, accepted: AcceptedLink) -> Self {
        Self {
            runtime,
            link: accepted.link,
            control: Arc::new(Mutex::new(accepted.control)),
            calls: Arc::new(Mutex::new(accepted.calls)),
            control_writer: LaneWriter::default(),
            push_writer: LaneWriter::default(),
        }
    }
}

#[uniffi::export]
impl CarrierIncomingLink {
    /// Replaces the peer's accepted frame-parts advertisement. Clear on auth refusal or revocation.
    pub fn set_peer_frame_parts(&self, enabled: bool) {
        let capabilities = enabled.then(|| core_proto::capability::FRAME_PART.to_owned());
        self.link.on_peer_capabilities(capabilities.as_slice());
    }

    /// Pulls a control frame.
    ///
    /// # Errors
    /// Returns a stable carrier failure on contention, closure or an invalid frame.
    pub async fn receive_control(&self) -> Result<Option<Vec<u8>>, CarrierFailure> {
        let control = Arc::clone(&self.control);
        run(&self.runtime, async move {
            let mut control = control.try_lock().map_err(|_| CarrierFailure::Busy)?;
            Ok(control.receive().await?.map(bytes))
        })
        .await
    }

    /// Sends a control frame.
    ///
    /// # Errors
    /// Returns a stable carrier failure when sending fails.
    pub async fn send_control(&self, payload: Vec<u8>) -> Result<(), CarrierFailure> {
        let link = Arc::clone(&self.link);
        self.control_writer
            .send(&self.runtime, payload, move |frame| async move {
                link.send_control(frame).await
            })
            .await
    }

    /// Sends an unsolicited push frame.
    ///
    /// # Errors
    /// Returns a stable carrier failure when sending fails.
    pub async fn send_push(&self, payload: Vec<u8>) -> Result<(), CarrierFailure> {
        let link = Arc::clone(&self.link);
        self.push_writer
            .send(&self.runtime, payload, move |frame| async move {
                link.push(frame).await
            })
            .await
    }

    /// Pulls the next incoming call, leaving its opening frame for `receive`.
    ///
    /// # Errors
    /// Returns a stable carrier failure when accepting fails.
    pub async fn accept_call(&self) -> Result<Arc<CarrierCall>, CarrierFailure> {
        let calls = Arc::clone(&self.calls);
        let link = Arc::clone(&self.link);
        let runtime = Arc::clone(&self.runtime);
        run(&self.runtime, async move {
            let mut calls = calls.try_lock().map_err(|_| CarrierFailure::Busy)?;
            match calls.accept().await {
                Some(call) => Ok(Arc::new(CarrierCall::new(runtime, call))),
                None => Err(CarrierError::Closed(link.closed().await).into()),
            }
        })
        .await
    }

    /// Closes the link once.
    pub fn close(&self, code: u64, reason: String) {
        self.link
            .close(AppClose::new(code, known_reason(code, &reason)));
    }

    /// Waits for the sticky terminal outcome.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation is interrupted.
    pub async fn closed(&self) -> Result<CarrierClosure, CarrierFailure> {
        let link = Arc::clone(&self.link);
        run(&self.runtime, async move { Ok(link.closed().await.into()) }).await
    }
}

impl Drop for CarrierIncomingLink {
    fn drop(&mut self) {
        self.link.close(AppClose::closed());
    }
}

#[cfg(test)]
impl CarrierListener {
    pub(super) async fn wait_for_first_closed(&self) {
        let link = Arc::clone(&self.admission.queue.lock().unwrap().as_ref().unwrap()[0].link);
        link.closed().await;
    }

    pub(super) fn arrivals(&self) -> watch::Receiver<()> {
        self.admission.ready.subscribe()
    }

    pub(super) async fn wait_for_queued(&self, count: usize) {
        let mut ready = self.admission.ready.subscribe();
        loop {
            let len = self.admission.queue.lock().unwrap().as_ref().unwrap().len();
            if len == count {
                return;
            }
            ready.changed().await.unwrap();
        }
    }
}
