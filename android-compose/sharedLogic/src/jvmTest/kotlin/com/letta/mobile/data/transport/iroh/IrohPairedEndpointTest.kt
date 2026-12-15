package com.letta.mobile.data.transport.iroh

import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class IrohPairedEndpointTest {
    private val host = "a1".repeat(32)

    @Test
    fun missingAuthenticationDoesNotStartAnotherDial() = runTest {
        var dials = 0
        val channel = IrohChannelTransport(backgroundScope, livenessProbeIntervalMs = 0L, testDialer = {
            dials++
            handle(it)
        })
        try {
            assertNull(channel.withPairedEndpoint<Unit>(host, "agent") { _, _, _, _ -> error("detached") })
            assertEquals(0, dials)
            channel.connect("iroh://$host", "", "device", "test")
            assertNull(channel.withPairedEndpoint<Unit>(host, "agent") { _, _, _, _ -> error("no pairing evidence") })
            assertEquals(1, dials)
        } finally {
            channel.close()
        }
    }

    @Test
    fun authorizationChangeOrNewHandleEndsAnOutstandingBorrowEvenWithTheSameLabel() = runTest {
        val channel = IrohChannelTransport(backgroundScope, livenessProbeIntervalMs = 0L, testDialer = { handle(it) })
        try {
            channel.connect("iroh://$host", "", "device", "test")
            val original = checkNotNull(channel.readyHandle.first())
            for (replaced in listOf(false, true)) {
                val states = MutableStateFlow<IrohConnectionState>(IrohConnectionState.Ready(original))
                val proof = MutableStateFlow<(() -> String?)?>({ host })
                val entered = CompletableDeferred<Unit>()
                val owner = async(start = CoroutineStart.UNDISPATCHED) {
                    channel.whilePaired<Unit>(states, original, host, proof, "agent") { current, result, reaffirm ->
                        assertEquals(placement, result)
                        assertTrue(current())
                        assertTrue(reaffirm())
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
                entered.await()
                if (replaced) states.value = IrohConnectionState.Ready(original.copy(close = {})) else proof.value = null
                assertNull(owner.await())
            }
        } finally {
            channel.close()
        }
    }

    @Test
    fun aChangedPlacementOnTheOriginalHandleBlocksTheBorrowBeforeReading() = runTest {
        val channel = IrohChannelTransport(backgroundScope, livenessProbeIntervalMs = 0L, testDialer = { handle(it) })
        try {
            channel.connect("iroh://$host", "", "device", "test")
            var reads = 0
            val original = checkNotNull(channel.readyHandle.first()).copy(adminRpcCall = { _, _, _ ->
                val value = if (++reads == 1) placement else buildJsonObject { put("node_id", "cd".repeat(32)) }
                AppServerInboundFrame.AdminRpcResponse("request-$reads", true, value)
            })
            val states = MutableStateFlow<IrohConnectionState>(IrohConnectionState.Ready(original))
            val proof = MutableStateFlow<(() -> String?)?>({ host })
            val result = channel.whilePaired(states, original, host, proof, "agent") { _, first, reaffirm ->
                assertEquals(placement, first)
                reaffirm()
            }
            assertEquals(false, result)
            assertEquals(2, reads)
        } finally {
            channel.close()
        }
    }

    @Test
    fun tokenAuthAndMisdirectedTicketsCannotLendTheLocalIdentity() = runTest {
        val channel = IrohChannelTransport(backgroundScope, livenessProbeIntervalMs = 0L, testDialer = { handle(it) })
        try {
            channel.connect("iroh://$host", "", "device", "test")
            val ready = checkNotNull(channel.readyHandle.first())
            val proof = MutableStateFlow<(() -> String?)?>({ host })
            val other = "b2".repeat(32)
            for (denied in listOf(
                ready.copy(config = ready.config.copy(token = "token")),
                ready.copy(config = ready.config.copy(baseShimUrl = "iroh://$other")),
                ready.copy(ticket = other),
                ready.copy(connectionAlive = { false }),
            )) {
                val states = MutableStateFlow<IrohConnectionState>(IrohConnectionState.Ready(denied))
                assertNull(channel.whilePaired<Unit>(states, denied, host, proof, "agent") { _, _, _ -> error("unverified") })
            }
        } finally {
            channel.close()
        }
    }

    @Test
    fun refusalOnTheCapturedPrimaryNeverReachesTheSiblingDial() = runTest {
        val channel = IrohChannelTransport(backgroundScope, livenessProbeIntervalMs = 0L, testDialer = { handle(it) })
        try {
            channel.connect("iroh://$host", "", "device", "test")
            var reads = 0
            val denied = checkNotNull(channel.readyHandle.first()).copy(adminRpcCall = { _, _, _ ->
                reads++
                AppServerInboundFrame.AdminRpcResponse("req", false, error = "permission_denied")
            })
            val states = MutableStateFlow<IrohConnectionState>(IrohConnectionState.Ready(denied))
            val proof = MutableStateFlow<(() -> String?)?>({ host })
            assertNull(channel.whilePaired<Unit>(states, denied, host, proof, "agent") { _, _, _ -> error("unpaired") })
            assertEquals(1, reads)
        } finally {
            channel.close()
        }
    }

    private val placement = buildJsonObject { put("node_id", "ab".repeat(32)) }

    private fun handle(config: IrohConnectConfig) = IrohConnectionHandle(
        config = config,
        ticket = "$host@127.0.0.1:7777",
        sessionId = "same-label",
        connectionAlive = { true },
        adminRpcCall = { method, _, body ->
            assertEquals("node.placement.get", method)
            assertEquals("""{"agent_id":"agent"}""", body)
            AppServerInboundFrame.AdminRpcResponse("req", true, placement)
        },
        close = {},
    )
}
