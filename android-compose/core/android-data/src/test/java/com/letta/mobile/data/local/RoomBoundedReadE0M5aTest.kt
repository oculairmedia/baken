package com.letta.mobile.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.RuntimeEventDraft
import com.letta.mobile.runtime.RuntimeEventEnvelope
import com.letta.mobile.runtime.RuntimeEventOffset
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeEventSource
import com.letta.mobile.runtime.RuntimeId
import java.nio.charset.StandardCharsets.UTF_8
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Fail-on-revert tests for the bounded Room read path introduced for
 * `letta-mobile-e0m5a` (bound Room reads and externalize heavy payloads).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("integration")
class RoomBoundedReadE0M5aTest {
    private var database: LettaDatabase? = null

    @After
    fun tearDown() {
        database?.close()
        database = null
    }

    @Test
    fun `metadata reads exclude heavy payload and payload reads use bounded slices`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val outbox = RoomRuntimeEventOutbox(database = db)
        val text = "pre-" + "🙂".repeat(80_000) + "-post"
        val appended = outbox.append(draftWithPayload(text))

        factory.recorded.clear()
        val received = outbox.events(RuntimeEventOffset(0)).take(1).toList().single()
        assertEquals(appended, received)

        val calls = factory.snapshot().selectCalls
        val metadataCalls = calls.filter { call ->
            call.sql.contains("FROM runtime_events", ignoreCase = true) &&
                call.sql.contains("payloadLength", ignoreCase = true)
        }
        assertEquals(1, metadataCalls.size)
        metadataCalls.forEach { call ->
            val projection = call.sql.substring(0, call.sql.indexOf(" FROM ", ignoreCase = true))
            assertTrue(projection.contains("length(payloadJson)", ignoreCase = true))
            assertFalse(
                "metadata read projected heavy payload: ${call.sql}",
                projection.split(',').any { it.trim().equals("payloadJson", ignoreCase = true) },
            )
            assertFalse("metadata read must not slice payload: ${call.sql}", projection.contains("substr(", ignoreCase = true))
        }

        val sliceCalls = calls.filter { it.sql.contains("substr(CAST(payloadJson AS BLOB)", ignoreCase = true) }
        val payloadJson = db.runtimeEventDao().payloadFor(appended.offset.value)
        assertNotNull(payloadJson)
        val payloadBytes = payloadJson!!.toByteArray(UTF_8)
        assertEquals(payloadBytes.size, payloadJson.toByteArray(UTF_8).size)

        // payloadFor reads UTF-8 bytes, not characters: the emoji payload crosses
        // chunk boundaries and verifies the exact 262144-byte SQL slice contract.
        val chunkSize = 262_144
        val expectedStarts = generateSequence(1) { start ->
            (start + chunkSize).takeIf { it <= payloadBytes.size }
        }.toList() + (payloadBytes.size + 1)
        // readPayloadBytes makes one final scoped query to observe the empty
        // terminator after all full/partial chunks have been joined.
        assertEquals((payloadBytes.size + chunkSize - 1) / chunkSize + 1, sliceCalls.size)
        assertEquals(expectedStarts.map(Int::toLong), sliceCalls.map { it.bindings[0] })
        assertTrue(sliceCalls.all { it.bindings.size == 2 && it.bindings[1] == appended.offset.value })
        assertTrue(sliceCalls.all { it.sql.contains(", 262144)", ignoreCase = false) })
    }

    @Test
    fun `events flow drains N rows in O pages of metadata SELECTs`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val outbox = RoomRuntimeEventOutbox(database = db)
        val n = 600
        repeat(n) { index -> outbox.append(draft("local-$index")) }

        factory.recorded.clear()
        val received = collectAll(n, outbox)
        assertEquals(n, received.size)

        val recorded = factory.snapshot()
        val pageMetaSelects = recorded.selects.count { sql ->
            sql.contains("runtime_events") &&
                sql.contains("eventOffset", ignoreCase = false) &&
                sql.contains("payloadLength", ignoreCase = false)
        }
        val expectedPages = (n + RuntimeEventDao.DEFAULT_PAGE_LIMIT - 1) / RuntimeEventDao.DEFAULT_PAGE_LIMIT
        assertEquals(
            "events() must page through backlog in O(pages) SELECTs, not O(N^2); got $pageMetaSelects pages",
            expectedPages,
            pageMetaSelects,
        )
    }

    @Test
    fun `re-subscribing to events flow replays nothing prior to the cursor`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val outbox = RoomRuntimeEventOutbox(database = db)
        outbox.append(draft("a"))
        outbox.append(draft("b"))

        val all = collectAll(2, outbox)
        val consumedCursor = all.last().offset

        factory.recorded.clear()
        val next = outbox.append(draft("c"))
        val replay = collectAll(1, outbox, afterOffset = consumedCursor)
        assertEquals(listOf(next), replay)
    }

    @Test
    fun `over CursorWindow payload unsafe query fails and bounded replay recovers content`() = runTest {
        val db = openInMemory(recordingFactory())
        val outbox = RoomRuntimeEventOutbox(database = db)
        val text = "start-" + "x".repeat(4 * 1024 * 1024) + "-end"
        val appended = outbox.append(draftWithPayload(text))

        val unsafeFailure = runCatching {
            db.openHelper.readableDatabase.query(
                "SELECT payloadJson FROM runtime_events WHERE eventOffset = ${appended.offset.value}",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getString(0)
            }
        }.exceptionOrNull()

        // Robolectric versions without native CursorWindow enforcement cannot
        // demonstrate this platform failure. Do not treat their pass as proof.
        assumeTrue(
            "Native SQLite/CursorWindow did not reject the 4 MiB unsafe row; regression proof unavailable on this Robolectric runtime",
            unsafeFailure != null,
        )
        assertTrue(
            "unsafe full-row query must fail through CursorWindow, got $unsafeFailure",
            unsafeFailure!!.causeChain().any { it.javaClass.name.contains("CursorWindow") || it.message.orEmpty().contains("CursorWindow") },
        )

        val replayed = outbox.events(RuntimeEventOffset(0)).take(1).toList().single()
        val replayedText = (replayed.payload as RuntimeEventPayload.LocalUserAppend).text
        assertEquals(text, replayedText)
        assertEquals(appended, replayed)
    }

    private fun openInMemory(factory: RecordingSqliteFactory): LettaDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, LettaDatabase::class.java)
            .allowMainThreadQueries()
            .openHelperFactory(factory)
            .build()
        database = db
        return db
    }

    private suspend fun collectAll(
        count: Int,
        outbox: RoomRuntimeEventOutbox,
        afterOffset: RuntimeEventOffset = RuntimeEventOffset(0),
    ): List<RuntimeEventEnvelope> = outbox.events(afterOffset).take(count).toList()

    private fun draft(suffix: String): RuntimeEventDraft = draftWithPayload(
        payloadText = "hello-$suffix",
        suffix = 0,
    )

    private fun draftWithPayload(payloadText: String, suffix: Int = 0): RuntimeEventDraft = RuntimeEventDraft(
        backendId = BackendId("backend-1"),
        runtimeId = RuntimeId("runtime-1"),
        agentId = AgentId("agent-1"),
        conversationId = ConversationId("conversation-1"),
        source = RuntimeEventSource.LocalUser,
        payload = RuntimeEventPayload.LocalUserAppend(
            localMessageId = "local-$suffix",
            text = payloadText,
        ),
    )

    private fun Throwable.causeChain(): Sequence<Throwable> = generateSequence(this) { it.cause }
}
