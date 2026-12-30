package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.managed.turn.HolderTurnResult
import ca.oculair.baken.data.node.managed.turn.HolderTurns
import ca.oculair.baken.data.node.managed.routing.HolderResolver
import ca.oculair.baken.data.node.core.device.JournalPhase
import ca.oculair.baken.data.node.core.device.snapshot
import ca.oculair.baken.data.node.managed.routing.HolderRoute
import ca.oculair.baken.data.node.managed.routing.reason
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import java.util.UUID

internal class ManagedTurnControl(
    private val host: GenerationHost,
    private val core: CoreNodeHandle,
    private val holderTurns: HolderTurns?,
    private val jobs: ManagedTurnJobs?,
) {
    private val resolver = holderResolver(core, { host }, { holderTurns })

    suspend fun answer(line: String): String? {
        val words = line.trim().split(Regex("\\s+"))
        return when (words.first()) {
            "ask" -> submitAsk(line)
            "fetch" -> submitFetch(words)
            "result" -> words.drop(1).singleOrNull()?.toLongOrNull()?.let { jobs?.result(it) }
                ?: refused("unknown result")
            "stop" -> if (words.size == 1) jobs?.stop() ?: "ok" else refused("usage: stop")
            else -> null
        }
    }

    private suspend fun submitAsk(line: String): String {
        val args = line.takeIf { it.length <= 1024 && it.all { char -> char in ' '..'~' } }
            ?.trim()?.split(Regex(" +"), limit = 3)
        val id = args?.getOrNull(1)?.takeIf(agentId::matches)
        val text = args?.getOrNull(2)
        if (id == null || text.isNullOrBlank()) return refused("usage: ask <agent> <text>")
        return start(ManagedOperation.ASK) { ask(AgentId(id), text) }
    }

    private suspend fun submitFetch(words: List<String>): String {
        val id = words.drop(1).singleOrNull()?.takeIf(agentId::matches)
            ?: return refused("usage: fetch <agent>")
        return start(ManagedOperation.FETCH) { fetchManagedAgent(core, host.initial.owner.core, AgentId(id)) }
    }

    private suspend fun start(operation: ManagedOperation, action: suspend () -> String): String =
        jobs?.start(operation, action) ?: managedTurnReply(action)

    private suspend fun ask(agent: AgentId, text: String): String {
        val target = resolver.resolve(agent)
        if (target !is HolderRoute.Remote) return refused(target.reason())
        val turns = holderTurns ?: return refused("holder not connected")
        val request = HolderTurnFrame.Request(RequestId(UUID.randomUUID().toString()), agent,
            ConversationId(IdFormats.DEFAULT_CONVERSATION_ID), target.epoch, target.claimant, text, System.currentTimeMillis())
        return managedReply(turns.ask(target.shell, request) { resolver.resolve(agent) == target })
    }

    private companion object {
        val agentId = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
    }
}

internal suspend fun fetchManagedAgent(core: CoreNodeHandle, owner: String, agent: AgentId): String = managedTurnReply {
    if (core.placement(agent)?.holderNodeId == owner) refused("agent is here")
    else ok("epoch=${core.requestMove(agent, CoreNodeId(owner))}")
}

internal suspend fun managedTurnReply(action: suspend () -> String): String = try {
    action()
} catch (_: CoreException.HolderNotReachable) {
    refused("holder not reachable")
} catch (_: CoreException.MoveRequestTimedOut) {
    managedReply(HolderTurnResult.Unknown("timed out, the move may still happen"))
} catch (failure: CoreException.Refused) {
    refused(failure.reason)
} catch (_: CoreException) {
    refused("core operation failed")
} catch (_: IllegalArgumentException) {
    refused("invalid argument")
}

private fun ok(body: String) = "$body\nok"
private fun refused(reason: String) = managedReply(HolderTurnResult.Refused(reason))

internal fun managedReply(result: HolderTurnResult): String = when (result) {
    is HolderTurnResult.Answer -> ok(result.text)
    is HolderTurnResult.Refused -> "refused: ${safeReason(result.reason)}"
    is HolderTurnResult.Unknown -> "unknown: ${safeReason(result.reason)}"
}

private fun safeReason(reason: String) = reason.filterNot(Char::isISOControl).take(240)

internal fun holderResolver(core: CoreNodeHandle, host: () -> GenerationHost?, turns: () -> HolderTurns?) =
    HolderResolver(core::placement, { host()?.initial?.owner?.core }) { coreId ->
        val journal = host()?.snapshot()
        val peer = journal?.peer?.takeIf { journal.phase == JournalPhase.COMMITTED && it.core == coreId }
        peer?.shell?.takeIf { turns()?.connected(it) == true }
    }
