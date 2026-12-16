package com.letta.mobile.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.letta.mobile.runtime.MemFsMetadata
import com.letta.mobile.runtime.MemFsOperation
import com.letta.mobile.runtime.MemFsPath
import kotlinx.collections.immutable.toImmutableList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Fail-on-revert tests for the metadata-only DAO projections
 * (letta-mobile-e0m5a).
 *
 * Pins the load-bearing invariant: the cursor / list / scan queries MUST
 * NOT project the unbounded columns:
 *   - `memfs_files.content` (file body, unbounded)
 *   - `agents.tagsJson` (unbounded JSON array)
 *   - `agents.metadataJson` (unbounded JSON map)
 *   - `conversations.summary` (unbounded user text)
 *   - `conversations.inContextMessageIdsJson` (unbounded JSON)
 *   - `conversations.isolatedBlockIdsJson` (unbounded JSON)
 *
 * If anyone reverts a list query to `SELECT *` — or sneaks the heavy
 * columns into the projection — these tests fail loudly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@Tag("integration")
class MetadataProjectionE0M5aTest {
    private var database: LettaDatabase? = null

    @After
    fun tearDown() {
        database?.close()
        database = null
    }

    @Test
    fun `MemFsDao pageCommitsAfter projects metadata only`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        // Seed a memfs write so the projection is exercised.
        val store = RoomMemFsStore(database = db)
        store.write(
            com.letta.mobile.runtime.MemFsWriteCommand(
                path = MemFsPath("/memory/core.md"),
                content = "x".repeat(2048),
                metadata = MemFsMetadata(mimeType = "text/markdown"),
            ),
        )
        factory.recorded.clear()

        db.memFsDao().pageCommitsAfter(afterRevision = 0, limit = 16)

        val recorded = factory.snapshot()
        val commitSelects = recorded.selects.filter {
            it.contains("memfs_commits", ignoreCase = false)
        }
        assertTrue("expected at least one memfs_commits SELECT", commitSelects.isNotEmpty())
        commitSelects.forEach { sql ->
            assertEquals(
                "memfs_commits SELECT must not project memfs_files.content: $sql",
                0,
                recorded.countProjectionsOfColumn("content").let { projected ->
                    if (sql.contains("memfs_files.content", ignoreCase = true)) 1 else 0
                },
            )
            // The metadata-only projection must NOT include the heavy `content` column.
            val projectionEnd = sql.indexOf(" FROM ", ignoreCase = false)
                .takeIf { it > 0 } ?: 0
            val projection = sql.substring(0, projectionEnd)
            val tokens = projection.split(',').map { it.trim() }
            tokens.forEach { token ->
                assertNotEquals(
                    "memfs_commits SELECT projection must not include 'content': $sql",
                    "content",
                    token,
                )
            }
        }
    }

    @Test
    fun `MemFsDao list-shape queries never join memfs_files content`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val store = RoomMemFsStore(database = db)
        store.write(
            com.letta.mobile.runtime.MemFsWriteCommand(
                path = MemFsPath("/memory/core.md"),
                content = "hello",
                metadata = MemFsMetadata(mimeType = "text/markdown"),
            ),
        )
        factory.recorded.clear()

        // Drain the commits flow a little — every emitted commit must
        // come from the bounded projection, never from a SELECT that joins
        // memfs_files content.
        val job = kotlinx.coroutines.GlobalScope
        // We use first() under runTest; the flow may already be drained by
        // the write above so we re-query instead.
        db.memFsDao().pageCommitsAfter(afterRevision = 0, limit = 16)

        val recorded = factory.snapshot()
        recorded.selects.forEach { sql ->
            // The list-shape SELECT must target memfs_commits only and must
            // not JOIN or project memfs_files.content.
            if (sql.contains("memfs_commits", ignoreCase = false)) {
                assertEquals(
                    "memfs_commits SELECT must not include memfs_files.content: $sql",
                    false,
                    sql.contains("memfs_files.content", ignoreCase = true) ||
                        sql.contains("memfs_files", ignoreCase = true),
                )
            }
        }
    }

    @Test
    fun `ConversationDao meta projection omits summary and JSON columns`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        db.conversationDao().replaceForAgent(
            agentId = "agent-1",
            conversations = listOf(
                ConversationEntity.fromConversation(
                    conversation = com.letta.mobile.data.model.Conversation(
                        id = com.letta.mobile.data.model.ConversationId("conversation-1"),
                        agentId = com.letta.mobile.data.model.AgentId("agent-1"),
                        summary = "x".repeat(2048),
                        inContextMessageIds = (1..200).map { "msg-$it" },
                        isolatedBlockIds = (1..50).map { "block-$it" },
                    ),
                    cachedAtEpochMs = 1L,
                ),
            ),
            refreshedAtMillis = 2L,
        )

        db.conversationDao().getAllOnceMeta()
        db.conversationDao().getForAgentOnceMeta("agent-1")

        val recorded = factory.snapshot()
        val conversationSelects = recorded.selects.filter {
            it.contains("conversations", ignoreCase = false) &&
                !it.contains("conversation_refresh_state", ignoreCase = false)
        }
        assertTrue("expected at least one conversations SELECT", conversationSelects.isNotEmpty())
        conversationSelects.forEach { sql ->
            listOf("summary", "inContextMessageIdsJson", "isolatedBlockIdsJson").forEach { heavyColumn ->
                assertEquals(
                    "conversations meta SELECT must not project $heavyColumn: $sql",
                    0,
                    recorded.countProjectionsOfColumn(heavyColumn).let { projected ->
                        val projectionEnd = sql.indexOf(" FROM ", ignoreCase = false)
                            .takeIf { it > 0 } ?: return@let 0
                        val projection = sql.substring(0, projectionEnd)
                        projection.split(',').count { it.trim().equals(heavyColumn, ignoreCase = false) }
                    },
                )
            }
        }
    }

    @Test
    fun `AgentDao meta projection omits tags and metadata JSON`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        db.agentDao().upsert(
            AgentEntity.fromAgent(
                com.letta.mobile.data.model.Agent(
                    id = com.letta.mobile.data.model.AgentId("agent-1"),
                    name = "Agent",
                    tags = (1..200).map { "tag-$it" }.toImmutableList(),
                    metadata = (1..200).associate { "k-$it" to kotlinx.serialization.json.JsonPrimitive("v-$it") },
                ),
            ),
        )
        factory.recorded.clear()

        db.agentDao().getAllOnceMeta()

        val recorded = factory.snapshot()
        val agentSelects = recorded.selects.filter {
            it.contains("agents", ignoreCase = false) && !it.contains("agents`", ignoreCase = false)
        }
        assertTrue("expected at least one agents SELECT", agentSelects.isNotEmpty())
        agentSelects.forEach { sql ->
            listOf("description", "tagsJson", "metadataJson").forEach { heavyColumn ->
                val projectionEnd = sql.indexOf(" FROM ", ignoreCase = false)
                    .takeIf { it > 0 } ?: return@forEach
                val projection = sql.substring(0, projectionEnd)
                val tokenCount = projection.split(',').count {
                    it.trim().equals(heavyColumn, ignoreCase = false)
                }
                assertEquals(
                    "agents meta SELECT must not project $heavyColumn: $sql",
                    0,
                    tokenCount,
                )
            }
        }
    }

    @Test
    fun `bounded memfs cursor produces O pages of SELECTs for N commits`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val store = RoomMemFsStore(database = db)

        // Write N times.
        val n = 600
        repeat(n) { index ->
            store.write(
                com.letta.mobile.runtime.MemFsWriteCommand(
                    path = MemFsPath("/memory/file-$index.md"),
                    content = "v$index",
                    metadata = MemFsMetadata(mimeType = "text/markdown"),
                ),
            )
        }

        factory.recorded.clear()
        // Drain via direct DAO to exercise the bounded path.
        val collected = mutableListOf<MemFsCommitMeta>()
        var cursor = 0L
        while (true) {
            val page = db.memFsDao().pageCommitsAfter(afterRevision = cursor, limit = 256)
            if (page.isEmpty()) break
            collected += page
            cursor = page.last().revision
            if (page.size < 256) break
        }

        assertEquals(n, collected.size)

        val recorded = factory.snapshot()
        val commitPageSelects = recorded.selects.count { sql ->
            sql.contains("memfs_commits", ignoreCase = false) &&
                sql.contains("revision", ignoreCase = false) &&
                sql.contains("commitId", ignoreCase = false)
        }
        // 600 rows / 256 page limit = 3 pages, but we also do the
        // pageCommitsAfter(0, ...) in the test for the "empty" check —
        // expect 3-4 SELECTs total, not O(n²) = 180k.
        assertTrue(
            "memfs commits replay must be O(pages), got $commitPageSelects SELECTs for $n rows",
            commitPageSelects in 3..4,
        )
    }

    @Test
    fun `RoomRuntimeEventOutbox events flow observes memfs commits without unbounded scans`() = runTest {
        // Cross-test smoke: the bounded memfs path doesn't regress the
        // runtime-event path. Both DAOs use the same factory.
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val memFsStore = RoomMemFsStore(database = db)
        val outbox = RoomRuntimeEventOutbox(database = db)

        repeat(10) {
            memFsStore.write(
                com.letta.mobile.runtime.MemFsWriteCommand(
                    path = MemFsPath("/memory/file-$it.md"),
                    content = "v$it",
                    metadata = MemFsMetadata(mimeType = "text/markdown"),
                ),
            )
            outbox.append(
                com.letta.mobile.runtime.RuntimeEventDraft(
                    backendId = com.letta.mobile.runtime.BackendId("b"),
                    runtimeId = com.letta.mobile.runtime.RuntimeId("r"),
                    source = com.letta.mobile.runtime.RuntimeEventSource.LocalRuntime,
                    payload = com.letta.mobile.runtime.RuntimeEventPayload.LocalUserAppend(
                        localMessageId = "local-$it",
                        text = "hi",
                    ),
                ),
            )
        }
        factory.recorded.clear()

        db.memFsDao().pageCommitsAfter(0, limit = 16)
        db.runtimeEventDao().pageMetaAfterOffset(0, limit = 16)

        val recorded = factory.snapshot()
        // No unbounded content pull.
        recorded.selects.forEach { sql ->
            if (sql.contains("memfs_commits", ignoreCase = false)) {
                assertEquals(
                    "memfs_commits SELECT must not project memfs_files.content: $sql",
                    false,
                    sql.contains("memfs_files", ignoreCase = true),
                )
            }
            if (sql.contains("runtime_events", ignoreCase = false)) {
                // The bounded projection may reference `payloadJson` ONLY in a
                // safe form like `length(payloadJson) AS payloadLength`. A bare
                // `payloadJson` projection would be the unbounded regression.
                val projection = sql.substringBefore(" FROM ", "")
                val bareProjection = projection
                    .split(',')
                    .map { it.trim() }
                    .any { token -> token.equals("payloadJson", ignoreCase = true) }
                assertEquals(
                    "runtime_events SELECT must not project bare payloadJson: $sql",
                    false,
                    bareProjection,
                )
            }
        }
    }

    @Test
    fun `Room caches hydrate required fields through bounded slices`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val agent = com.letta.mobile.data.model.Agent(
            id = com.letta.mobile.data.model.AgentId("agent-1"),
            name = "Agent",
            tags = listOf("tag-" + "x".repeat(300_000)).toImmutableList(),
            metadata = mapOf("key" to kotlinx.serialization.json.JsonPrimitive("v".repeat(300_000))),
        )
        val conversation = com.letta.mobile.data.model.Conversation(
            id = com.letta.mobile.data.model.ConversationId("conversation-1"),
            agentId = agent.id,
            summary = "s".repeat(300_000),
            inContextMessageIds = listOf("message-" + "x".repeat(300_000)),
            isolatedBlockIds = listOf("block-" + "x".repeat(300_000)),
        )
        db.agentDao().upsert(AgentEntity.fromAgent(agent))
        db.conversationDao().upsert(ConversationEntity.fromConversation(conversation))
        factory.recorded.clear()

        assertEquals(agent, RoomAgentLocalCache(db.agentDao()).getAllOnce().single())
        assertEquals(conversation, RoomAllConversationsLocalCache(db.conversationDao()).getAllOnce().single())

        val listSelects = factory.snapshot().selects.filter { sql ->
            sql.contains("FROM agents", ignoreCase = true) || sql.contains("FROM conversations", ignoreCase = true)
        }
        assertTrue(listSelects.any { it.contains("FROM agents", ignoreCase = true) && it.contains("tagsJson", ignoreCase = true).not() && it.contains("metadataJson", ignoreCase = true).not() })
        assertTrue(listSelects.any { it.contains("FROM conversations", ignoreCase = true) && it.contains("summary", ignoreCase = true).not() && it.contains("inContextMessageIdsJson", ignoreCase = true).not() && it.contains("isolatedBlockIdsJson", ignoreCase = true).not() })
        assertTrue(listSelects.count { it.contains("substr(CAST", ignoreCase = true) } >= 10)
        assertTrue(listSelects.any { it.contains("substr(CAST(description AS BLOB)", ignoreCase = true) && it.contains(", 262144)") })
    }

    @Test
    fun `agent cache preserves descriptions larger than two MiB through bounded slices`() = runTest {
        val factory = recordingFactory()
        val db = openInMemory(factory)
        val description = "start-" + "description-".repeat(250_000) + "-end"
        val agent = com.letta.mobile.data.model.Agent(
            id = com.letta.mobile.data.model.AgentId("agent-description"),
            name = "Agent",
            description = description,
        )
        db.agentDao().upsert(AgentEntity.fromAgent(agent))
        factory.recorded.clear()

        assertEquals(description, RoomAgentLocalCache(db.agentDao()).getAllOnce().single().description)

        val calls = factory.snapshot().selectCalls.filter {
            it.sql.contains("substr(CAST(description AS BLOB)", ignoreCase = true)
        }
        assertTrue(calls.size > 8)
        assertTrue(calls.all { it.sql.contains(", 262144)") })
    }

    @Test
    fun `AgentMeta round trips through Room`() = runTest {
        val db = openInMemory(recordingFactory())
        val agent = com.letta.mobile.data.model.Agent(
            id = com.letta.mobile.data.model.AgentId("agent-1"),
            name = "Alpha",
            description = "test",
            model = "m",
        )
        db.agentDao().upsert(AgentEntity.fromAgent(agent))

        val metas = db.agentDao().getAllOnceMeta()
        assertEquals(1, metas.size)
        assertEquals("Alpha", metas.single().name)
        assertEquals(0, metas.single().toolCount)
        assertEquals(0, metas.single().blockCount)
    }

    @Test
    fun `ConversationMeta round trips through Room`() = runTest {
        val db = openInMemory(recordingFactory())
        db.conversationDao().replaceForAgent(
            agentId = "agent-1",
            conversations = listOf(
                ConversationEntity.fromConversation(
                    conversation = com.letta.mobile.data.model.Conversation(
                        id = com.letta.mobile.data.model.ConversationId("conv-1"),
                        agentId = com.letta.mobile.data.model.AgentId("agent-1"),
                        summary = "hello",
                    ),
                ),
            ),
            refreshedAtMillis = 1L,
        )

        val metas = db.conversationDao().getForAgentOnceMeta("agent-1")
        assertEquals(1, metas.size)
        assertEquals("conv-1", metas.single().id)
        assertEquals("agent-1", metas.single().agentId)
    }

    @Test
    fun `agent cache hydration is a complete snapshot during concurrent update`() = runTest {
        val old = agentSnapshot("old")
        val new = agentSnapshot("new")
        assertAgentHydrationSnapshot(old, new, update = true)
    }

    @Test
    fun `agent cache hydration is a complete snapshot during concurrent delete`() = runTest {
        val old = agentSnapshot("old")
        assertAgentHydrationSnapshot(old, replacement = null, update = false)
    }

    @Test
    fun `conversation cache hydration is a complete snapshot during concurrent update`() = runTest {
        val old = conversationSnapshot("old")
        val new = conversationSnapshot("new")
        assertConversationHydrationSnapshot(old, new, update = true)
    }

    @Test
    fun `conversation cache hydration is a complete snapshot during concurrent delete`() = runTest {
        val old = conversationSnapshot("old")
        assertConversationHydrationSnapshot(old, replacement = null, update = false)
    }

    private suspend fun assertAgentHydrationSnapshot(
        old: com.letta.mobile.data.model.Agent,
        replacement: com.letta.mobile.data.model.Agent?,
        update: Boolean,
    ) = coroutineScope {
        val sliceEntered = CountDownLatch(1)
        val releaseSlice = CountDownLatch(1)
        val writerAttempted = CountDownLatch(1)
        val paused = AtomicBoolean()
        val activated = AtomicBoolean()
        val hooks = RecordingSqliteHooks(
            beforeQuery = { sql ->
                if (activated.get() && sql.contains("substr(CAST(description AS BLOB)", ignoreCase = true) && paused.compareAndSet(false, true)) {
                    sliceEntered.countDown()
                    check(releaseSlice.await(30, TimeUnit.SECONDS)) { "timed out releasing agent reader" }
                }
            },
        )
        val db = openInMemory(recordingFactory(hooks))
        db.agentDao().upsert(AgentEntity.fromAgent(old))
        activated.set(true)
        var writer: kotlinx.coroutines.Deferred<Unit>? = null
        try {
            val reader = async(Dispatchers.IO) { RoomAgentLocalCache(db.agentDao()).getAllOnce() }
            awaitLatch(sliceEntered, "agent reader did not reach first payload slice")
            writer = async(Dispatchers.IO) {
                writerAttempted.countDown()
                if (update) RoomAgentLocalCache(db.agentDao()).upsert(requireNotNull(replacement))
                else RoomAgentLocalCache(db.agentDao()).deleteById(old.id.value)
            }
            awaitLatch(writerAttempted, "agent writer did not attempt its Room transaction")
            releaseSlice.countDown()
            val hydrated = awaitDeferred(reader)
            awaitDeferred(writer)
            val expectedSnapshots = if (update) listOf(listOf(old), listOf(requireNotNull(replacement))) else listOf(listOf(old), emptyList())
            assertTrue("agent hydration must be the complete old or new snapshot, not mixed payload slices", hydrated in expectedSnapshots)
        } finally {
            releaseSlice.countDown()
            writer?.let { awaitDeferred(it) }
        }
    }

    private suspend fun assertConversationHydrationSnapshot(
        old: com.letta.mobile.data.model.Conversation,
        replacement: com.letta.mobile.data.model.Conversation?,
        update: Boolean,
    ) = coroutineScope {
        val sliceEntered = CountDownLatch(1)
        val releaseSlice = CountDownLatch(1)
        val writerAttempted = CountDownLatch(1)
        val paused = AtomicBoolean()
        val activated = AtomicBoolean()
        val hooks = RecordingSqliteHooks(
            beforeQuery = { sql ->
                if (activated.get() && sql.contains("substr(CAST(summary AS BLOB)", ignoreCase = true) && paused.compareAndSet(false, true)) {
                    sliceEntered.countDown()
                    check(releaseSlice.await(30, TimeUnit.SECONDS)) { "timed out releasing conversation reader" }
                }
            },
        )
        val db = openInMemory(recordingFactory(hooks))
        db.conversationDao().upsert(ConversationEntity.fromConversation(old))
        activated.set(true)
        var writer: kotlinx.coroutines.Deferred<Unit>? = null
        try {
            val reader = async(Dispatchers.IO) { RoomAllConversationsLocalCache(db.conversationDao()).getAllOnce() }
            awaitLatch(sliceEntered, "conversation reader did not reach first payload slice")
            writer = async(Dispatchers.IO) {
                writerAttempted.countDown()
                if (update) RoomAllConversationsLocalCache(db.conversationDao()).upsert(requireNotNull(replacement))
                else RoomAllConversationsLocalCache(db.conversationDao()).delete(old.id.value)
            }
            awaitLatch(writerAttempted, "conversation writer did not attempt its Room transaction")
            releaseSlice.countDown()
            val hydrated = awaitDeferred(reader)
            awaitDeferred(writer)
            val expectedSnapshots = if (update) listOf(listOf(old), listOf(requireNotNull(replacement))) else listOf(listOf(old), emptyList())
            assertTrue("conversation hydration must be the complete old or new snapshot, not mixed payload slices", hydrated in expectedSnapshots)
        } finally {
            releaseSlice.countDown()
            writer?.let { awaitDeferred(it) }
        }
    }

    private suspend fun awaitLatch(latch: CountDownLatch, message: String) {
        assertTrue(message, withContext(Dispatchers.IO) { latch.await(10, TimeUnit.SECONDS) })
    }

    private suspend fun <T> awaitDeferred(deferred: kotlinx.coroutines.Deferred<T>): T =
        withContext(Dispatchers.IO) { withTimeout(10_000) { deferred.await() } }

    private fun agentSnapshot(version: String): com.letta.mobile.data.model.Agent =
        com.letta.mobile.data.model.Agent(
            id = com.letta.mobile.data.model.AgentId("agent-transaction"),
            name = "Agent $version",
            description = "$version-description-" + version.repeat(700_000),
            tags = listOf("$version-tag-" + version.repeat(700_000)).toImmutableList(),
            metadata = mapOf("$version-key" to kotlinx.serialization.json.JsonPrimitive(version.repeat(700_000))),
        )

    private fun conversationSnapshot(version: String): com.letta.mobile.data.model.Conversation =
        com.letta.mobile.data.model.Conversation(
            id = com.letta.mobile.data.model.ConversationId("conversation-transaction"),
            agentId = com.letta.mobile.data.model.AgentId("agent-transaction"),
            summary = "$version-summary-" + version.repeat(700_000),
            inContextMessageIds = listOf("$version-message-" + version.repeat(700_000)),
            isolatedBlockIds = listOf("$version-block-" + version.repeat(700_000)),
        )

    private fun openInMemory(factory: RecordingSqliteFactory): LettaDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, LettaDatabase::class.java)
            .allowMainThreadQueries()
            .openHelperFactory(factory)
            .build()
        database = db
        return db
    }
}
