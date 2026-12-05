@file:OptIn(ExperimentalWasmJsInterop::class)
// The js() bindings at the end read their parameters by name, which detekt cannot see.
@file:Suppress("UnusedParameter")

package com.letta.mobile.web.iroh

import com.letta.mobile.data.pairing.join.JoinChannel
import com.letta.mobile.data.pairing.join.JoinListener
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.web.data.displayMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/** This browser cannot keep an identity (a private window, an insecure origin), so it cannot sign in by QR. */
internal class BrowserIdentityUnavailable : IllegalStateException("This browser cannot keep an identity")

/**
 * The browser's [JoinListener] over the page's join glue (`window.irohJoin*` in `index.html`, backed by
 * `IrohJoinListener` in native/iroh-wasm/src/join.rs): bound with the persistent identity, accepting only the
 * join ALPN. Frames are polled from the glue's queue, as the App Server session's are.
 */
internal class IrohWasmJoinListener private constructor(private val id: JsNumber, override val self: JoinNodeId) : JoinListener {
    override suspend fun accept(): JoinChannel {
        val channel = callAccept(id).await<JsNumber>()
        val remote = checkNotNull(callRemote(channel)?.toString()?.let(JoinNodeId::parse)) { "join peer has no node id" }
        return IrohWasmJoinChannel(channel, remote)
    }

    override suspend fun close() {
        runCatching { callClose(id).await<JsAny?>() }
    }

    companion object {
        /** Binds the listener; throws [BrowserIdentityUnavailable] when this browser keeps no identity. */
        suspend fun bind(): IrohWasmJoinListener {
            val id = try {
                callListen().await<JsNumber>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e.displayMessage("").contains(NO_IDENTITY)) throw BrowserIdentityUnavailable()
                throw IllegalStateException("Could not listen for sign-in: ${e.displayMessage("unknown error")}", e)
            }
            val self = checkNotNull(callNodeId(id)?.toString()?.let(JoinNodeId::parse)) { "join listener has no node id" }
            return IrohWasmJoinListener(id, self)
        }

        private const val NO_IDENTITY = "no-identity"
    }
}

private class IrohWasmJoinChannel(private val id: JsNumber, override val remote: JoinNodeId) : JoinChannel {
    override suspend fun send(frame: String) {
        callSend(id, frame.toJsString()).await<JsAny?>()
    }

    override suspend fun receive(): String? {
        while (true) {
            callPoll(id)?.let { return it.toString() }
            if (IrohStreamState.of(callState(id)) != IrohStreamState.CONNECTED) return callPoll(id)?.toString()
            delay(POLL_INTERVAL)
        }
    }

    override suspend fun close() {
        callCloseChannel(id)
    }

    private companion object {
        val POLL_INTERVAL = 50.milliseconds
    }
}

/** [count] bytes from WebCrypto (`window.irohRandomHex`). */
internal fun cryptoRandomBytes(count: Int): ByteArray = callRandomHex(count).toString().hexToByteArray()

private fun callListen(): kotlin.js.Promise<JsNumber> = js("window.irohJoinListen()")

private fun callNodeId(listener: JsNumber): JsString? = js("window.irohJoinNodeId(listener)")

private fun callAccept(listener: JsNumber): kotlin.js.Promise<JsNumber> = js("window.irohJoinAccept(listener)")

private fun callRemote(channel: JsNumber): JsString? = js("window.irohJoinRemote(channel)")

private fun callSend(channel: JsNumber, payload: JsString): kotlin.js.Promise<JsAny?> = js("window.irohJoinSend(channel, payload)")

private fun callPoll(channel: JsNumber): JsString? = js("window.irohJoinPoll(channel)")

private fun callState(channel: JsNumber): JsString = js("window.irohJoinState(channel)")

private fun callCloseChannel(channel: JsNumber): Unit = js("window.irohJoinCloseChannel(channel)")

private fun callClose(listener: JsNumber): kotlin.js.Promise<JsAny?> = js("window.irohJoinClose(listener)")

private fun callRandomHex(count: Int): JsString = js("window.irohRandomHex(count)")
