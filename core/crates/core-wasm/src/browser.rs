mod events;
mod join;
mod session;
mod side;

use core_carrier::Protocols;
use core_carrier_iroh::{IrohConfig, IrohNode, node_id_of_secret};
use events::js_error;
use std::sync::Arc;
use wasm_bindgen::{JsError, prelude::wasm_bindgen};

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

fn browser_config(secret_key: [u8; 32]) -> IrohConfig {
    let mut config = IrohConfig::loopback(secret_key);
    config.bind = std::net::SocketAddr::from(([0, 0, 0, 0], 0));
    config
}

async fn bind(secret_key: [u8; 32], protocols: Protocols) -> Result<IrohNode, JsError> {
    IrohNode::bind(browser_config(secret_key), protocols)
        .await
        .map_err(|e| js_error("binding browser endpoint", e))
}

fn shutdown_on_drop(node: &Arc<IrohNode>) {
    let node = Arc::clone(node);
    wasm_bindgen_futures::spawn_local(async move {
        node.shutdown().await;
    });
}
