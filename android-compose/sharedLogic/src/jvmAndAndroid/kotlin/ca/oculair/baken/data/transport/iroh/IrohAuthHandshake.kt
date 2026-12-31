package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame

/**
 * The Iroh auth exchange, which doubles as the transport handshake: it advertises
 * [IrohFrameCodec.FRAME_PART_CAPABILITY] so the server may split frames over 1 MiB. A blank or null
 * [token] is sent as empty: a server that needs no token still acknowledges it and records the
 * capabilities. [nextRequestId] names the request. Callers decide what a refusal means; the reply
 * is returned as is.
 */
suspend fun AppServerClient.irohAuth(token: String?, nextRequestId: () -> String): AppServerInboundFrame.AuthResponse =
    auth(
        AppServerCommand.Auth(
            requestId = nextRequestId(),
            token = token?.trim().orEmpty(),
            capabilities = listOf(IrohFrameCodec.FRAME_PART_CAPABILITY, IrohFrameCodec.GZIP_CAPABILITY),
        ),
    )
