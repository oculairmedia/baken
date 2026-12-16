package com.letta.mobile.runtime

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.letta.mobile.data.local.RoomTimelineBoundedStore
import com.letta.mobile.data.local.RoomTimelineCheckpointCodec
import com.letta.mobile.data.local.TimelineLedgerDatabase
import com.letta.mobile.data.model.AssistantMessage
import com.letta.mobile.data.timeline.*
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CanonicalChatRoomBindingTest {
    @Test fun terminalOverlayAndDurableRowsUseExactRevisionHandshakeAcrossReopen() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), TimelineLedgerDatabase::class.java,
        ).build()
        val store = RoomTimelineBoundedStore(database, object : RoomTimelineCheckpointCodec {
            override fun encode(checkpoint: TimelineDurableCheckpoint) = TimelineDurableCheckpointCodec.encode(checkpoint)
            override fun decode(bytes: ByteArray) = TimelineDurableCheckpointCodec.decode(bytes)
        })
        val scope = TimelineScope("backend", "conversation", "agent")
        val transport = mockk<TimelineTransport>()
        coEvery { transport.streamConversation(scope.conversationId) } returns flow {
            emit(TimelineStreamFrame.Message(AssistantMessage(
                id = "message", contentRaw = JsonPrimitive("terminal text"), date = "2026-01-01T00:00:00Z",
            )))
            emit(TimelineStreamFrame.Done)
        }
        val session = CanonicalTimelineSession(store, transport, scope, enabled = true)
        val binding = CanonicalChatSessionBinding(session, transport, scope, this)
        try {
            val selection = (binding.open() as TimelineEngineOpen.Opened).selection
            val terminal = kotlinx.coroutines.withTimeout(30_000) {
                session.live.firstTerminal()
            }
            val page = session.engine.load(selection, TimelineReadPosition.Tail, 64)
            assertEquals(1, page.metadata.rows.size)
            val revision = checkNotNull(terminal.settlementRevision)
            val presented = mapOf(TimelineMessageId("message") to revision)
            assertEquals(1, terminal.unpresentedEvents(emptyMap()).size)
            assertTrue(terminal.unpresentedEvents(presented).isEmpty())
            assertFalse(session.acknowledgeSettlement(terminal.fence, mapOf(TimelineMessageId("message") to revision - 1)))
            assertTrue(session.acknowledgeSettlement(terminal.fence, presented))
            assertNull(session.live.value)
            binding.closeAndJoin()
            val reopened = (session.open() as TimelineEngineOpen.Opened).selection
            assertFalse(session.ingest(terminal.fence, TimelineStreamFrame.Heartbeat))
            assertEquals(1, session.engine.load(reopened, TimelineReadPosition.Tail, 64).metadata.rows.size)
            session.close(reopened)
        } finally {
            binding.closeAndJoin()
            database.close()
        }
    }
}

private suspend fun kotlinx.coroutines.flow.StateFlow<TimelineLivePublication?>.firstTerminal(): TimelineLivePublication =
    checkNotNull(first { it?.settlementRevision != null })
