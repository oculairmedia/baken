package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.runtime.RunId
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class AttachedHolderStopTest {
    @Test fun attachedReportAndAbortUseHolderOnly() = runTest {
        val calls = mutableListOf<String>()
        fun tap(name: String) = ChannelTurnEventTap({ error("no frames") }, { _, _, _ -> calls.add(name) })
        fun transport(source: RuntimeTurnEventSource) = Proxy.newProxyInstance(
            IChannelTransport::class.java.classLoader, arrayOf(IChannelTransport::class.java),
        ) { _, method, _ -> if (method.name == "getActiveTurnEvents") source else error(method.name) } as IChannelTransport
        val primary = tap("primary")
        val holder = tap("holder")
        val feeds = AttachedFeeds(transport(primary), primary)
        val key = AgentId("agent-a") to ConversationId("conversation-a")
        val run = RunId("run-a")
        val record = HostTurnRecord(key.first, key.second, RunId("turn-a"), run, HostTurnState.Open)
        val reports = mutableListOf<HostTurnRecord>()
        feeds.observeHostTurns { reports.add(it) }
        suspend fun stop(token: RunId) = feeds.abortExact(key.first, ca.oculair.baken.runtime.ConversationId(key.second.value), token)
        var captured = run
        feeds.whileAttached(key, transport(holder), stop = {
            holder.abortExact(it.agentId, ca.oculair.baken.runtime.ConversationId(it.conversationId.value), it.serverRunId)
        }) {
            holder.reportHostTurns(listOf(record))
            captured = reports.single().serverRunId
            assertEquals(record, reports.single().copy(logicalRunId = record.logicalRunId, serverRunId = run))
            assertTrue(stop(captured))
        }
        assertFalse(stop(captured))
        feeds.whileAttached(key, transport(holder), stop = { calls.add("replacement") }) {
            holder.reportHostTurns(listOf(record))
            assertFalse(stop(captured))
        }
        assertEquals(listOf("holder"), calls)
    }
}
