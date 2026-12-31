package ca.oculair.baken.data.node.managed.routing

import ca.oculair.baken.data.controller.node.iroh.holderRequestId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.HolderTurnWire
import ca.oculair.baken.data.runtime.TurnInputAcknowledgement
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

internal class ManagedChatDispatcher(
    private val scope: CoroutineScope,
    private val resolver: HolderResolver,
    private val capacity: Int = 65_536,
    root: java.nio.file.Path? = null,
    private val dispatch: suspend (String, HolderTurnFrame.Request, () -> Unit, suspend () -> Boolean) -> String?,
) : ca.oculair.baken.data.runtime.routing.RemoteInputDispatcher<AppServerCommand.Input, TurnInputAcknowledgement, AgentId> {
    private val ledger = DispatchLedger(root)
    private val requests = linkedMapOf<RequestId, DispatchEntry>()

    override suspend fun handles(input: AppServerCommand.Input): Boolean =
        known(input) || when (resolver.resolve(AgentId(input.runtime.agentId))) {
            HolderRoute.Here, HolderRoute.Missing -> false
            else -> true
        }

    override suspend fun refusesStop(agent: AgentId): Boolean = resolver.foreign(agent)

    private fun known(input: AppServerCommand.Input) = input.holderRequestId()?.let { id ->
        synchronized(requests) { id in requests || ledger.pending(id) != null || ledger.isSpent(id) }
    } == true

    private fun existing(input: AppServerCommand.Input) = input.holderRequestId()?.let { id ->
        synchronized(requests) {
            ledger.expire(System.currentTimeMillis())
            requests[id] ?: ledger.pending(id)?.let { pin ->
                DispatchEntry(pin.target()).apply {
                    created = pin.created
                    complete(rejected("delivery unknown"))
                    settled = true
                }
            }
        }
    }

    override suspend fun send(input: AppServerCommand.Input): TurnInputAcknowledgement? {
        val previous = existing(input)

        val id = input.holderRequestId()
        if (previous?.replayable == false || id != null && synchronized(requests) { ledger.isSpent(id) }) {
            return previous?.ack?.await() ?: rejected("delivery spent")
        }
        val agent = AgentId(input.runtime.agentId)
        val target = resolver.resolve(agent)
        if (target !is HolderRoute.Remote || previous?.target?.let { it != target } == true) {
            return previous?.ack?.await() ?: rejected(if (target == HolderRoute.Here) "moving; not sent" else target.reason())
        }
        val request = input.holderRequest(target) ?: return rejected("not supported yet")
        return once(request.id, target) { ack ->
            val refusal = dispatch(
                target.shell, request.copy(createdAtMillis = ack.created), { ack.complete(TurnInputAcknowledgement.Started) },
            ) {
                resolver.resolve(request.agent) == target
            }
            ack.complete(if (refusal == null) TurnInputAcknowledgement.Started else ack.refused(refusal))
        }
    }

    private suspend fun once(
        id: RequestId, target: HolderRoute.Remote, action: suspend (DispatchEntry) -> Unit,
    ): TurnInputAcknowledgement {
        val entry = DispatchEntry(target)
        val current = synchronized(requests) {
            val prior = requests[id]
            val pinned = ledger.pending(id)
            val spent = prior == null && ledger.isSpent(id)
            if (spent || pinned != null && pinned.target() != target) return rejected("delivery unknown")
            when {
                prior != null && !prior.canRetry(target) -> prior
                prior == null && !makeRoom() -> return rejected("busy")
                else -> entry.also {
                    it.retry = pinned != null
                    it.created = pinned?.created ?: it.created
                    if (pinned == null) ledger.pin(id, target, it.created)
                    requests[id] = it
                }
            }
        }
        if (current !== entry) return current.ack.await()
        val worker = scope.launch { action(entry) }
        worker.invokeOnCompletion { settle(id, entry) }
        scope.launch {
            if (withTimeoutOrNull(ACCEPTED_MS) { entry.ack.await() } == null && entry.complete(rejected("delivery unknown"))) {
                worker.cancel()
            }
        }
        return entry.ack.await()
    }

    private fun settle(id: RequestId, entry: DispatchEntry) {
        synchronized(requests) {
            entry.complete(rejected("delivery unknown"))
            entry.settled = true
            val result = entry.resolution ?: return
            when {
                result.accepted -> ledger.finish(id)
                result.error == "delivery unknown" -> requests.remove(id, entry)
                else -> {
                    ledger.forget(id)
                    requests.remove(id, entry)
                }
            }
        }
    }

    private fun makeRoom(): Boolean {
        if (requests.size < capacity) return true
        val oldest = requests.entries.firstOrNull { it.value.settled && !it.value.replayable } ?: return false
        requests.remove(oldest.key)
        return true
    }

    private class DispatchEntry(val target: HolderRoute.Remote) {
        var retry = false
        fun canRetry(route: HolderRoute.Remote) = replayable && target == route
        fun refused(reason: String) = rejected(if (retry) "delivery unknown" else appReason(reason))

        var created = System.currentTimeMillis()
        val ack = CompletableDeferred<TurnInputAcknowledgement>()
        @Volatile var settled = false
        @Volatile var resolution: TurnInputAcknowledgement? = null
        val replayable get() = settled && resolution?.error == "delivery unknown"

        fun complete(value: TurnInputAcknowledgement): Boolean {
            synchronized(this) {
                if (resolution != null) return false
                resolution = value
                return ack.complete(value)
            }
        }
    }

    private companion object {
        const val ACCEPTED_MS = 10_000L
    }
}

private fun AppServerCommand.Input.holderRequest(target: HolderRoute.Remote): HolderTurnFrame.Request? {
    val payload = payload as? AppServerInputPayload.CreateMessage ?: return null
    val message = payload.messages.singleOrNull()
    val text = (message?.takeIf { it.role == "user" }?.content as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    val client = message?.clientMessageId?.takeUnless(String::isBlank)?.let(::RequestId) ?: return null
    val request = HolderTurnFrame.Request(checkNotNull(holderRequestId()), AgentId(runtime.agentId), ConversationId(runtime.conversationId),
        target.epoch, target.claimant, text, System.currentTimeMillis(), client)
    return runCatching { HolderTurnWire.encode(request); request }.getOrNull()
}

private fun appReason(reason: String) = when (reason.substringBefore(':')) {
    "full", "request store unavailable", "holder storage; not sent" -> "holder storage; not sent"
    "server storage; not sent" -> reason
    "busy" -> "busy"
    "holder not connected" -> "device offline; not sent"
    "wrong epoch", "moving; not sent" -> "moving; not sent"
    else -> "delivery unknown"
}

private fun rejected(reason: String) = TurnInputAcknowledgement.rejected(reason)
