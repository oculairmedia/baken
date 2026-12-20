package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.PeerAddress
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.appServerAdminRpcParams
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

class PairedPlacementSessionTest {
    @Test
    fun aLaterEpochOnBothHostsCannotInheritAnExplicitChoice() = withPair { source, target ->
        val origin = source.capture()
        val candidate = target.capture()
        val offered = ControlEpoch(2uL, TARGET)
        assertSame(candidate, origin.verifiedHolder(AGENT, candidate, offered, SOURCE))
        source.epoch = 3uL
        target.epoch = 3uL
        assertNull(origin.verifiedHolder(AGENT, candidate, offered, SOURCE))
        assertNull(origin.verifiedHolder(AGENT, candidate, ControlEpoch(3uL, TARGET), TARGET))
    }

    @Test
    fun thePairedDestinationMustConfirmItsOwnCoreAndEpoch() = withPair { source, target ->
        val origin = source.capture()
        val candidate = target.capture()
        target.afterReply = { assertEquals(1, source.calls, "one initial source read") }
        assertSame(candidate, origin.verifiedHolder(AGENT, candidate))
        target.afterReply = {}
        assertEquals(target.endpoint, candidate.endpoint)
        assertEquals(2, source.calls, "one confirmation after the candidate replied")
        assertEquals(1, target.calls)
        assertEquals(1, source.dials)

        target.epoch = 3uL
        assertNull(origin.verifiedHolder(AGENT, candidate))
        target.epoch = 2uL
        target.context = target.context.copy(authorizedConversationIds = setOf("conv"))
        assertNull(origin.verifiedHolder(AGENT, candidate))
        assertEquals(4, source.calls, "no confirmation after an epoch mismatch or denial")
        assertEquals(3, target.calls)
        assertEquals(1, target.dials)
    }

    @Test
    fun denyingTheSourceStopsBeforeTheCandidateIsAsked() = withPair { source, target ->
        source.context = source.context.copy(grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ))
        assertNull(source.capture().verifiedHolder(AGENT, target.capture()))
        assertEquals(1, source.calls)
        assertEquals(0, target.calls)
    }

    @Test
    fun aReplacementWithTheSameEndpointAndLabelCannotInheritTheLookup() = withPair { source, target ->
        target.afterReply = { source.reconnect() }
        assertReplacementRefused(source, target, replaced = source)
    }

    @Test
    fun sourceLosingItsGrantWhileTheCandidateAnswersInvalidatesTheRedirect() = withPair { source, target ->
        val origin = source.capture()
        val candidate = target.capture()
        target.afterReply = { source.context = source.context.copy(grantedCapabilities = emptySet()) }

        assertNull(origin.verifiedHolder(AGENT, candidate))
        assertEquals(2, source.calls)
        assertEquals(1, target.calls)
        assertEquals(1, source.dials)
        assertEquals(1, target.dials)
    }

    @Test
    fun aDifferentSourceCoreOnTheSameSessionCannotConfirmTheRedirect() = withPair { source, target ->
        target.afterReply = { source.core = "03".repeat(32) }

        assertNull(source.capture().verifiedHolder(AGENT, target.capture()))
        assertEquals(2, source.calls)
        assertEquals(1, source.dials)
        assertEquals(1, target.calls)
    }

    @Test
    fun aCandidateReplacedDuringSourceConfirmationCannotInheritTheLookup() = withPair { source, target ->
        source.afterReply = { if (source.calls == 2) target.reconnect() }
        assertReplacementRefused(source, target, replaced = target)
        assertEquals(2, source.calls)
    }

    private suspend fun assertReplacementRefused(source: Host, target: Host, replaced: Host) {
        val origin = source.capture()
        val candidate = target.capture()
        val retired = if (replaced === source) origin else candidate
        assertNull(origin.verifiedHolder(AGENT, candidate))
        assertFalse(retired.isCurrent())
        assertEquals(2, replaced.dials)
        assertEquals(1, target.calls)
    }

    @Test
    fun losingTheDestinationDuringTheSourceCallDoesNotRedialIt() = withPair { source, target ->
        source.afterReply = { target.transport.disconnect() }
        assertNull(source.capture().verifiedHolder(AGENT, target.capture()))
        assertNull(PairedPlacementSession.capture(target.transport, target.endpoint))
        assertEquals(0, target.calls)
        assertEquals(1, target.dials)
    }

    @Test
    fun ticketOverridesAndRepeatedEndpointsCannotProveAnotherCore() = withPair { source, target ->
        val origin = source.capture()
        assertNull(origin.verifiedHolder(AGENT, origin))
        assertNull(PairedPlacementSession.capture(source.transport, target.endpoint))
        target.ticket = source.ticket
        target.reconnect()
        assertNull(PairedPlacementSession.capture(target.transport, target.endpoint))
        assertNull(PairedPlacementSession.capture(target.transport, source.endpoint))
        assertEquals(0, source.calls + target.calls)
    }

    @Test
    fun transportFailureIsInconclusiveAndCancellationPropagates() = withPair { source, target ->
        val origin = source.capture()
        val candidate = target.capture()
        source.afterReply = { error("stream reset") }
        assertNull(origin.verifiedHolder(AGENT, candidate))
        source.afterReply = { throw CancellationException("lookup cancelled") }
        assertFailsWith<CancellationException> { origin.verifiedHolder(AGENT, candidate) }
        assertEquals(0, target.calls)
        assertEquals(1, source.dials)
    }

    private fun withPair(check: suspend (Host, Host) -> Unit) = runTest {
        val source = Host(this, HostId("a1".repeat(32)), SOURCE)
        val target = Host(this, HostId("b2".repeat(32)), TARGET)
        try {
            source.connect()
            target.connect()
            check(source, target)
        } finally {
            source.transport.close()
            target.transport.close()
        }
    }

    /** Real supervisor, control router and grant checks, with in-memory dials and synthetic placement records. */
    private class Host(scope: TestScope, val endpoint: HostId, var core: String) : CoreNodeHandle by unused() {
        override val isRunning = true
        var epoch = 2uL
        var context = AdminRpcRequestContext(
            authenticated = true,
            authenticatedEndpointId = "paired-device",
            pairedDevice = true,
            grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
        )
        var calls = 0
        var dials = 0
        var afterReply: suspend () -> Unit = {}
        var ticket = "${endpoint.value}@127.0.0.1:7777"
        private val router = AdminRpcRouter().also {
            NodeControlMethods(scope.backgroundScope, { this }) { error("read only") }.install(it)
        }
        val transport = IrohChannelTransport(
            scope = scope.backgroundScope,
            livenessProbeIntervalMs = 0L,
            testDialer = { config ->
                dials++
                IrohConnectionHandle(
                    config = config,
                    ticket = ticket,
                    sessionId = "same-label",
                    adminRpcCall = ::rpc,
                    connectionAlive = { true },
                    close = {},
                )
            },
        )

        suspend fun connect() = transport.connect("iroh://${endpoint.value}", "", "device", "test")

        suspend fun reconnect() {
            transport.disconnect()
            connect()
        }

        suspend fun capture() = checkNotNull(PairedPlacementSession.capture(transport, endpoint))

        override suspend fun address() = PeerAddress(core, emptyList(), null)

        override suspend fun placement(agent: AgentId): PlacementStatus {
            val gate = if (core == TARGET) "active" else "not_holder"
            return PlacementStatus(agent.value, TARGET, epoch, TARGET, "active", null, gate, 1uL)
        }

        private suspend fun rpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
            calls++
            val params = appServerAdminRpcParams(path, body)
            assertEquals("node.placement.get", method)
            assertEquals(Json.encodeToJsonElement(AgentRequest(AGENT.value)), params)
            val wire = router.dispatch(AdminRpcInvocation("probe", method, params, context))
            afterReply()
            return AppServerProtocol.decodeFrame(wire, AppServerChannel.Control).frame as AppServerInboundFrame.AdminRpcResponse
        }
    }

    private companion object {
        val AGENT = AgentId("scratch-agent")
        val SOURCE = "01".repeat(32)
        val TARGET = "02".repeat(32)

        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}
