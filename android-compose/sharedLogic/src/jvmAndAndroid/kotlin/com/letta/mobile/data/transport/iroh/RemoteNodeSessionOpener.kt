package com.letta.mobile.data.transport.iroh

import computer.iroh.Endpoint
import kotlinx.coroutines.CoroutineScope

/** Opens an authenticated remote session on the channel's existing endpoint. The caller owns the endpoint. */
fun interface RemoteNodeSessionOpener {
    /** Communications on this dial end with the returned session or [scope], whichever ends first. */
    suspend fun open(
        endpoint: Endpoint,
        ticket: String,
        config: IrohConnectConfig,
        scope: CoroutineScope,
    ): DirectAppServerDial
}
