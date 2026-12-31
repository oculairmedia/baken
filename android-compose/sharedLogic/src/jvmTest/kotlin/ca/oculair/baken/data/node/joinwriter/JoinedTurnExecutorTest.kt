package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.node.carrier.iroh.irohHolderHandler
import ca.oculair.baken.data.node.joinwriter.turn.serveJoinedHolder
import ca.oculair.baken.data.node.managed.turn.HolderTurnResult
import ca.oculair.baken.data.node.managed.turn.HolderTurns
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.withHolderLoopback
import ca.oculair.baken.data.node.joinwriter.turn.HolderExecutor
import ca.oculair.baken.data.node.joinwriter.turn.deferredHolderExecutor
import ca.oculair.baken.data.node.joinwriter.turn.JoinedProtocols
import ca.oculair.baken.data.node.joinwriter.turn.runJoinedHolder
import ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnJournal
import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import kotlin.test.assertNull

internal abstract class JoinedTurnFixture {
    protected class Fixture(val session: JoinedSession, val registry: TurnLedgerRegistry, val backend: File) {
        fun mark(name: String) { backend.resolve(name).createNewFile() }

        suspend fun execute(input: HolderTurnFrame.Request = request): List<HolderTurnFrame> {
            val frames = mutableListOf<HolderTurnFrame>()
            withTimeout(10_000) { session.turnExecutor.execute(input) { frames.add(it) } }
            return frames
        }
    }

    protected fun fixture(timeoutMs: Long = 300_000, test: suspend (Fixture) -> Unit) {
        val node = File(System.getProperty("joined.test.node", ""))
        assumeTrue("Requires Windows and -Djoined.test.node=<absolute node.exe>", node.isAbsolute && node.isFile)
        val dir = Files.createTempDirectory("joined turn test")
        try {
            JoinedRoot.open(dir, true).use { root ->
                val script = dir.resolve("server.cjs").toFile()
                script.writeBytes(checkNotNull(javaClass.getResourceAsStream("/joined-server.cjs")).use { it.readBytes() })
                val registry = TurnLedgerRegistry()
                val writer = JoinedWriter("fixture", { true }, { true }, { true }) {
                    JoinedNode(root, node, script, timeoutMs).start(emptyMap(), registry)
                }
                runBlocking { JoinedSession(writer).use { session ->
                    session.bindPlacements(registry, claimant.hex)
                    session.applyRows(listOf(placement()))
                    session.onActive(startImmediately = false)
                    session.start { true }
                    test(Fixture(session, registry, root.backend.toFile()))
                } }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    companion object {
        val claimant = CoreNodeId("a".repeat(64))
        val request = HolderTurnFrame.Request(RequestId("test"), AgentId("a"), ConversationId("default"), 2u, claimant, "hi",
            System.currentTimeMillis())

        fun placement() = LocalPlacement("test", "a", claimant.hex, 2u, claimant.hex, "active", null, "active", false, false)
    }
}

internal class JoinedTurnExecutorTest : JoinedTurnFixture() {
    @Test
    fun storageRefusalReleasesReservation() = runBlocking {
        val dir = Files.createTempDirectory("joined-full")
        try {
            val journal = JoinedTurnJournal(dir)
            assertNull(journal.reserve(request.id, request.createdAtMillis))
            val source = ca.oculair.baken.data.node.joinwriter.turn.DiskHolderRecords(dir.resolve("records"), 0)
            val connection = ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnConnection(100, source) {
                error("must not connect")
            }
            val admission = ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnAdmission.Reserved({ input, accepted ->
                connection.run(input, accepted) { it }
            }, journal)
            val replies = mutableListOf<HolderTurnFrame>()
            ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnExecutor({ admission }, {}).execute(request) { replies.add(it) }
            assertEquals(listOf<HolderTurnFrame>(HolderTurnFrame.Refused(request.id, "holder storage; not sent")), replies)
            assertNull(journal.reserve(request.id, request.createdAtMillis))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun closeFailureStillFinishesReservation() = runBlocking {
        val dir = Files.createTempDirectory("joined-close")
        try {
            val journal = JoinedTurnJournal(dir)
            assertNull(journal.reserve(request.id, request.createdAtMillis))
            val admission = ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnAdmission.Reserved({ _, accepted ->
                accepted()
                throw java.io.IOException("close failed")
            }, journal)
            ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnExecutor({ admission }, {}).execute(request) {}
            val expected = HolderTurnFrame.Failed(request.id, "holder history unavailable")
            assertEquals(expected, journal.replay(request.id, request.createdAtMillis))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun serverAskReturnsMultipleAnswerFramesFromChild() = fixture { f ->
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null)
        f.mark("long-answer")
        val clientKey = ByteArray(32) { 7 }
        val peer = TransportPeerId(nodeIdOfSecretKey(clientKey))
        val turns = HolderTurns()
        val handler = irohHolderHandler({ it == peer.value }, turns::serve)
        withTimeout(15_000) {
            withHolderLoopback(handler, ByteArray(32) { 9 }, clientKey, peer,
                serve = { serveJoinedHolder(it, f.session.turnExecutor) }) {
                var result = turns.ask(peer.value, request)
                while (result == HolderTurnResult.Refused("holder not connected")) {
                    delay(10)
                    result = turns.ask(peer.value, request)
                }
                assertEquals(HolderTurnResult.Answer("Hello " + "x".repeat(17_000)), result)
                assertEquals(result, turns.ask(peer.value, request))
                assertEquals(listOf(request.id.value), f.backend.resolve("submitted").readLines())
            }
        }
    }

    @Test
    fun holderReconnectsWithBoundedBackoff() = kotlinx.coroutines.test.runTest {
        val attempts = mutableListOf<Long>()
        val executor = HolderExecutor { _, _ -> }
        withTimeout(24_000) {
            runJoinedHolder("shell", executor, { attempts.size < 8 }) { attempts += testScheduler.currentTime }
        }
        assertEquals(listOf(0L, 250L, 750L, 1_750L, 3_750L, 7_750L, 15_750L), attempts.take(7))
    }

    @Test
    fun bothProtocolsShareOneBoundEndpoint() = runBlocking {
        val endpoint = Any()
        var binds = 0
        val visited = mutableListOf<Any>()
        val transport = JoinedProtocols<Any, Unit>(join = { bound, _, exchange ->
            visited.add(bound)
            exchange(Unit)
        }, holder = { visited.add(it) })
        val result = transport.connect("resume", bind = { use -> binds++; use(endpoint) }) { _, holder ->
            holder()
            "done"
        }
        assertEquals("done", result)
        assertEquals(1, binds)
        assertEquals(listOf(endpoint, endpoint), visited)
    }

    @Test
    fun ownerRefusesBeforeExecutorIsAvailable() = runBlocking {
        var delegate: HolderExecutor? = null
        val endpoint = deferredHolderExecutor { delegate }
        val frames = mutableListOf<HolderTurnFrame>()
        endpoint.execute(request) { frames.add(it) }
        delegate = HolderExecutor { input, emit -> emit(HolderTurnFrame.Completed(input.id)) }
        endpoint.execute(request) { frames.add(it) }
        assertEquals(listOf(HolderTurnFrame.Refused(request.id, "runtime unavailable"), HolderTurnFrame.Completed(request.id)), frames)
    }

    @Test
    fun answerAndDuplicate() = fixture { f ->
        assertEquals(listOf(HolderTurnFrame.Accepted(request.id), HolderTurnFrame.Answer(request.id, "Hello world"),
            HolderTurnFrame.Completed(request.id)), f.execute())
        assertEquals(listOf(HolderTurnFrame.Accepted(request.id), HolderTurnFrame.Answer(request.id, "Hello world"),
            HolderTurnFrame.Completed(request.id)), f.execute())
        assertEquals(listOf(request.id.value), f.backend.resolve("submitted").readLines())
        assertFalse(f.backend.resolve("aborted").exists())
    }

    @Test
    fun burstLargerThanOldBacklogCompletes() = fixture { f ->
        f.mark("burst-turn")
        val answer = f.execute().filterIsInstance<HolderTurnFrame.Answer>().joinToString("") { it.text }
        assertEquals("Hello " + "xxxx".repeat(9_000) + "world", answer)
    }

    @Test
    fun bothDefaultAliasesReachTheSameChildChat() = fixture { f ->
        f.execute()
        f.execute(request.copy(id = RequestId("alias"), conversation = ConversationId("conv-default-a")))
        assertEquals(listOf("default", "default"), f.backend.resolve("submitted-conversations").readLines())
    }

    @Test
    fun wrongClaimantEpochAndOpenMoveNeverSubmit() = fixture { f ->
        val refused = listOf(HolderTurnFrame.Refused(request.id, "placement unavailable"))
        assertEquals(refused, f.execute(request.copy(claimant = CoreNodeId("b".repeat(64)))))
        assertEquals(refused, f.execute(request.copy(epoch = 3u)))
        f.session.applyRows(listOf(placement().copy(moveInProgress = true)))
        assertEquals(refused, f.execute())
        assertFalse(f.backend.resolve("submitted").exists())
    }

    @Test
    fun childExitsBeforeTerminal() = fixture { f ->
        f.mark("turn-crash")
        val frames = f.execute()
        assertEquals(listOf(HolderTurnFrame.Accepted(request.id), HolderTurnFrame.Failed(request.id, "child connection lost")), frames)
    }

    @Test
    fun approvalStopsTheReply() = fixture { f ->
        f.mark("turn-approval")
        assertEquals(listOf(HolderTurnFrame.Accepted(request.id), HolderTurnFrame.Failed(request.id, "approval needed")), f.execute())
        assertTrue(f.backend.resolve("aborted").exists())
    }

    @Test
    fun timeoutAbortsBeforeReportingFailure() = fixture(timeoutMs = 300) { f ->
        f.mark("hold-turn")
        assertEquals(HolderTurnFrame.Failed(request.id, "child turn timed out"), f.execute().last())
        assertTrue(f.backend.resolve("aborted").exists())
    }

    @Test
    fun lostReplyRemainsBusyUntilChildFinishes() = fixture { f ->
        kotlinx.coroutines.coroutineScope {
            f.mark("hold-turn")
            val lost = async {
                runCatching { f.session.turnExecutor.execute(request) { error("reply disconnected") } }
            }
            withTimeout(5_000) { while (!f.backend.resolve("submitted").exists()) delay(10) }
            assertTrue(f.registry.serverBusy(request.agent))
            assertFalse(lost.isCompleted)
            f.backend.resolve("hold-turn").delete()
            lost.await()
            assertFalse(f.backend.resolve("aborted").exists())
        }
    }

    @Test
    fun tokenIsRedacted() = fixture { f ->
        f.mark("echo-token")
        assertEquals(listOf(HolderTurnFrame.Accepted(request.id), HolderTurnFrame.Answer(request.id, "Hello [redacted]"),
            HolderTurnFrame.Completed(request.id)), f.execute())
    }

    @Test
    fun moveWaitsAndSecondRequestIsBusy() = fixture { f ->
        kotlinx.coroutines.coroutineScope {
            f.mark("hold-turn")
            val first = async { f.execute() }
            withTimeout(5_000) { while (!f.backend.resolve("submitted").exists()) delay(10) }
            val second = request.copy(id = RequestId("second"))
            assertEquals(listOf(HolderTurnFrame.Refused(second.id, "busy")), f.execute(second))
            assertTrue(f.registry.serverBusy(request.agent))
            val move = async(Dispatchers.IO) { f.registry.stopBeforeCheckpoint(request.agent) }
            withTimeout(5_000) { while (!f.session.moving) delay(10) }
            assertFalse(move.isCompleted)
            f.backend.resolve("hold-turn").delete()
            assertEquals(HolderTurnFrame.Completed(request.id), first.await().last())
            move.await()
            assertFalse(f.session.snapshot().childRunning)
        }
    }
}

internal class JoinedTurnRecoveryTest : JoinedTurnFixture() {
    @Test
    fun staleRequestNeverSubmitted() = fixture { f ->
        val stale = request.copy(createdAtMillis = 100)
        assertEquals(listOf(HolderTurnFrame.Refused(stale.id, "expired: request outside time window")), f.execute(stale))
    }

    @Test
    fun unreadableJournalFencesOldRequestsAcrossRestart() {
        val dir = Files.createTempDirectory("joined-recover")
        try {
            for (bad in listOf("{", "{\"test\":\"unknown outcome\"}")) {
                Files.writeString(dir.resolve("holder-turns.json"), bad)
                val old = request.id
                val denied = HolderTurnFrame.Refused(old, "recovering: unknown prior outcome")
                assertEquals(denied, JoinedTurnJournal(dir, { 100L }).reserve(old, 100L))
                val restarted = JoinedTurnJournal(dir, { 300_101L }, capacity = 1)
                assertEquals(denied, restarted.reserve(old, 300_100L))
                assertNull(restarted.reserve(RequestId("new"), 300_101L))
                assertEquals(denied, restarted.reserve(old, 100L))
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun skewSpaceAndExpiry() {
        val dir = Files.createTempDirectory("joined-skew")
        try {
            var now = 100_000_000L
            val journal = JoinedTurnJournal(dir, { now }, capacity = 1, answerBudget = 4)
            val id = request.id
            val created = now - 600_000
            assertEquals(HolderTurnFrame.Refused(id, "expired: request outside time window"), journal.reserve(id, now + 600_000))
            assertNull(journal.reserve(id, created))
            journal.finish(HolderTurnFrame.Completed(id), listOf("hello"))
            assertEquals(HolderTurnFrame.Failed(id, "answer dropped for space"), journal.reserve(id, created))
            val other = RequestId("other")
            now = created + 86_400_000
            val full = journal.reserve(other, now) as HolderTurnFrame.Refused
            assertTrue(full.reason.startsWith("full:"))
            assertTrue(full.reason.contains(java.time.Instant.ofEpochMilli(now + 1).toString()))
            now++
            assertNull(journal.reserve(other, now))
            assertEquals(HolderTurnFrame.Refused(id, "expired: request outside time window"), journal.reserve(id, created))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun interruptedReservationIsNotSubmittedAgain() {
        val dir = Files.createTempDirectory("joined-turn")
        try {
            val id = RequestId("interrupted")
            assertNull(JoinedTurnJournal(dir).reserve(id, System.currentTimeMillis()))
            assertEquals(HolderTurnFrame.Failed(id, "unknown outcome"), JoinedTurnJournal(dir).reserve(id, System.currentTimeMillis()))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun simultaneousDuplicatesDuringReservation() = fixture { f ->
        val chat = request.copy(clientMessageId = RequestId("client"))
        val reservations = f.session.reservations
        val held = reservations.reserveTurn(chat) as ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnAdmission.Reserved
        try {
            kotlinx.coroutines.coroutineScope {
                val duplicates = List(2) { async(Dispatchers.Default) { f.execute(chat) } }
                duplicates.forEach { assertEquals(listOf(HolderTurnFrame.Refused(chat.id, "busy")), it.await()) }
                held.accepted()
                assertEquals(listOf(HolderTurnFrame.Accepted(chat.id)), f.execute(chat))
            }
        } finally {
            reservations.releaseTurn(chat.agent)
        }
    }

    @Test
    fun closingChildEndsAdmittedTurn() = fixture { f ->
        kotlinx.coroutines.coroutineScope {
            f.mark("hold-turn")
            val accepted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val job = async {
                val frames = mutableListOf<HolderTurnFrame>()
                f.session.turnExecutor.execute(request) {
                    frames.add(it)
                    if (it is HolderTurnFrame.Accepted) accepted.complete(Unit)
                }
                frames.last()
            }
            withTimeout(5_000) { accepted.await() }
            f.session.close()
            assertTrue(withTimeout(5_000) { job.await() } is HolderTurnFrame.Failed)
            assertFalse(f.session.turnBusy(request.agent))
        }
    }

    @Test
    fun cancelledLinkDuringAnswer() = fixture { f ->
        kotlinx.coroutines.coroutineScope {
            f.mark("hold-turn")
            val accepted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val job = async { f.session.turnExecutor.execute(request) { accepted.complete(Unit) } }
            withTimeout(5_000) { accepted.await() }
            job.cancel()
            delay(100)
            f.backend.resolve("hold-turn").delete()
            job.join()
            assertEquals(HolderTurnFrame.Completed(request.id), f.execute().last())
        }
    }

    @Test
    fun linkCancelledAtChildCompletion() = runBlocking {
        val dir = Files.createTempDirectory("joined-cancel")
        try {
            val journal = JoinedTurnJournal(dir)
            assertNull(journal.reserve(request.id, request.createdAtMillis))
            val job = async {
                val link = coroutineContext[kotlinx.coroutines.Job]!!
                val admission = ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnAdmission.Reserved({ input, accepted ->
                    accepted()
                    link.cancel()
                    listOf(HolderTurnFrame.Completed(input.id))
                }, journal)
                ca.oculair.baken.data.node.joinwriter.turn.JoinedTurnExecutor({ admission }, {}).execute(request) {}
            }
            job.join()
            assertEquals(HolderTurnFrame.Completed(request.id), journal.replay(request.id, request.createdAtMillis))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun retentionNeverMakesAnAcceptedIdExecutableAgain() {
        val dir = Files.createTempDirectory("joined-retention")
        try {
            val pending = RequestId("pending")
            val oldest = RequestId("oldest")
            var now = 100L
            val journal = JoinedTurnJournal(dir, { now }, finishedLimit = 2)
            assertNull(journal.reserve(pending, 100))
            for (id in listOf(oldest, RequestId("second"), RequestId("third"))) {
                now++
                assertNull(journal.reserve(id, now))
                journal.finish(HolderTurnFrame.Completed(id))
            }
            assertEquals(HolderTurnFrame.Failed(oldest, "answer dropped for space"),
                JoinedTurnJournal(dir, { now }, 2).reserve(oldest, 101))
            assertEquals(HolderTurnFrame.Failed(pending, "unknown outcome"), journal.replay(pending, 100))
            now += 86_400_001L
            assertEquals(HolderTurnFrame.Refused(pending, "expired: request outside time window"),
                JoinedTurnJournal(dir, { now }, 2).reserve(pending, 100))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
