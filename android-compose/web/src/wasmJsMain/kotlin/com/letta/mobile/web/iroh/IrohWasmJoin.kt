@file:OptIn(ExperimentalWasmJsInterop::class)

package com.letta.mobile.web.iroh

import com.letta.mobile.data.pairing.join.BrowserJoinTransport
import com.letta.mobile.web.data.displayMessage
import kotlinx.coroutines.await

/** Bind the page's `irohJoin*` functions to the shared browser join transport. */
internal object IrohWasmJoin : BrowserJoinTransport<JsNumber, JsNumber> {
    override suspend fun listen(): JsNumber = irohJoinListen().await()
    override fun nodeId(listener: JsNumber): String? = irohJoinNodeId(listener)?.toString()
    override suspend fun accept(listener: JsNumber): JsNumber = irohJoinAccept(listener).await()
    override fun remote(channel: JsNumber): String? = irohJoinRemote(channel)?.toString()
    override suspend fun send(channel: JsNumber, frame: String) { irohJoinSend(channel, frame.toJsString()).await<JsAny?>() }
    override fun poll(channel: JsNumber): String? = irohJoinPoll(channel)?.toString()
    override fun connected(channel: JsNumber): Boolean = IrohStreamState.of(irohJoinState(channel)) == IrohStreamState.CONNECTED
    override fun closeChannel(channel: JsNumber) = irohJoinCloseChannel(channel)
    override suspend fun closeListener(listener: JsNumber) { irohJoinClose(listener).await<JsAny?>() }
    override fun errorMessage(error: Throwable, fallback: String): String = error.displayMessage(fallback)
}

private external fun irohJoinListen(): kotlin.js.Promise<JsNumber>

private external fun irohJoinNodeId(listener: JsNumber): JsString?

private external fun irohJoinAccept(listener: JsNumber): kotlin.js.Promise<JsNumber>

private external fun irohJoinRemote(channel: JsNumber): JsString?

private external fun irohJoinSend(channel: JsNumber, payload: JsString): kotlin.js.Promise<JsAny?>

private external fun irohJoinPoll(channel: JsNumber): JsString?

private external fun irohJoinState(channel: JsNumber): JsString

private external fun irohJoinCloseChannel(channel: JsNumber): Unit

private external fun irohJoinClose(listener: JsNumber): kotlin.js.Promise<JsAny?>
