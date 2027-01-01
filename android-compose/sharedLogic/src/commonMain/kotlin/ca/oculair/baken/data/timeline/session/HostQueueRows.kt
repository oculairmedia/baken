package ca.oculair.baken.data.timeline.session

import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.send.QueuedChatSend
import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.timeline.CanonicalPendingLocalStore
import ca.oculair.baken.data.timeline.parseTimelineInstantOrNull
import ca.oculair.baken.data.transport.appserver.AppServerQueueItem
import ca.oculair.baken.data.runtime.AppServerQueueSnapshot
import ca.oculair.baken.data.runtime.TurnRuntimeKey
import ca.oculair.baken.ui.chat.session.ChatSendQueueSource
import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.transport.appserver.AppServerTimelineTransport
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import ca.oculair.baken.data.flow.DerivedStateFlow
import ca.oculair.baken.data.timeline.CanonicalTimelineSession

/** A view of the host's queue, not a second queue. Recheck the latest snapshot on every tap. */
internal class HostQueueRows(
    private val key: TurnRuntimeKey,
    private val snapshots: StateFlow<Map<TurnRuntimeKey, AppServerQueueSnapshot>>,
    private val remove: (String, QueuedSendId) -> Unit,
    private val resumeHost: () -> Unit,
    private val pending: StateFlow<Set<String>?> = MutableStateFlow(null),
) : ChatSendQueueSource {
    override val canQueueWhileStreaming = MutableStateFlow(true)
    override val queue = combine(snapshots, pending) { state, ids ->
        project(state[key], ids)
    }.distinctUntilChanged()

    private fun project(snapshot: AppServerQueueSnapshot?, ids: Set<String>? = pending.value): ConversationSendQueue {
        if (snapshot == null) return ConversationSendQueue()
        val conversation = QueueConversationId(key.conversationId)
        val rows = snapshot.items.mapNotNull { item ->
            val name = item.clientMessageId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (ids != null && name !in ids) return@mapNotNull null
            QueuedChatSend(QueuedSendId(name), conversation, "")
        }
        return ConversationSendQueue(rows, paused = snapshot.paused || snapshot.items.any { it.paused })
    }

    private fun current(id: QueuedSendId) = snapshots.value[key]?.items?.singleOrNull {
        it.clientMessageId == id.value && pending.value?.contains(id.value) != false
    }

    override fun cancel(id: QueuedSendId) {
        current(id)?.let { remove(it.id, id) }
    }

    override fun sendNow(id: QueuedSendId) {
        if (current(id) != null) resume()
    }

    override fun resume() {
        if (project(snapshots.value[key]).paused) resumeHost()
    }
}

internal fun AppServerTimelineTransport.hostRows(
    owner: CanonicalTimelineCoordinator.Owner,
    view: ca.oculair.baken.data.timeline.CanonicalTimelinePresentation,
    scope: CoroutineScope,
    failure: suspend (String) -> Unit,
    removed: suspend (QueuedSendId) -> Unit,
): ChatSendQueueSource? {
    val target = owner.selection.scope
    val client = hostClient ?: return null
    val engine = queueEngine ?: return null
    val key = TurnRuntimeKey(target.agentId ?: return null, target.conversationId)
    val runtime = AppServerRuntimeScope(key.agentId, key.conversationId)
    val commands = QueueCommands(scope, failure)
    return HostQueueRows(
        key, engine.queueSnapshots,
        pending = owner.session.waitingIdentities(view.replayedQueue),
        remove = { item, identity -> commands.submit("Could not remove the waiting message.") {
            val result = client.removeQueueItem(AppServerCommand.RemoveQueueItem(it, runtime, item))
            if (result.success) removed(identity)
            result.success
        } },
        resumeHost = { commands.submit("Could not resume the queue.") {
            client.resumeQueue(AppServerCommand.ResumeQueue(runtime, it)).success
        } },
    )
}

/** One outstanding mutation per conversation; never queue another tap behind it. */
internal class QueueCommands(private val scope: CoroutineScope, private val failure: suspend (String) -> Unit) {
    private val busy = kotlinx.coroutines.sync.Mutex()

    fun submit(message: String, request: suspend (String) -> Boolean) {
        if (!busy.tryLock()) return
        scope.launch {
            if (!perform(request)) failure(message)
        }.invokeOnCompletion { busy.unlock() }
    }

    private suspend fun perform(request: suspend (String) -> Boolean): Boolean = try {
        request(ca.oculair.baken.data.timeline.newOtid())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cause: Exception) {
        Telemetry.error("MemoryChat", "queue.command.failed", cause)
        false
    }
}

/** A durable echo or streamed user echo supersedes a stale host snapshot. */
private fun CanonicalTimelineSession.waitingIdentities(
    replayed: StateFlow<List<CanonicalPendingLocalStore.Record>>,
): StateFlow<Set<String>> {
    fun current(): Set<String> {
        val ids = pending.value.mapTo(mutableSetOf()) { it.otid }
        replayed.value.mapTo(ids) { it.otid }
        live.value?.block?.events?.forEach { ids.remove(it.otid) }
        return ids
    }
    return DerivedStateFlow(combine(pending, live, replayed) { _, _, _ -> current() }, ::current)
}

internal fun AppServerQueueItem.replayedPrompt(receipt: String?): CanonicalPendingLocalStore.Record? {
    val identity = clientMessageId ?: return null
    if (receipt == null) return null
    if (source != "user" || kind != "message") return null
    val stamp = enqueuedAt?.takeIf { parseTimelineInstantOrNull(it) != null } ?: receipt
    val prompt = UserMessage(id = identity, contentRaw = content, date = stamp)
    return CanonicalPendingLocalStore.Record(
        identity, prompt.content, prompt.attachments, stamp, CanonicalPendingLocalStore.Delivery.Sent,
    )
}
