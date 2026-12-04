package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.transport.iroh.IrohFrameCodec
import computer.iroh.Connection
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds

/**
 * letta-mobile-wisqe S0 spike, NOT registered anywhere: the host side of "the host dials the
 * browser". After a phone asked the host to admit a browser, the host dials the browser's NodeId on
 * [JOIN_ALPN] (relay only: browsers have no direct addresses) and writes one welcome frame on a
 * bidirectional stream. The browser learns the host's address from the QUIC-proven dialler id.
 *
 * [connect] is the host endpoint's dial (`IrohNodeEndpoint.connect`, which only dials registered
 * ALPNs, so the real slice also registers a join protocol handler for the returning-browser path).
 */
class JoinWelcomeDialer(
    private val connect: suspend (EndpointAddr, ByteArray) -> Connection,
    private val timeoutMs: Long = DIAL_TIMEOUT_MS,
) {
    /** Where to find the browser: its NodeId (hex) and, optionally, the relay from its QR. */
    data class BrowserAddress(val nodeIdHex: String, val relayUrl: String?)

    /**
     * Dials [browser], writes [welcomeFrame], and returns the open connection so the caller can
     * later write the "admitted" frame on the same stream. Throws on dial failure or timeout.
     */
    suspend fun welcome(browser: BrowserAddress, welcomeFrame: String): Connection {
        val connection = withTimeout(timeoutMs.milliseconds) {
            connect(browser.toEndpointAddr(), JOIN_ALPN)
        }
        val stream = connection.openBi()
        IrohFrameCodec.write(stream.send(), welcomeFrame, JOIN_MAX_FRAME_BYTES)
        return connection
    }

    private fun BrowserAddress.toEndpointAddr(): EndpointAddr {
        val bytes = nodeIdHex.chunked(2).map { it.toInt(HEX_RADIX).toByte() }.toByteArray()
        return EndpointAddr(EndpointId.fromBytes(bytes), relayUrl, emptyList())
    }

    companion object {
        /** Must equal `JOIN_ALPN` in native/iroh-wasm/src/join.rs. */
        val JOIN_ALPN: ByteArray = "meridian/join/1".encodeToByteArray()

        /** Must equal `JOIN_MAX_FRAME_BYTES` in native/iroh-wasm/src/join.rs. */
        const val JOIN_MAX_FRAME_BYTES = 4 * 1024
        const val DIAL_TIMEOUT_MS = 20_000L
        private const val HEX_RADIX = 16
    }
}
