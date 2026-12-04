//! letta-mobile-wisqe S0 spike (NOT wired into the page): a browser that has never seen a host
//! learns it by being dialled. While the page shows its join QR it keeps one endpoint bound with
//! its persistent identity, accepting only [JOIN_ALPN]. The host (after an approving phone called
//! `pair.peer.admit`) dials the browser's NodeId through the relay and writes small framed
//! messages on one bidirectional stream: a welcome, then "admitted". The dialler's NodeId is
//! QUIC-proven, so the browser learns the host's address from the handshake, not from the
//! message body.
//!
//! Spike scope: compiles for wasm32 and is unit tested natively; it has not been run in a real
//! browser against an iroh-ffi 1.1.0 host (bead S0 evidence still owed).

use iroh::{
    Endpoint,
    endpoint::{Connection, SendStream},
};
use n0_future::task::AbortOnDropHandle;
use tokio::sync::Mutex;
use wasm_bindgen::{JsError, prelude::wasm_bindgen};

use crate::frame::{FrameDecoder, encode_frame_with_max};
use crate::session::{EVENT_QUEUE_CAPACITY, EventReceiver, js_error, spawn_reader, take_events};

/// The join protocol: host to browser welcome and admission. Never carries chat traffic.
pub const JOIN_ALPN: &[u8] = b"meridian/join/1";
/// Join messages are a few hundred bytes; anything larger is refused by the frame decoder.
pub const JOIN_MAX_FRAME_BYTES: usize = 4 * 1024;

/// One bound endpoint that waits for the host's join dial while the QR is on screen.
#[wasm_bindgen]
pub struct IrohJoinListener {
    endpoint: Endpoint,
}

#[wasm_bindgen]
impl IrohJoinListener {
    /// Binds with the browser's persistent identity and waits until a relay home is up, so the
    /// NodeId in the QR is reachable before it is shown. Close it before dialling the App Server
    /// with the same identity: the relay keeps one connection per NodeId.
    pub async fn bind(secret_key: Vec<u8>) -> Result<IrohJoinListener, JsError> {
        let key = crate::identity::parse_secret_key(&secret_key)
            .map_err(|message| js_error("loading browser identity", message))?;
        let endpoint = Endpoint::builder(iroh::endpoint::presets::N0)
            .alpns(vec![JOIN_ALPN.to_vec()])
            .secret_key(key)
            .bind()
            .await
            .map_err(|error| js_error("binding browser join endpoint", error))?;
        endpoint.online().await;
        Ok(Self { endpoint })
    }

    /// This browser's NodeId (lowercase hex), the value the join QR carries.
    pub fn node_id(&self) -> String {
        self.endpoint.id().to_string()
    }

    /// The relay this browser is reachable through, if one is up (optional QR hint).
    pub fn relay_url(&self) -> Option<String> {
        self.endpoint
            .addr()
            .relay_urls()
            .next()
            .map(|url| url.to_string())
    }

    /// Waits for the next join dial and returns its stream. Connections on any other ALPN never
    /// reach here: the endpoint only registered [JOIN_ALPN].
    pub async fn accept(&self) -> Result<IrohJoinChannel, JsError> {
        let incoming = self
            .endpoint
            .accept()
            .await
            .ok_or_else(|| JsError::new("join listener closed"))?;
        let connection = incoming
            .await
            .map_err(|error| js_error("accepting join connection", error))?;
        IrohJoinChannel::open(connection).await
    }

    pub async fn close(&self) {
        self.endpoint.close().await;
    }
}

/// One accepted join connection: [remote_node_id] is the QUIC-proven dialler (the host).
#[wasm_bindgen]
pub struct IrohJoinChannel {
    connection: Connection,
    remote: String,
    send: Mutex<SendStream>,
    events: Option<EventReceiver>,
    reader: Option<AbortOnDropHandle<()>>,
}

impl IrohJoinChannel {
    async fn open(connection: Connection) -> Result<Self, JsError> {
        let remote = connection.remote_id().to_string();
        let (send, recv) = connection
            .accept_bi()
            .await
            .map_err(|error| js_error("accepting join stream", error))?;
        let (events_tx, events_rx) = async_channel::bounded(EVENT_QUEUE_CAPACITY);
        let decoder = FrameDecoder::with_max_frame_bytes(JOIN_MAX_FRAME_BYTES);
        let reader = spawn_reader(recv, events_tx, decoder, None);
        Ok(Self {
            connection,
            remote,
            send: Mutex::new(send),
            events: Some(events_rx),
            reader: Some(reader),
        })
    }
}

#[wasm_bindgen]
impl IrohJoinChannel {
    /// The host's NodeId as proven by the handshake; the browser trusts this, never a body field.
    pub fn remote_node_id(&self) -> String {
        self.remote.clone()
    }

    /// Writes one small frame (e.g. the browser's "codes match" acknowledgement).
    pub async fn send(&self, payload: &str) -> Result<(), JsError> {
        let frame = encode_frame_with_max(payload, JOIN_MAX_FRAME_BYTES)
            .map_err(|error| JsError::new(&error.to_string()))?;
        self.send
            .lock()
            .await
            .write_all(&frame)
            .await
            .map_err(|error| js_error("writing join frame", error))
    }

    pub fn take_events(&mut self) -> Result<web_sys::ReadableStream, JsError> {
        take_events(&mut self.events, "join")
    }

    pub fn close(&mut self) {
        drop(self.reader.take());
        self.connection.close(0u8.into(), b"join closed");
    }
}

#[cfg(test)]
mod tests {
    use super::{JOIN_ALPN, JOIN_MAX_FRAME_BYTES};
    use crate::frame::{FrameDecoder, encode_frame_with_max};

    #[test]
    fn join_alpn_is_distinct_from_the_app_server_and_canvas_relay() {
        assert_eq!(JOIN_ALPN, b"meridian/join/1");
        assert_ne!(JOIN_ALPN, b"/letta/appserver/0");
        assert_ne!(JOIN_ALPN, crate::relay::CANVAS_RELAY_ALPN);
    }

    #[test]
    fn a_welcome_frame_round_trips_and_an_oversized_one_is_refused() {
        let welcome = r#"{"t":"welcome","nonce":"abc","host_nonce":"def"}"#;
        let frame = encode_frame_with_max(welcome, JOIN_MAX_FRAME_BYTES).unwrap();
        let mut decoder = FrameDecoder::with_max_frame_bytes(JOIN_MAX_FRAME_BYTES);
        assert_eq!(decoder.push(&frame).unwrap(), vec![welcome.to_string()]);
        let big = "x".repeat(JOIN_MAX_FRAME_BYTES + 1);
        assert!(encode_frame_with_max(&big, JOIN_MAX_FRAME_BYTES).is_err());
    }
}
