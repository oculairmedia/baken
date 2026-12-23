use super::{browser_config, events::js_error, key, shutdown_on_drop, side::FramedSide};
use async_channel::{Receiver, Sender};
use core_carrier::{AppClose, Protocols, StreamHandler, StreamLink};
use core_carrier_iroh::{IrohConfig, IrohNode};
use std::sync::Arc;
use wasm_bindgen::{JsError, prelude::wasm_bindgen};

const JOIN_ALPN: &[u8] = b"meridian/join/1";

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
        Self::bind_config(browser_config(key(&secret_key)?)).await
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
