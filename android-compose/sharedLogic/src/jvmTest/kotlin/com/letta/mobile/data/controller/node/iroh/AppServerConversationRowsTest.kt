package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.appserver.AppServerRequestFailedException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppServerConversationRowsTest {
    /**
     * 250 rows ui-msg-250 (newest) .. ui-msg-1, served by `before` cursor and `limit`. Like the App
     * Server, it never answers a window over its wire budget: one holding an [oversized] row and
     * more than [oversizedFitsWith] rows in all.
     */
    private class History(
        private val oversized: Set<Int> = emptySet(),
        private val oversizedFitsWith: Int = 1,
        private val disconnectsAt: Int? = null,
    ) : AppServerClient {
        override val events: Flow<AppServerReceivedFrame> = MutableSharedFlow()
        val limits = mutableListOf<Int>()

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unused")
        override suspend fun input(command: AppServerCommand.Input) = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse) = error("unused")
        override suspend fun conversationMessagesList(command: AppServerCommand.ConversationMessagesList): AppServerInboundFrame.ConversationMessagesListResponse {
            val limit = command.query?.get("limit")?.jsonPrimitive?.contentOrNull?.toInt() ?: 100
            val before = command.query?.get("before")?.jsonPrimitive?.contentOrNull?.removePrefix("ui-msg-")?.toInt() ?: 251
            limits += limit
            val ids = (before - 1 downTo maxOf(1, before - limit))
            val overBudget = ids.any { it in oversized } && ids.count() > oversizedFitsWith
            if (disconnectsAt in ids) throw AppServerRequestFailedException(IllegalStateException("transport disconnected"))
            if (overBudget) awaitCancellation()
            val rows = ids.map { buildJsonObject { put("id", "ui-msg-$it"); put("message_type", "assistant_message"); put("content", "x") } }
            return AppServerInboundFrame.ConversationMessagesListResponse(command.requestId, true, JsonArray(rows))
        }
    }

    @Test
    fun pagesBackByCursorAndCapsTheLastPageAtTheLimit() = runTest {
        val client = History()

        val rows = AppServerConversationRows(client).newestRows("c", 230)

        assertEquals(230, rows.size)
        assertEquals("ui-msg-250", rows.first().getValue("id").jsonPrimitive.content)
        assertEquals(List(11) { 20 } + 10, client.limits)
    }

    @Test
    fun stopsAtAShortPage() = runTest {
        val client = History()

        val rows = AppServerConversationRows(client).newestRows("c", 1_000)

        assertEquals(250, rows.size)
        assertEquals(13, client.limits.size)
    }

    @Test
    fun halvesAWindowTheHostDropsAndWalksPastIt() = runTest {
        val client = History(oversized = setOf(235), oversizedFitsWith = 4)

        val rows = AppServerConversationRows(client, budget = 1.minutes, timeSource = testScheduler.timeSource).newestRows("c", 60)

        assertEquals((250 downTo 191).map { "ui-msg-$it" }, rows.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(listOf(20, 10), client.limits.take(2))
    }

    @Test
    fun aRowTooLargeAloneEndsTheWalkWithTheNewerRows() = runTest {
        val client = History(oversized = setOf(245), oversizedFitsWith = 0)

        val rows = AppServerConversationRows(client, budget = 1.minutes, timeSource = testScheduler.timeSource).newestRows("c", 100)

        assertEquals((250 downTo 246).map { "ui-msg-$it" }, rows.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(1, client.limits.last())
    }

    @Test
    fun aHostThatNeverAnswersIsLeftWithinTheBudget() = runTest {
        val client = History(oversized = (1..250).toSet(), oversizedFitsWith = 0)
        val started = testScheduler.currentTime

        val rows = AppServerConversationRows(client, timeSource = testScheduler.timeSource).newestRows("c", 500)

        assertEquals(emptyList(), rows)
        assertTrue(testScheduler.currentTime - started <= AppServerConversationRows.WALK_BUDGET.inWholeMilliseconds)
    }

    @Test
    fun aDisconnectEndsTheWalkWithTheNewerRows() = runTest {
        val client = History(disconnectsAt = 225)

        val rows = AppServerConversationRows(client, timeSource = testScheduler.timeSource).newestRows("c", 100)

        assertEquals((250 downTo 231).map { "ui-msg-$it" }, rows.map { it.getValue("id").jsonPrimitive.content })
        assertEquals(listOf(20, 20), client.limits)
    }

    @Test
    fun lateBoundSourceServesNothingBeforeBind() = runTest {
        assertEquals(emptyList(), LateBoundConversationRows().newestRows("c", 10))
    }
}
