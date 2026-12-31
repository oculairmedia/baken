package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.managed.turn.HolderTurnResult
import ca.oculair.baken.data.node.managed.turn.HolderTurns
import ca.oculair.baken.data.node.managed.turn.collectHolderAnswer
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.DeviceJoinChannel
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.node.core.CoreNodeId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HolderTurnsTest {
    private val id = RequestId("request")

    @Test fun missingPlacementCannotGrant() {
        val placements = ca.oculair.baken.data.node.managed.turn.NoticePlacements(null)
        val key = ca.oculair.baken.data.node.carrier.turn.HolderRecordKey(request.agent, request.conversation, request.epoch)
        assertEquals(false, placements.grant("peer", key))
    }

    @Test fun storageRefusalPrecedesSend() = runTest {
        val file = java.nio.file.Files.createTempFile("not-directory", ".tmp")
        val link = FakeLink(FakeStream())
        try {
            val placements = ca.oculair.baken.data.node.managed.turn.NoticePlacements(file)
            val turns = HolderTurns(placements = placements)
            launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(link) }
            assertEquals(HolderTurnResult.Refused("server storage; not sent"), turns.ask(link.peer, request))
            assertEquals(0, link.stream?.writes)
        } finally {
            link.close()
            java.nio.file.Files.delete(file)
        }
    }

    @Test fun chatEndsAtAcceptance() = runTest {
        val turns = HolderTurns()
        val link = FakeLink(FakeStream(listOf(HolderTurnFrame.Accepted(id))))
        launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(link) }
        val chat = request.copy(clientMessageId = RequestId("client"))
        assertEquals(HolderTurnResult.Answer(""), turns.ask(link.peer, chat))
        link.close()
    }

    /** A failure comes from a turn the holder had taken; only a refusal says that nothing ran. */
    @Test fun aFailedTurnIsUnknownNotRefused() = runTest {
        for (client in listOf(null, RequestId("client"))) {
            val turns = HolderTurns()
            val accepted = HolderTurnFrame.Accepted(id).takeIf { client == null }
            val frames = listOfNotNull(accepted, HolderTurnFrame.Failed(id, "unknown outcome"))
            val link = FakeLink(FakeStream(frames))
            launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(link) }
            assertEquals(HolderTurnResult.Unknown("unknown outcome"), turns.ask(link.peer, request.copy(clientMessageId = client)))
            link.close()
        }
    }

    @Test fun senderPreservesRefusalReasons() = runTest {
        for (reason in listOf("expired: request outside time window", "busy", "full: request store full; retry at noon")) {
            val turns = HolderTurns()
            val link = FakeLink(FakeStream(listOf(HolderTurnFrame.Refused(id, reason))))
            launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(link) }
            assertEquals(HolderTurnResult.Refused(reason), turns.ask(link.peer, request))
            link.close()
        }
    }

    @Test fun collectsAnswerChunks() = runTest {
        val frames = listOf(HolderTurnFrame.Accepted(id), HolderTurnFrame.Answer(id, "hello "),
            HolderTurnFrame.Answer(id, "world"), HolderTurnFrame.Completed(id)).iterator()
        assertEquals(HolderTurnResult.Answer("hello world"), collectHolderAnswer(id) {
            if (frames.hasNext()) frames.next() else null
        })
    }

    @Test fun rejectsMultipleTerminalsAndForeignIds() = runTest {
        val accepted = HolderTurnFrame.Accepted(id)
        val completed = HolderTurnFrame.Completed(id)
        for (frames in listOf(listOf(accepted, completed, completed), listOf(HolderTurnFrame.Accepted(RequestId("other"))))) {
            val link = FakeLink(stream = FakeStream(frames))
            val turns = HolderTurns()
            launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(link) }
            assertEquals(HolderTurnResult.Refused("invalid holder answer"), turns.ask(link.peer, request))
            assertTrue(link.closed.isCompleted)
        }
    }

    @Test fun replacementAndLossBeforeOrAfterSend() = runTest {
        val turns = HolderTurns()
        val before = FakeLink()
        val after = FakeLink(stream = FakeStream())
        launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(before) }
        assertEquals(HolderTurnResult.Refused("holder not connected"), turns.ask(before.peer, request))
        val old = FakeLink(stream = FakeStream())
        launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(old) }
        launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(after) }
        assertTrue(old.closed.isCompleted)
        assertEquals(HolderTurnResult.Unknown("connection lost, outcome unknown"), turns.ask(after.peer, request))
        assertEquals(1, after.stream?.writes)
        assertEquals(0, old.stream?.writes)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun timesOutAndClosesWithoutRetry() = runTest {
        val link = FakeLink(stream = FakeStream(wait = true))
        val turns = HolderTurns()
        launch(start = CoroutineStart.UNDISPATCHED) { turns.serve(link) }
        assertEquals(HolderTurnResult.Unknown("timed out, outcome unknown"), turns.ask(link.peer, request))
        assertEquals(120_000L, testScheduler.currentTime)
        assertEquals(1, link.stream?.writes)
    }

    private val request = HolderTurnFrame.Request(id, AgentId("agent"), ConversationId("default-agent"),
        1uL, CoreNodeId("aa".repeat(32)), "hello", System.currentTimeMillis())

    private class FakeLink(val stream: FakeStream? = null) : HolderLink {
        override val peer = "device"
        val closed = CompletableDeferred<Unit>()
        override suspend fun <T> turn(exchange: suspend (DeviceJoinChannel) -> T): T = exchange(checkNotNull(stream))
        override suspend fun awaitClosed() = closed.await()
        override fun close() { closed.complete(Unit) }
    }

    private class FakeStream(frames: List<HolderTurnFrame> = emptyList(), private val wait: Boolean = false) : DeviceJoinChannel {
        private val replies = frames.iterator()
        var writes = 0
        override val peer = "device"
        override val protocol = "test"
        override suspend fun readFrame(limit: Int): String? {
            if (wait) awaitCancellation()
            if (!replies.hasNext()) return null
            return ca.oculair.baken.data.node.carrier.HolderTurnWire.encode(replies.next()).decodeToString()
        }
        override suspend fun writeFrame(text: String, limit: Int) { writes++ }
        override suspend fun finish() = Unit
        override suspend fun awaitClosed() = Unit
        override fun close() = Unit
    }
}
