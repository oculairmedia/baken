package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.runtime.TurnInputAcknowledgement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlin.test.assertFailsWith
import kotlin.time.TimeSource

internal class JoinedChatWholePathTest {
    @Test
    fun growingReplyReachesBothCursors() = wholePath {
        val phone = viewer("phone")
        online {
            begin()
            val partial = waitPage { it.assistant() == "Hello " }
            val tablet = viewer("tablet")
            assertEquals(partial, phone.receiveThrough(partial.last().seq))
            release()
            val final = completed()
            assertEquals(final, phone.receiveFrom(partial, final.last().seq))
            assertEquals(final, tablet.receiveFrom(partial, final.last().seq))
        }
    }

    @Test
    fun reconnectDoesNotResubmit() = wholePath {
        queueOffline()
        online { completed() }
        assertEquals(listOf("client"), submissions())
    }

    @Test
    fun feedReopensMidAnswer() = wholePath {
        online { begin(); waitPage { it.assistant() == "Hello " } }
        reopenFeed()
        online { release(); completed() }
    }

    @Test
    fun holderReopensMidAnswer() = wholePath {
        online { begin(); waitPage { it.assistant() == "Hello " } }
        reopenHolder()
        online {
            val rows = waitPage { it.any { row -> row.kind == CLOSED } }
            assertEquals("false", rows.single { it.kind == CLOSED }.field("terminal_observed"))
            assertFalse(rows.any { it.field("message_type") == "stop_reason" })
            assertEquals(listOf("client"), submissions())
        }
    }

    @Test
    fun answerOutlivesAskLimit() = wholePath(askLimit = SHORT_ASK_MS) {
        online {
            begin()
            waitPage { it.assistant() == "Hello " }
            awaitState { heldForAskLimit() }
            release()
            completed()
        }
    }

    @Test
    fun parallelAgentsAndBusyRetry() = wholePath(agents = listOf("a", "b")) {
        hold()
        online {
            coroutineScope {
                val first = async { send() }
                val other = async { send("b", "other") }
                assertTrue(first.await().accepted)
                assertTrue(other.await().accepted)
            }
            waitPage { it.assistant() == "Hello " }
            waitPage("b") { it.assistant() == "Hello " }
            assertBusy(send(client = "retry"))
            release()
            completed()
            completed("b", "other")
            awaitState { records.pendingKeys().isEmpty() }
            assertTrue(send(client = "retry").accepted)
            waitPage { it.count { row -> row.kind == CLOSED } == 2 }
            assertEquals(listOf("client", "other", "retry"), submissions().sorted())
        }
    }

    @Test
    fun moveWaitsForServerCommit() = wholePath {
        queueOffline()
        coroutineScope {
            val move = async { runInterruptible(Dispatchers.IO) { checkpoint() } }
            awaitMoveFence()
            assertFalse(move.isCompleted)
            online { completed(); move.await() }
        }
    }

    @Test
    fun unavailableStorageRefusesMove() = wholePath {
        queueOffline()
        disableFeedStorage()
        online {
            val error = assertFailsWith<IllegalStateException> {
                withTimeout(MOVE_LIMIT_MS) { runInterruptible(Dispatchers.IO) { checkpoint() } }
            }
            val copy = ca.oculair.baken.data.controller.node.iroh.feed.notice.HolderHistoryText()
            assertEquals(copy.text("wait"), error.message)
            assertTrue(send(client = "retry").accepted)
        }
        reopenFeed()
        online {
            val rows = waitPage { it.count { row -> row.kind == CLOSED } == 2 }
            val userIds = rows.filter { it.field("message_type") == "user_message" }.map { it.field("id") }
            assertEquals(listOf("cm-user-client", "cm-user-retry"), userIds)
            assertEquals(2, rows.count { it.field("message_type") == "stop_reason" })
            assertEquals(listOf("client", "retry"), submissions())
            awaitState { records.pendingKeys().isEmpty() }
        }
    }

    @Test
    fun steadyCommitsExtendMoveWait() = wholePath {
        queueOffline()
        paceRecords = true
        coroutineScope {
            val started = TimeSource.Monotonic.markNow()
            val move = async { runInterruptible(Dispatchers.IO) { checkpoint() } }
            awaitMoveFence()
            online { completed(); move.await() }
            assertTrue(started.elapsedNow().inWholeMilliseconds > TEST_COMMIT_IDLE_MS)
        }
    }

    @Test
    fun localTurnFollowsMovedHistory() = wholePath {
        queueOffline()
        online { completed(); runInterruptible(Dispatchers.IO) { checkpoint() } }
        appendLocalTurn()
        assertEquals(listOf("cm-user-client", "cm-user-local"), page().filter { it.field("message_type") == "user_message" }
            .map { it.field("id") })
        assertEquals(2, page().count { it.kind == CLOSED })
    }
}

private fun assertBusy(reply: TurnInputAcknowledgement) {
    assertFalse(reply.accepted)
    assertEquals("busy", reply.error)
}

internal fun List<FeedDelta>.assistant() = filter { it.field("message_type") == "assistant_message" }
    .joinToString("") { it.field("content").orEmpty() }

private const val MOVE_LIMIT_MS = 4_000L
internal const val SHORT_ASK_MS = 1_000L
