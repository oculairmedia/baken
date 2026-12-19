package ca.oculair.baken.desktop

import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.NoOpChannelTransport
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.desktop.data.DesktopLettaConfigStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

class DesktopConfigBootstrapTest {
    private val a = LettaConfig("a", LettaConfig.Mode.SELF_HOSTED, "iroh://host-a")
    private val b = LettaConfig("b", LettaConfig.Mode.SELF_HOSTED, "iroh://host-b")

    @Test
    fun aSwitchWithdrawsBothBindingsBeforeTransportPublicationAndKeepsOlderGraphsIsolated() = runTest {
        val bootstrap = bootstrap()
        val provider = bootstrap.dataBindings.sessionGraphProvider
        val first = DesktopIrohLink(CountChannel(1))
        val second = DesktopIrohLink(CountChannel(2))
        val generation = bootstrap.generation
        assertTrue(bootstrap.publish(generation, first))
        val retained = bootstrap.dataBindings.sessionGraphFactory.create()
        try {
            val previous = provider.current
            assertEquals(1, previous.agentRepository.countAgents())
            bootstrap.applyConfig(b)
            val pending = provider.current
            assertTrue(previous.isClosed)
            assertNotSame<IChannelTransport?>(first.transport, pending.channelTransport)
            assertFailsWith<IllegalStateException> { pending.agentRepository.countAgents() }
            assertFalse(bootstrap.publish(generation, first))
            assertSame(pending, provider.current)

            assertTrue(bootstrap.publish(bootstrap.generation, second))
            assertTrue(pending.isClosed)
            assertSame<IChannelTransport?>(second.transport, provider.current.channelTransport)
            assertEquals(2, provider.current.agentRepository.countAgents())
            assertEquals(1, retained.agentRepository.countAgents())
        } finally {
            retained.close()
            provider.current.close()
        }
    }

    @Test
    fun returningToTheOriginalConnectionBeforeCompositionStillRejectsBothLatePublishers() = runTest {
        val bootstrap = bootstrap()
        val provider = bootstrap.dataBindings.sessionGraphProvider
        try {
            val original = bootstrap.generation
            val old = DesktopIrohLink(CountChannel(1))
            assertTrue(bootstrap.publish(original, old))
            bootstrap.applyConfig(b)
            val middle = bootstrap.generation
            bootstrap.applyConfig(a)
            val pending = provider.current
            assertFalse(bootstrap.publish(original, old))
            assertFalse(bootstrap.publish(middle, DesktopIrohLink(CountChannel(2))))
            assertSame(pending, provider.current)
            assertFailsWith<IllegalStateException> { pending.agentRepository.countAgents() }

            val fresh = DesktopIrohLink(CountChannel(3))
            assertTrue(bootstrap.publish(bootstrap.generation, fresh))
            val selected = provider.current
            assertFalse(bootstrap.publish(middle, DesktopIrohLink<NoOpChannelTransport>(null)))
            assertFalse(bootstrap.publish(original, old))
            assertTrue(bootstrap.publish(bootstrap.generation, fresh))
            assertSame(selected, provider.current)
            assertEquals(3, selected.agentRepository.countAgents())
        } finally {
            provider.current.close()
        }
    }

    @Test
    fun aCredentialChangeRetiresTheChannelButAnIdOnlyChangeKeepsIt() = runTest {
        val bootstrap = bootstrap()
        val provider = bootstrap.dataBindings.sessionGraphProvider
        try {
            val original = bootstrap.generation
            val link = DesktopIrohLink(CountChannel(1))
            assertTrue(bootstrap.publish(original, link))
            bootstrap.applyConfig(a.copy(id = "renamed"))
            assertEquals(original, bootstrap.generation)
            assertSame<IChannelTransport?>(link.transport, provider.current.channelTransport)
            assertEquals(1, provider.current.agentRepository.countAgents())

            bootstrap.applyConfig(bootstrap.activeConfig.copy(accessToken = "rotated"))
            assertFalse(bootstrap.publish(original, link))
            assertNotSame<IChannelTransport?>(link.transport, provider.current.channelTransport)
            assertFailsWith<IllegalStateException> { provider.current.agentRepository.countAgents() }
        } finally {
            provider.current.close()
        }
    }

    private fun bootstrap(): DesktopConfigBootstrap {
        val settings = InMemorySecureSettingsStore()
        val store = DesktopLettaConfigStore(settings).also { it.save(a) }
        return DesktopConfigBootstrap(settings, store)
    }

    private class CountChannel(private val count: Int) : NoOpChannelTransport() {
        override suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
            check(method == "agent.count")
            return AppServerInboundFrame.AdminRpcResponse(requestId = "count", success = true, result = JsonPrimitive(count))
        }
    }
}
