//! What the two-machine check shares between its example binary (`examples/two_machine.rs`) and
//! its tests: the peer text format, a minimal node that answers `auth` and `health.check`, and the
//! shell side that dials, authenticates and calls `health.check`.
//!
//! Peer text: `<64-hex NodeId>` alone (dial by NodeId, through address lookup), or
//! `<hex>@<ip:port>[,<ip:port>...]`, optionally followed by `|<relay url>`.

use std::net::SocketAddr;
use std::time::Duration;

use async_trait::async_trait;
use core_carrier::{
    AcceptedLink, AdmitAll, AppClose, Carrier, DialedLink, Frame, Lane, NodeAddr, PeerLink,
    ProtocolHandler, Protocols,
};
use core_proto::NodeId;
use core_proto::alpn::Alpn;
use core_proto::capability::{EVENT_SEQ_ORDERED_V1, FRAME_PART};
use serde_json::{Value, json};

/// How long the authentication and `health.check` exchange may take once the link is up.
const EXCHANGE_TIMEOUT: Duration = Duration::from_secs(10);

/// Parses peer text into an address.
pub(crate) fn parse_peer(text: &str) -> Result<NodeAddr, String> {
    let (rest, relay) = match text.trim().split_once('|') {
        Some((rest, relay)) => (rest, Some(relay.trim().to_owned())),
        None => (text.trim(), None),
    };
    let (id, direct) = rest.split_once('@').unwrap_or((rest, ""));
    let id: NodeId = id
        .trim()
        .parse()
        .map_err(|error| format!("node id {id}: {error:?}"))?;
    let mut addr = NodeAddr::new(id);
    for socket in direct.split(',').filter(|part| !part.trim().is_empty()) {
        let socket: SocketAddr = socket
            .trim()
            .parse()
            .map_err(|error| format!("address {socket}: {error}"))?;
        addr = addr.with_direct(socket);
    }
    addr.relay = relay.filter(|relay| !relay.is_empty());
    Ok(addr)
}

/// Writes an address as peer text.
pub(crate) fn format_peer(addr: &NodeAddr) -> String {
    let mut text = addr.id.to_hex();
    if !addr.direct.is_empty() {
        let direct: Vec<String> = addr.direct.iter().map(ToString::to_string).collect();
        text = format!("{text}@{}", direct.join(","));
    }
    if let Some(relay) = &addr.relay {
        text = format!("{text}|{relay}");
    }
    text
}

/// A node that admits every peer on the app-server ALPN, answers `auth` (checking `token` when
/// one is set) and answers `health.check` on call lanes.
pub(crate) fn health_node(token: Option<String>) -> Protocols {
    Protocols::builder()
        .access(AdmitAll)
        .accept(Alpn::AppServer.as_bytes(), HealthNode { token })
        .build()
}

struct HealthNode {
    token: Option<String>,
}

#[async_trait]
impl ProtocolHandler for HealthNode {
    async fn serve(&self, accepted: AcceptedLink) {
        let AcceptedLink {
            link,
            mut control,
            mut calls,
        } = accepted;
        let calls_task = tokio::spawn(async move {
            while let Some(mut call) = calls.accept().await {
                let Some(request) = call.source.recv().await else {
                    continue;
                };
                let _ = call.sink.send(health_reply(&parse(&request))).await;
                let _ = call.sink.finish().await;
            }
        });
        while let Some(frame) = control.recv().await {
            self.answer_control(link.as_ref(), &parse(&frame)).await;
        }
        calls_task.abort();
    }
}

impl HealthNode {
    async fn answer_control(&self, link: &dyn PeerLink, request: &Value) {
        if request["type"] != "auth" {
            return;
        }
        let allowed = self
            .token
            .as_ref()
            .is_none_or(|token| request["token"] == token.as_str());
        let reply = json!({
            "type": "auth_response",
            "request_id": request["request_id"],
            "success": allowed,
            "capabilities": [FRAME_PART, EVENT_SEQ_ORDERED_V1],
        });
        let _ = link.send_control(Frame::new(reply.to_string())).await;
        if allowed {
            link.on_peer_capabilities(&[FRAME_PART.to_owned()]);
        } else {
            link.close(AppClose::new(4401, "auth_failed"));
        }
    }
}

/// What health.check status-v1 (`docs/reference/contracts/health.check/status-v1.md`) answers on
/// a host without a controller: a degraded result whose controller is unavailable. Any other
/// method gets the router's unknown-method error, never a made-up healthy result.
fn health_reply(request: &Value) -> Frame {
    let method = request["method"].as_str().unwrap_or_default();
    let reply = if request["type"] == "admin_rpc" && method == "health.check" {
        json!({
            "type": "admin_rpc_response",
            "request_id": request["request_id"],
            "success": true,
            "result": {"status": "degraded", "controller_state": "unavailable", "native": true},
        })
    } else {
        json!({
            "type": "admin_rpc_response",
            "request_id": request["request_id"],
            "success": false,
            "error": format!("Unknown method: {method}"),
        })
    };
    Frame::new(reply.to_string())
}

fn parse(frame: &Frame) -> Value {
    serde_json::from_str(frame.as_str()).unwrap_or(Value::Null)
}

/// Dials `target` on the app-server ALPN, authenticates with `token` and calls `health.check`,
/// giving the exchange at most [`EXCHANGE_TIMEOUT`] once the link is up. The link is closed either
/// way.
pub(crate) async fn auth_and_health(
    carrier: &dyn Carrier,
    target: &NodeAddr,
    token: &str,
) -> Result<(), String> {
    let mut dialed = carrier
        .dial(target, Alpn::AppServer.as_bytes())
        .await
        .map_err(|error| format!("dial {}: {error}", format_peer(target)))?;
    let outcome = tokio::time::timeout(
        EXCHANGE_TIMEOUT,
        authenticate_then_check(&mut dialed, token),
    )
    .await
    .unwrap_or_else(|_| {
        Err(format!(
            "no auth and health.check answers within {EXCHANGE_TIMEOUT:?}"
        ))
    });
    dialed.link.close(AppClose::closed());
    outcome
}

async fn authenticate_then_check(dialed: &mut DialedLink, token: &str) -> Result<(), String> {
    authenticate(dialed, token).await?;
    let request = json!({"type": "admin_rpc", "request_id": "two-2", "method": "health.check"});
    let mut call = dialed
        .link
        .open_call(Frame::new(request.to_string()))
        .await
        .map_err(|error| format!("open a call lane: {error}"))?;
    call.sink
        .finish()
        .await
        .map_err(|error| format!("finish the request: {error}"))?;
    let response = call.source.recv().await.ok_or("no health.check response")?;
    let response = parse(&response);
    let answers_the_call =
        response["type"] == "admin_rpc_response" && response["request_id"] == "two-2";
    if answers_the_call && response["success"] == true {
        Ok(())
    } else {
        Err(format!("health.check failed: {response}"))
    }
}

async fn authenticate(dialed: &mut DialedLink, token: &str) -> Result<(), String> {
    let auth = json!({
        "type": "auth",
        "request_id": "two-1",
        "token": token,
        "peer_name": "rust-two-machine",
        "capabilities": [FRAME_PART],
    });
    dialed
        .link
        .send_control(Frame::new(auth.to_string()))
        .await
        .map_err(|error| format!("send auth: {error}"))?;
    loop {
        let (lane, frame) = dialed.inbound.recv().await.ok_or("no auth_response")?;
        let reply = parse(&frame);
        if lane == Lane::Control && reply["request_id"] == "two-1" {
            return if reply["type"] == "auth_response" && reply["success"] == true {
                Ok(())
            } else {
                Err(format!("auth refused: {reply}"))
            };
        }
    }
}
