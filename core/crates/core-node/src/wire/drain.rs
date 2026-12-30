use std::time::Duration;

use futures::{SinkExt, StreamExt};
use tokio::io::AsyncWriteExt as _;

use super::{ByteStream, Bytes, Framed, PlaceMessage, codec};

const REPLY_CLOSE_GRACE: Duration = Duration::from_secs(1);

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
    if let Some(reply) = message.and_then(handle)
        && framed.send(Bytes::from(reply.encode_body())).await.is_ok()
    {
        // Give the transport time to deliver the reply before closing the link.
        let _ = tokio::time::timeout(REPLY_CLOSE_GRACE, framed.next()).await;
    }
    let _ = framed.into_inner().shutdown().await;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn drain_reply_grace_delivers_to_slow_reader_and_expires_without_close() {
        let (requester, responder) = tokio::io::duplex(1024);
        let handler = tokio::spawn(answer_place(Box::new(responder), Some));
        let request = PlaceMessage::DrainRequest {
            nonce: 1,
            set: true,
        };
        let mut requester = Framed::new(requester, codec());
        requester
            .send(Bytes::from(request.encode_body()))
            .await
            .expect("request");
        tokio::time::sleep(REPLY_CLOSE_GRACE / 2).await;
        assert!(!handler.is_finished());
        let reply = requester.next().await.expect("reply").expect("frame");
        assert_eq!(&reply[..], request.encode_body());

        // The caller leaves its write side open even after consuming the response.
        tokio::time::timeout(REPLY_CLOSE_GRACE, handler)
            .await
            .expect("handler exits without requester closing")
            .expect("handler task");
        assert!(requester.next().await.is_none());
    }
}
