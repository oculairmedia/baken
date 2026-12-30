package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.data.presence.ActiveTurnSession
import ca.oculair.baken.data.presence.identity
import ca.oculair.baken.data.session.graph.abortSessionTurn
import ca.oculair.baken.data.session.graph.bindSessionTurns
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertNotNull
import ca.oculair.baken.data.presence.ActiveTurnPhase
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFailsWith

class AttachedHolderStopTest {
    @Test fun attachedReportAndAbortUseHolderOnly() = runTest { assertReattach(backgroundScope, cancel = false) }

    @Test fun cancelledAttachmentRetiresOpenTurn() = runTest { assertReattach(backgroundScope, cancel = true) }

    @Test
    fun holderCallbackPausedAfterRouteCheckCannotSurviveDetach() = runTest {
        val primary = ChannelTurnEventTap({ error("no frames") }, { _, _, _ -> false })
        val holder = ChannelTurnEventTap({ error("no frames") }, { _, _, _ -> true })
        val checked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val feeds = AttachedFeeds(turnTransport(primary), primary) {
            checked.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }
        val key = AgentId("agent-a") to ConversationId("conversation-a")
        val run = RunId("run-a")
        val record = HostTurnRecord(key.first, key.second, run, run, HostTurnState.Open)
        val session = ActiveTurnSession(backgroundScope)
        val unbind = bindSessionTurns(session, feeds)
        val reports = mutableListOf<HostTurnRecord>()
        feeds.observeHostTurns { reports.add(it) }
        lateinit var callback: Thread
        val detach = thread {
            runBlocking {
                feeds.whileAttached(key, turnTransport(holder), stop = { true }) {
                    callback = thread { holder.reportHostTurns(listOf(record)) }
                    check(checked.await(5, TimeUnit.SECONDS))
                }
            }
        }
        try {
            assertTrue(checked.await(5, TimeUnit.SECONDS))
            awaitDetachAttempt(detach)
        } finally {
            resume.countDown()
        }
        detach.join(5000)
        callback.join(5000)
        assertFalse(callback.isAlive)
        assertFalse(detach.isAlive)
        assertEquals(listOf(HostTurnState.Open, HostTurnState.Unobserved), reports.map { it.state })
        assertEquals(ActiveTurnPhase.Idle, session.owner(key.second, key.first).state.value.phase)
        val token = reports.first().serverRunId
        assertFalse(feeds.abortExact(key.first, ca.oculair.baken.runtime.ConversationId(key.second.value), token))
        unbind()
        session.close()
    }

    private fun awaitDetachAttempt(detach: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (detach.isAlive && detach.state != Thread.State.BLOCKED) {
            check(System.nanoTime() < deadline) { "Detach did not reach the route lock" }
            Thread.yield()
        }
    }

    private fun turnTransport(source: RuntimeTurnEventSource) = Proxy.newProxyInstance(
        IChannelTransport::class.java.classLoader, arrayOf(IChannelTransport::class.java),
    ) { _, method, _ -> if (method.name == "getActiveTurnEvents") source else error(method.name) } as IChannelTransport

    private suspend fun assertReattach(scope: CoroutineScope, cancel: Boolean) {
        val calls = mutableListOf<String>()
        fun tap(name: String) = ChannelTurnEventTap({ error("no frames") }, { _, _, _ -> calls.add(name) })
        val primary = tap("primary")
        val holder = tap("holder")
        val feeds = AttachedFeeds(turnTransport(primary), primary)
        val key = AgentId("agent-a") to ConversationId("conversation-a")
        val run = RunId("run-a")
        val record = HostTurnRecord(key.first, key.second, RunId("turn-a"), run, HostTurnState.Open)
        val session = ActiveTurnSession(scope)
        val unbind = bindSessionTurns(session, feeds)
        val reports = mutableListOf<HostTurnRecord>()
        feeds.observeHostTurns { reports.add(it) }
        suspend fun stop(token: RunId) = feeds.abortExact(key.first, ca.oculair.baken.runtime.ConversationId(key.second.value), token)
        var captured = run
        holder.reportHostTurns(listOf(record))
        suspend fun attach() {
            feeds.whileAttached(key, turnTransport(holder), stop = {
                holder.abortExact(it.agentId, ca.oculair.baken.runtime.ConversationId(it.conversationId.value), it.serverRunId)
            }) {
                captured = reports.single().serverRunId
                assertEquals(record, reports.single().copy(logicalRunId = record.logicalRunId, serverRunId = run))
                assertTrue(stop(captured))
                if (cancel) throw CancellationException("attachment cancelled")
            }
        }
        if (cancel) assertFailsWith<CancellationException> { attach() } else attach()
        assertFalse(stop(captured))
        assertEquals(HostTurnState.Unobserved, reports.last().state)
        feeds.whileAttached(key, turnTransport(holder), stop = { calls.add("replacement") }) {
            holder.reportHostTurns(listOf(record))
            assertFalse(stop(captured))
            val running = assertNotNull(session.owner(key.second, key.first).state.value.identity())
            assertEquals(reports.last().serverRunId.value, session.serverRunId(key.second, running))
            assertTrue(abortSessionTurn(session, feeds, key.first, key.second, running))
        }
        assertEquals(listOf("holder", "replacement"), calls)
        unbind()
        session.close()
    }
}
