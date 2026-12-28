use futures::{SinkExt, StreamExt};
use tokio::io::AsyncWriteExt as _;

use super::{ByteStream, Bytes, Framed, PlaceMessage, codec};

pub(crate) async fn place_round_trip(
    stream: Box<dyn ByteStream>,
    request: &PlaceMessage,
) -> Option<PlaceMessage> {
    let mut framed = Framed::new(stream, codec());
    framed.send(Bytes::from(request.encode_body())).await.ok()?;
    PlaceMessage::decode_body(&framed.next().await?.ok()?).ok()
}

pub(crate) async fn answer_place(
    stream: Box<dyn ByteStream>,
    handle: impl FnOnce(PlaceMessage) -> Option<PlaceMessage>,
) {
    let mut framed = Framed::new(stream, codec());
    let message = framed
        .next()
        .await
        .and_then(Result::ok)
        .and_then(|body| PlaceMessage::decode_body(&body).ok());
    if let Some(reply) = message.and_then(handle) {
        let _ = framed.send(Bytes::from(reply.encode_body())).await;
        // Keep the link alive until the requester consumes the reply and closes.
        let _ = framed.next().await;
    }
    let _ = framed.into_inner().shutdown().await;
}
