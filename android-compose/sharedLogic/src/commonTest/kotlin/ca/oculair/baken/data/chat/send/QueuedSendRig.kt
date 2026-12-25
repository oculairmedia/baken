package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.chat.stop.RunningReplyStop
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

internal val QUEUED_SEND_CONVERSATION = QueueConversationId("conv-1")
internal const val QUEUED_SEND_RETRY_MS = 50L
internal const val QUEUED_SEND_HOLD_MS = 1_000L

/** A transport whose turn and Stop answers the test decides. */
internal class ScriptedQueuedTurns(var busy: Boolean, private val queue: ChatSendQueue) : QueuedSendTurns {
    private val lock = Mutex()
    var accept = true
    var dispatchFailure: Throwable? = null
    val attempts = mutableListOf<QueuedChatSend>()
    val visibleCounts = mutableListOf<Int>()
    val dispatched = mutableListOf<String>()
    val composerClears = mutableListOf<Boolean>()
    val aborted = mutableListOf<QueueConversationId>()
    var stopAnswer = RunningReplyStop.Accepted
    var stopGate: CompletableDeferred<Unit>? = null
    val refusals = mutableListOf<QueueConversationId>()

    override suspend fun <T> serialized(block: suspend () -> T): T = lock.withLock { block() }
    override fun hasActiveTurn(conversationId: QueueConversationId): Boolean = busy
    override suspend fun stopRunningReply(conversationId: QueueConversationId): RunningReplyStop {
        if (!busy) return RunningReplyStop.Idle
        aborted += conversationId
        stopGate?.await()
        return stopAnswer
    }
    override fun steerRefused(conversationId: QueueConversationId) { refusals += conversationId }
    override suspend fun dispatch(item: QueuedChatSend, clearComposer: Boolean): Boolean {
        attempts += item
        val queued = queue.queueFor(item.conversationId).items
        visibleCounts += queued.size + dispatched.count { text -> queued.none { it.text == text } }
        dispatchFailure?.let { throw it }
        if (!accept) return false
        dispatched += item.text
        composerClears += clearComposer
        busy = true
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
/** The queue driver over [ScriptedQueuedTurns], in virtual time. */
internal class QueuedSendRig(
    val scope: TestScope,
    val queue: ChatSendQueue,
    val turns: ScriptedQueuedTurns,
    val driver: QueuedSendDriver,
) {
    suspend fun enqueue(text: String, conversationId: QueueConversationId = QUEUED_SEND_CONVERSATION) {
        turns.serialized { driver.enqueueLocked(QueuedChatSend(QueuedSendId("otid-$text"), conversationId, text)) }
    }

    /** The running turn ends: its terminal is seen and the transport retires it. */
    suspend fun finishTurn(conversationId: QueueConversationId = QUEUED_SEND_CONVERSATION) {
        turns.busy = false
        turnFinished(conversationId)
    }

    /** Only the terminal is seen; the transport may still report the turn. */
    suspend fun turnFinished(conversationId: QueueConversationId = QUEUED_SEND_CONVERSATION) {
        turns.serialized { driver.onTurnFinishedLocked(conversationId) }
        scope.runCurrent()
    }

    fun queuedTexts() = queue.queueFor(QUEUED_SEND_CONVERSATION).items.map { it.text }

    /** The wrapper bounced [text]'s send off another client's turn. */
    suspend fun holdForOtherClient(text: String, ownTurnEnding: Boolean = false) {
        val send = QueuedChatSend(QueuedSendId("otid-$text"), QUEUED_SEND_CONVERSATION, text)
        turns.serialized { driver.holdForOtherClientLocked(send, ownTurnEnding) }
    }

    /** A terminal this device does not own reached the coordinator. */
    suspend fun foreignTerminal() {
        turns.serialized { driver.onForeignTerminalLocked() }
        scope.runCurrent()
    }
}

internal fun TestScope.rig(busy: Boolean): QueuedSendRig {
    val queue = ChatSendQueue()
    val turns = ScriptedQueuedTurns(busy, queue)
    val driverScope: CoroutineScope = backgroundScope
    return QueuedSendRig(this, queue, turns, QueuedSendDriver(
        driverScope, queue, turns,
        QueuedSendDriver.DrainRetry(delayMs = QUEUED_SEND_RETRY_MS),
        OtherClientHold.Backoff(initialMs = QUEUED_SEND_HOLD_MS, maxMs = QUEUED_SEND_HOLD_MS * 4),
    ))
}
