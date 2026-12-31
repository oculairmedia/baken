//! Demand-driven native carrier dialler.

use std::future::Future;
use std::sync::Arc;

use core_carrier::{
    AppClose, CallLane, CarrierError, Frame, FrameSink, FrameSource, Link, LinkClosure, Protocols,
};
use core_carrier_iroh::{IrohConfig, IrohNode, ReceiveLane, SplitDial};
use core_proto::{closure::Closure, codec::MAX_REASSEMBLED_BYTES};
use tokio::{
    runtime::{Builder, Handle, Runtime},
    sync::{Mutex, watch},
    task::AbortHandle,
};

use crate::PeerAddress;

mod serve;
use serve::{Admission, Route};
pub use serve::{CarrierIncomingLink, CarrierListener};

/// Terminal state, with unknown reason text redacted.
#[derive(Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CarrierClosure {
    /// Application close.
    AppClosed {
        /// Application code.
        code: u64,
        /// Known reason or `unknown`.
        reason: String,
    },
    /// Transport loss.
    Lost,
}

impl From<LinkClosure> for CarrierClosure {
    fn from(value: LinkClosure) -> Self {
        match value {
            LinkClosure::Lost => Self::Lost,
            LinkClosure::App(close) => Self::AppClosed {
                code: close.code,
                reason: known_reason(close.code, &close.reason).into(),
            },
        }
    }
}

fn known_reason(code: u64, reason: &str) -> &'static str {
    if let Some(reason) = serve::listener_reason(code, reason) {
        return reason;
    }
    Closure::ALL
        .iter()
        .find(|known| known.code == code && known.reason == reason)
        .map_or("unknown", |known| known.reason)
}

/// Stable failures; backend diagnostics are not exported.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CarrierFailure {
    /// InvalidTarget outcome.
    #[error("InvalidTarget")]
    InvalidTarget,
    /// UnsupportedCapability outcome.
    #[error("UnsupportedCapability")]
    UnsupportedCapability,
    /// Unreachable outcome.
    #[error("Unreachable")]
    Unreachable,
    /// AdmissionDenied outcome.
    #[error("AdmissionDenied")]
    AdmissionDenied,
    /// DeadlineExceeded outcome.
    #[error("DeadlineExceeded")]
    DeadlineExceeded,
    /// Either side canceled the lane, or the caller canceled the operation.
    #[error("Canceled")]
    Canceled,
    /// Busy outcome.
    #[error("Busy")]
    Busy,
    /// TooLarge outcome.
    #[error("TooLarge")]
    TooLarge,
    /// ProtocolViolation outcome.
    #[error("ProtocolViolation")]
    ProtocolViolation,
    /// Closed outcome.
    #[error("Closed")]
    Closed {
        /// First terminal closure.
        closure: CarrierClosure,
    },
    /// Lost outcome.
    #[error("Lost")]
    Lost,
    /// Internal outcome.
    #[error("Internal")]
    Internal,
}

impl From<CarrierError> for CarrierFailure {
    fn from(error: CarrierError) -> Self {
        match error {
            CarrierError::Unreachable(_) => Self::Unreachable,
            CarrierError::Closed(LinkClosure::Lost) => Self::Lost,
            CarrierError::Closed(closure) => Self::Closed {
                closure: closure.into(),
            },
            CarrierError::Frame(_) => Self::ProtocolViolation,
            CarrierError::FrameTooLarge(_) => Self::TooLarge,
            CarrierError::LaneStopped => Self::Canceled,
            CarrierError::Finished => Self::Closed {
                closure: LinkClosure::from(AppClose::closed()).into(),
            },
            CarrierError::NoProtocol(_) => Self::UnsupportedCapability,
        }
    }
}

struct AbortTask(AbortHandle);
impl Drop for AbortTask {
    fn drop(&mut self) {
        self.0.abort();
    }
}

async fn run<T: Send + 'static>(
    runtime: &OwnedRuntime,
    future: impl Future<Output = Result<T, CarrierFailure>> + Send + 'static,
) -> Result<T, CarrierFailure> {
    let task = runtime.handle().spawn(future);
    let _abort = AbortTask(task.abort_handle());
    task.await.map_err(|error| {
        if error.is_cancelled() {
            CarrierFailure::Canceled
        } else {
            CarrierFailure::Internal
        }
    })?
}

struct OwnedRuntime(Option<Runtime>);
impl OwnedRuntime {
    fn handle(&self) -> &Handle {
        self.0.as_ref().expect("live runtime").handle()
    }
}
impl Drop for OwnedRuntime {
    fn drop(&mut self) {
        if let Some(runtime) = self.0.take() {
            runtime.shutdown_background();
        }
    }
}

/// A carrier endpoint; dropping it shuts down its links.
#[derive(uniffi::Object)]
pub struct CarrierEndpoint {
    node: Arc<IrohNode>,
    listener: Option<Arc<CarrierListener>>,
    runtime: Arc<OwnedRuntime>,
}

#[uniffi::export]
impl CarrierEndpoint {
    /// # Errors
    /// Returns `InvalidTarget` for bad configuration, or `Internal` if startup fails.
    ///
    /// Starts an endpoint using the supplied 32-byte startup seed and a UDP bind address.
    #[uniffi::constructor]
    pub async fn start(seed: Vec<u8>, bind: String) -> Result<Arc<Self>, CarrierFailure> {
        Self::bind(seed, bind, None).await
    }

    /// Starts a native endpoint with one framed listener installed before binding.
    ///
    /// # Errors
    /// Returns a stable failure if the endpoint cannot be configured or bound.
    #[uniffi::constructor]
    pub async fn start_serving(
        seed: Vec<u8>,
        bind: String,
        alpn: Vec<u8>,
    ) -> Result<Arc<Self>, CarrierFailure> {
        Self::bind(seed, bind, Some(alpn)).await
    }

    /// The listener configured by `start_serving`, if any.
    #[must_use]
    pub fn listener(&self) -> Option<Arc<CarrierListener>> {
        self.listener.clone()
    }

    /// The current dial target for this endpoint.
    #[must_use]
    pub fn address(&self) -> PeerAddress {
        PeerAddress::from_core(&self.node.addr())
    }
}

impl CarrierEndpoint {
    async fn bind(
        seed: Vec<u8>,
        bind: String,
        alpn: Option<Vec<u8>>,
    ) -> Result<Arc<Self>, CarrierFailure> {
        let mut config =
            IrohConfig::loopback(seed.try_into().map_err(|_| CarrierFailure::InvalidTarget)?);
        config.bind = bind.parse().map_err(|_| CarrierFailure::InvalidTarget)?;
        let runtime = Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .map_err(|_| CarrierFailure::Internal)?;
        let runtime = Arc::new(OwnedRuntime(Some(runtime)));
        let (protocols, listener) = match alpn {
            Some(alpn) if !alpn.is_empty() && alpn.len() <= 255 => {
                let admission = Admission::new();
                let protocols = Protocols::builder()
                    .accept(&alpn, Route(Arc::clone(&admission)))
                    .build();
                (
                    protocols,
                    Some(Arc::new(CarrierListener::new(
                        Arc::clone(&runtime),
                        admission,
                    ))),
                )
            }
            Some(_) => return Err(CarrierFailure::InvalidTarget),
            None => (Protocols::none(), None),
        };
        let node = run(&runtime, async move {
            IrohNode::bind(config, protocols)
                .await
                .map_err(|_| CarrierFailure::Internal)
        })
        .await?;
        Ok(Arc::new(Self {
            node: Arc::new(node),
            runtime,
            listener,
        }))
    }
}

#[uniffi::export]
impl CarrierEndpoint {
    /// Dials the framed protocol identified by `alpn` without pumping either receive lane.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn dial(
        &self,
        addr: PeerAddress,
        alpn: Vec<u8>,
    ) -> Result<Arc<CarrierLink>, CarrierFailure> {
        let addr = addr.to_core().map_err(|_| CarrierFailure::InvalidTarget)?;
        let carrier = self.node.carrier();
        let runtime = self.runtime.clone();
        run(&self.runtime, async move {
            let SplitDial {
                link,
                control,
                push,
            } = carrier.dial_split(&addr, &alpn).await?;
            Ok(Arc::new(CarrierLink {
                runtime,
                link,
                control: Arc::new(Mutex::new(control)),
                control_writer: LaneWriter::default(),
                push: Arc::new(Mutex::new(push)),
            }))
        })
        .await
    }
}

impl Drop for CarrierEndpoint {
    fn drop(&mut self) {
        if let Some(listener) = &self.listener {
            listener.stop_accepting();
        }
        let node = Arc::clone(&self.node);
        let owner = Arc::clone(&self.runtime);
        self.runtime.handle().spawn(async move {
            node.shutdown().await;
            drop(owner);
        });
    }
}

/// A framed session with independent control and push receivers.
#[derive(uniffi::Object)]
pub struct CarrierLink {
    runtime: Arc<OwnedRuntime>,
    link: Arc<dyn Link>,
    control: Arc<Mutex<ReceiveLane>>,
    control_writer: LaneWriter,
    push: Arc<Mutex<ReceiveLane>>,
}

#[derive(Default)]
struct LaneWriter(Arc<Mutex<()>>);

impl LaneWriter {
    async fn send<F>(
        &self,
        runtime: &OwnedRuntime,
        payload: Vec<u8>,
        write: impl FnOnce(Frame) -> F + Send + 'static,
    ) -> Result<(), CarrierFailure>
    where
        F: Future<Output = Result<(), CarrierError>> + Send,
    {
        let permit = Arc::clone(&self.0)
            .try_lock_owned()
            .map_err(|_| CarrierFailure::Busy)?;
        run(runtime, async move {
            let _permit = permit;
            Ok(write(frame(payload)?).await?)
        })
        .await
    }
}

fn frame(bytes: Vec<u8>) -> Result<Frame, CarrierFailure> {
    if bytes.len() > MAX_REASSEMBLED_BYTES {
        return Err(CarrierFailure::TooLarge);
    }
    String::from_utf8(bytes)
        .map(Frame::new)
        .map_err(|_| CarrierFailure::ProtocolViolation)
}

fn bytes(frame: Frame) -> Vec<u8> {
    frame.into_string().into_bytes()
}

#[uniffi::export]
impl CarrierLink {
    /// Sends one logical frame.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn send_control(&self, payload: Vec<u8>) -> Result<(), CarrierFailure> {
        let link = Arc::clone(&self.link);
        self.control_writer
            .send(&self.runtime, payload, move |frame| async move {
                link.send_control(frame).await
            })
            .await
    }

    /// Pulls one control frame.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn receive_control(&self) -> Result<Option<Vec<u8>>, CarrierFailure> {
        self.receive_lane(Arc::clone(&self.control)).await
    }

    /// Pulls one push frame.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn receive_push(&self) -> Result<Option<Vec<u8>>, CarrierFailure> {
        self.receive_lane(Arc::clone(&self.push)).await
    }

    /// Opens a call, sending its initial frame.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn open_call(&self, payload: Vec<u8>) -> Result<Arc<CarrierCall>, CarrierFailure> {
        let link = Arc::clone(&self.link);
        let runtime = self.runtime.clone();
        run(&self.runtime, async move {
            Ok(Arc::new(CarrierCall::new(
                runtime,
                link.open_call(frame(payload)?).await?,
            )))
        })
        .await
    }

    /// Closes once; the first terminal outcome wins.
    pub fn close(&self, code: u64, reason: String) {
        self.link
            .close(AppClose::new(code, known_reason(code, &reason)));
    }

    /// Waits for the sticky terminal outcome.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn closed(&self) -> Result<CarrierClosure, CarrierFailure> {
        let link = Arc::clone(&self.link);
        run(&self.runtime, async move { Ok(link.closed().await.into()) }).await
    }
}

impl CarrierLink {
    fn receive_lane(
        &self,
        lane: Arc<Mutex<ReceiveLane>>,
    ) -> impl Future<Output = Result<Option<Vec<u8>>, CarrierFailure>> + use<> {
        let link = Arc::clone(&self.link);
        let runtime = Arc::clone(&self.runtime);
        async move {
            run(&runtime, async move {
                let mut lane = lane.try_lock().map_err(|_| CarrierFailure::Busy)?;
                let result = tokio::select! {
                    biased;
                    closure = link.closed() => return Err(CarrierError::Closed(closure).into()),
                    result = lane.receive() => result,
                };
                if let Some(closure) = link.closure() {
                    return Err(CarrierError::Closed(closure).into());
                }
                Ok(result?.map(bytes))
            })
            .await
        }
    }
}

impl Drop for CarrierLink {
    fn drop(&mut self) {
        self.link.close(AppClose::closed());
    }
}

/// One duplex call; finishing the send half leaves the receive half open.
#[derive(uniffi::Object)]
pub struct CarrierCall {
    runtime: Arc<OwnedRuntime>,
    source: Arc<Mutex<Option<Box<dyn FrameSource>>>>,
    sink: Arc<Mutex<Option<Box<dyn FrameSink>>>>,
    canceled: watch::Sender<bool>,
}

impl CarrierCall {
    fn new(runtime: Arc<OwnedRuntime>, lane: CallLane) -> Self {
        Self {
            runtime,
            source: Arc::new(Mutex::new(Some(lane.source))),
            sink: Arc::new(Mutex::new(Some(lane.sink))),
            canceled: watch::channel(false).0,
        }
    }

    async fn operation<T: Send + 'static>(
        &self,
        future: impl Future<Output = Result<T, CarrierFailure>> + Send + 'static,
    ) -> Result<T, CarrierFailure> {
        let mut canceled = self.canceled.subscribe();
        run(&self.runtime, async move {
            tokio::select! { biased;
                _ = canceled.wait_for(|value| *value) => Err(CarrierFailure::Canceled),
                result = future => result,
            }
        })
        .await
    }
}

#[uniffi::export]
impl CarrierCall {
    /// Sends one logical frame on this call.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn send(&self, payload: Vec<u8>) -> Result<(), CarrierFailure> {
        let sink = Arc::clone(&self.sink);
        self.operation(async move {
            let sink = sink.try_lock().map_err(|_| CarrierFailure::Busy)?;
            Ok(sink
                .as_ref()
                .ok_or(CarrierFailure::Canceled)?
                .send(frame(payload)?)
                .await?)
        })
        .await
    }

    /// Reads one frame, or `None` at EOF.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn receive(&self) -> Result<Option<Vec<u8>>, CarrierFailure> {
        let source = Arc::clone(&self.source);
        self.operation(async move {
            let mut source = source.try_lock().map_err(|_| CarrierFailure::Busy)?;
            Ok(source
                .as_mut()
                .ok_or(CarrierFailure::Canceled)?
                .receive()
                .await?
                .map(bytes))
        })
        .await
    }

    /// Half-closes this call's send side.
    ///
    /// # Errors
    /// Returns a stable carrier failure if the operation cannot complete.
    pub async fn finish(&self) -> Result<(), CarrierFailure> {
        let sink = Arc::clone(&self.sink);
        self.operation(async move {
            let sink = sink.try_lock().map_err(|_| CarrierFailure::Busy)?;
            Ok(sink
                .as_ref()
                .ok_or(CarrierFailure::Canceled)?
                .finish()
                .await?)
        })
        .await
    }

    /// Cancels this call without closing the link.
    pub fn cancel(&self) {
        if self.canceled.send_replace(true) {
            return;
        }
        let source = Arc::clone(&self.source);
        let sink = Arc::clone(&self.sink);
        self.runtime.handle().spawn(async move {
            source.lock().await.take();
            let sink = sink.lock().await.take();
            if let Some(sink) = sink {
                sink.reset().await;
            }
        });
    }
}

impl Drop for CarrierCall {
    fn drop(&mut self) {
        self.cancel();
    }
}

#[cfg(test)]
mod tests;
