package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CompactAgentProfile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The run-time half of [CompactAgentProfile]. letta-code 0.34.14 has no agent-stored switch for the
 * skills catalog or the client toolset: `skill_sources` is per `runtime_start` and
 * `client_tool_allowlist` per input. So every [DefaultAppServerClient] (every platform, every hop)
 * learns which agents carry [CompactAgentProfile.TAG] from the agent records it sees and sends their
 * runs `skill_sources: []` and their inputs `client_tool_allowlist: CompactAgentProfile.CLIENT_TOOLS`:
 * no skills catalog in the system prompt, a few tool schemas instead of twenty.
 */
internal class CompactProfileRuntimePolicy {
    private val lock = SynchronizedObject()
    private val profiles = mutableMapOf<AgentId, Boolean>()

    /** Records whether [agent] (an agent record from the server) is compact; a record without tags says nothing. */
    fun learn(agent: JsonObject?, unknownOnly: Boolean = false) {
        val id = (agent?.get("id") as? JsonPrimitive)?.contentOrNull ?: return
        val tags = (agent["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: return
        val compact = CompactAgentProfile.isCompact(tags)
        val agentId = AgentId(id)
        synchronized(lock) {
            if (!unknownOnly || agentId !in profiles) profiles[agentId] = compact
        }
    }

    fun isCompact(agentId: AgentId?): Boolean = agentId != null && synchronized(lock) { profiles[agentId] == true }

    /** A fresh local connection may not have seen the creating or recovering client’s records. */
    suspend fun prepareLocal(
        command: AppServerCommand.RuntimeStart,
        retrieve: suspend (AppServerCommand.AgentRetrieve) -> AppServerInboundFrame.AgentRetrieveResponse,
    ) {
        val id = command.agentId ?: return
        if (synchronized(lock) { AgentId(id) in profiles }) return
        try {
            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                val response = retrieve(AppServerCommand.AgentRetrieve("${command.requestId}-profile", id))
                learn(response.agent, unknownOnly = true)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            // Optional optimization: runtime_start can still supply the agent.
            return
        }
    }

    /** [command] with no skill sources when its agent is known to be compact. */
    fun runtimeStart(command: AppServerCommand.RuntimeStart): AppServerCommand.RuntimeStart =
        if (isCompact(command.agentId?.let(::AgentId))) command.copy(skillSources = emptyList()) else command

    /**
     * The runtime_start to send again once [response] showed a compact agent that [sent] did not
     * keep free of skills; null when none is needed. Resending only updates the run's skill sources.
     */
    fun followUp(
        sent: AppServerCommand.RuntimeStart,
        response: AppServerInboundFrame.RuntimeStartResponse,
    ): AppServerCommand.RuntimeStart? {
        if (!response.success) return null
        learn(response.agent)
        val agentId = response.runtime?.agentId ?: sent.agentId
        if (!isCompact(agentId?.let(::AgentId)) || sent.skillSources == emptyList<String>()) return null
        return sent.copy(
            requestId = "${sent.requestId}$FOLLOW_UP_SUFFIX",
            agentId = agentId,
            createAgent = null,
            conversationId = response.runtime?.conversationId ?: sent.conversationId,
            createConversation = null,
            skillSources = emptyList(),
        )
    }

    /** [command] offering only the compact client tools when its agent is compact. */
    fun input(command: AppServerCommand.Input): AppServerCommand.Input {
        val payload = command.payload as? AppServerInputPayload.CreateMessage ?: return command
        if (!isCompact(AgentId(command.runtime.agentId))) return command
        return command.copy(payload = payload.copy(clientToolAllowlist = CompactAgentProfile.CLIENT_TOOLS))
    }

    private companion object {
        const val FOLLOW_UP_SUFFIX = "-compact"
    }
}
