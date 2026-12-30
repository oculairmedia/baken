package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.ConnectionRegistry
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.ViewerHandle
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.controller.node.iroh.feed.FeedPusher
import ca.oculair.baken.data.controller.node.iroh.feed.JournalKey
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.feed.wire.FeedDeltaFrame
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.runtime.TurnInputAcknowledgement
import ca.oculair.baken.data.node.carrier.HOLDER_RECORD_FRAME_BYTES
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.node.carrier.iroh.irohHolderHandler
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordExchange
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.node.carrier.turn.HolderRecordPlacement
import ca.oculair.baken.data.node.carrier.turn.serveHolderRecords
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.joinwriter.turn.sendPendingHolderRecords
import ca.oculair.baken.data.node.joinwriter.turn.serveJoinedHolder
import ca.oculair.baken.data.node.managed.turn.HolderTurnResult
import ca.oculair.baken.data.node.managed.turn.HolderTurns
import ca.oculair.baken.data.node.managed.routing.HolderResolver
import ca.oculair.baken.data.node.managed.routing.ManagedChatDispatcher
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.withHolderLoopback
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue

internal fun wholePath(askLimit: Long = 5_000L, agents: List<String> = listOf("a"), test: suspend WholePathRig.() -> Unit) {
    val node = File(System.getProperty("joined.test.node", ""))
    assumeTrue("Requires Windows Node and core-ffi", node.isAbsolute && node.isFile && System.getProperty("bakenCore.libraryDir") != null)
    val directory = Files.createTempDirectory("joined whole path")
    try {
        runBlocking {
            withTimeout(19_000L) { WholePathRig(this, directory, node, askLimit, agents).use { it.test() } }
        }
    } finally {
        directory.toFile().deleteRecursively()
    }
}

internal class WholePathRig(
    private val scope: CoroutineScope,
    private val directory: Path,
    private val node: File,
    askLimit: Long,
    private val agents: List<String>,
    sharedJournal: FeedJournalStore? = null,
    private val epoch: ULong = EPOCH,
) : AutoCloseable {
    private val serverKey = ByteArray(32) { (5uL + epoch).toByte() }
    private val holderKey = ByteArray(32) { (7uL + epoch).toByte() }
    private val peer = TransportPeerId(nodeIdOfSecretKey(holderKey))
    private val claimant = "a".repeat(64)
    private val turns = HolderTurns(askLimit)
    private val viewers = ConnectionRegistry()
    private var registry = TurnLedgerRegistry()
    private val script = directory.resolve("server.cjs").toFile().apply {
        val source = javaClass.getResourceAsStream("/joined-server.cjs")
            ?: Files.newInputStream(Path.of("src", "jvmTest", "resources", "joined-server.cjs"))
        writeBytes(source.use { it.readBytes() })
    }
    private var root = JoinedRoot.open(directory, true)
    private var session = startSession()
    private val feedPath = directory.resolve("feed")
    private var feed = sharedJournal ?: openFeed(feedPath)
    private var local = false
    private var heldSince = 0L
    var paceRecords = false
    private val resolver = HolderResolver({ agent -> placement(agent) }, { "local" }, { peer.value.takeIf { turns.connected(it) } })
    private val router = ManagedChatDispatcher(scope, resolver) { shell, request, accepted, current ->
        (turns.ask(shell, request, accepted, current) as? HolderTurnResult.Refused)?.reason
    }

    val remoteInput get() = router
    val journal get() = feed

    val records get() = root.holderRecords

    private fun placement(agent: AgentId) = PlacementStatus(
        agent.value, if (local) "local" else claimant, if (local) epoch + 1u else epoch, claimant,
        "active", null, if (local) "active" else "not_holder", 0uL,
    )

    private fun startSession(): JoinedSession {
        val writer = JoinedWriter("whole-path", { true }, { true }, { true }) {
            JoinedNode(root, node, script, 300_000L).start(emptyMap(), registry)
        }
        return JoinedSession(writer, records, scope, commitIdleMs = TEST_COMMIT_IDLE_MS).also {
            it.bindPlacements(registry, claimant)
            it.applyRows(agents.map { agent ->
                LocalPlacement("test", agent, claimant, epoch, claimant, "active", null, "active", false, false)
            })
            it.onActive(startImmediately = false)
            it.start { true }
        }
    }

    private fun openFeed(path: Path?) = FeedJournalStore(path).also {
        FeedPusher(scope, it, { key -> viewers.viewersFor(key.value) }, viewers::isViewed)
    }

    fun reopenFeed() { feed = openFeed(feedPath) }
    fun disableFeedStorage() { feed = openFeed(null) }

    fun reopenHolder() {
        close()
        root = JoinedRoot.open(directory, false)
        registry = TurnLedgerRegistry()
        session = startSession()
    }

    suspend fun online(test: suspend () -> Unit) {
        val handler = irohHolderHandler({ it == peer.value }, ::receive)
        withHolderLoopback(handler, serverKey, holderKey, peer, ::serve) {
            awaitState { turns.connected(peer.value) }
            test()
        }
    }

    private suspend fun receive(link: HolderLink): Unit = coroutineScope {
        launch { turns.serve(link) }
        link.records { stream ->
            serveHolderRecords({ stream.readFrame(HOLDER_RECORD_FRAME_BYTES) }, {
                stream.writeFrame(it, HOLDER_RECORD_FRAME_BYTES)
            }, feed.holderRecordSink) { HolderRecordPlacement.Current }
        }
    }

    private suspend fun serve(link: HolderLink): Unit = coroutineScope {
        launch {
            link.records { stream ->
                val exchange = HolderRecordExchange({ stream.readFrame(HOLDER_RECORD_FRAME_BYTES) }, {
                    stream.writeFrame(it, HOLDER_RECORD_FRAME_BYTES)
                })
                sendPendingHolderRecords(records) { key, next ->
                    if (paceRecords) delay(COMMIT_STEP_MS)
                    exchange.exchange(key) { mark -> next(mark).let { if (paceRecords) it.take(1) else it } }
                }
            }
        }
        serveJoinedHolder(link, session.turnExecutor)
    }

    suspend fun send(agent: String = "a", client: String = "client"): TurnInputAcknowledgement {
        awaitState { session.snapshot().childRunning }
        return checkNotNull(router.send(input(agent, client)))
    }

    fun hold() {
        root.backend.resolve("hold-turn").toFile().createNewFile()
        trackSubmissions()
    }

    fun trackSubmissions() {
        root.backend.resolve("track-client-id").toFile().createNewFile()
    }

    suspend fun begin() {
        hold()
        assertTrue(send().accepted)
        heldSince = System.nanoTime()
    }

    fun heldForAskLimit() = System.nanoTime() - heldSince >= SHORT_ASK_MS * 1_000_000
    fun release() { assertTrue(Files.deleteIfExists(root.backend.resolve("hold-turn"))) }
    fun submissions() = root.backend.resolve("submitted-client-ids").toFile().readLines()
    fun page(agent: String = "a") = feed.page(JournalKey.of(AgentId(agent), CONVERSATION), null, 100).entries

    suspend fun waitPage(agent: String = "a", ready: (List<FeedDelta>) -> Boolean): List<FeedDelta> {
        var rows = page(agent)
        while (!ready(rows)) {
            delay(POLL_MS)
            rows = page(agent)
        }
        return rows
    }

    suspend fun completed(agent: String = "a", client: String = "client"): List<FeedDelta> {
        val rows = waitPage(agent) { it.any { row -> row.kind == CLOSED } }
        val replyTypes = rows.mapNotNull { it.field("message_type") }.filterNot { it == "user_message" }
        assertEquals(listOf("assistant_message", "stop_reason"), replyTypes)
        assertEquals("Hello world", rows.assistant())
        assertEquals("cm-user-$client", rows.single { it.field("message_type") == "user_message" }.field("id"))
        assertEquals("true", rows.single { it.kind == CLOSED }.field("terminal_observed"))
        return rows
    }

    suspend fun queueOffline() {
        online { begin(); waitPage { it.assistant() == "Hello " } }
        release()
        awaitOfflineClose()
    }

    suspend fun awaitOfflineClose() {
        val key = HolderRecordKey(AgentId("a"), CONVERSATION, epoch)
        awaitState { records.after(key, 0, 100).any { it is HolderRecord.Closed } }
    }

    fun checkpoint() { registry.stopBeforeCheckpoint(AgentId("a")) }
    suspend fun awaitMoveFence() { awaitState { session.moving } }

    fun returnToHost() { local = true }

    suspend fun appendLocalTurn() {
        returnToHost()
        assertFalse(router.handles(input("a", "local")))
        feed.openTurn(AgentId("a"), CONVERSATION, "local").apply {
            append("""{"message_type":"user_message","id":"cm-user-local","otid":"local","content":"next"}""")
            append("""{"message_type":"assistant_message","content":"local answer"}""")
            append("""{"message_type":"stop_reason","stop_reason":"end_turn"}""")
            close(true)
        }
    }

    suspend fun viewer(id: String) = WholePathViewer(id).also { viewers.register(CONVERSATION.value, it) }

    override fun close() {
        try { session.close() } finally { root.close() }
    }
}

internal class WholePathViewer(override val connectionId: String) : ViewerHandle {
    private val frames = Channel<FeedDeltaFrame>(Channel.UNLIMITED)
    override fun receivesFeedPushes() = true
    override fun adminContext() = AdminRpcRequestContext(authenticated = true, grantedCapabilities = IrohPeerCapabilities.CHAT_ROLE)
    override suspend fun writeFrame(frame: String): Boolean {
        frames.send(Json.decodeFromString<FeedDeltaFrame>(frame))
        return true
    }

    suspend fun receiveThrough(head: Long) = receiveFrom(emptyList(), head)

    suspend fun receiveFrom(seed: List<FeedDelta>, head: Long): List<FeedDelta> {
        val rows = seed.toMutableList()
        var cursor = seed.lastOrNull()?.seq ?: 0L
        while (cursor < head) {
            val frame = frames.receive()
            assertTrue(frame.afterSeq <= cursor)
            for (entry in frame.entries.filter { it.seq > cursor }) {
                if (entry.field("message_type") == "assistant_message") {
                    rows.removeAll { it.turn == entry.turn && it.field("message_type") == "assistant_message" }
                }
                rows += entry
            }
            cursor = frame.seq
        }
        return rows
    }
}

private fun input(agent: String, client: String) = AppServerCommand.Input(
    AppServerRuntimeScope(agent, CONVERSATION.value),
    AppServerInputPayload.CreateMessage(listOf(AppServerInputMessage.userText("hello", client))), client,
)

internal fun FeedDelta.field(name: String) = payload?.get(name)?.jsonPrimitive?.content
internal suspend fun awaitState(ready: () -> Boolean) { while (!ready()) delay(POLL_MS) }
internal const val CLOSED = ConversationFeedWire.KIND_TURN_CLOSED
private val CONVERSATION = ConversationId("default")
private const val EPOCH = 2uL
private const val POLL_MS = 15L

internal const val TEST_COMMIT_IDLE_MS = 1_600L
private const val COMMIT_STEP_MS = 650L
