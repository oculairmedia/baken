package ca.oculair.baken.data.controller.node.iroh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Per-peer agent scope: a device paired with an invite
 * that named agents may only address those agents.
 *
 * Enforcement is centralized here so it cannot be forgotten by a handler:
 *  - requests: any admin_rpc params / runtime frame naming an out-of-scope
 *    `agent_id` (top level or under `runtime`; all of them) are denied before dispatch;
 *  - results: listings (`agent.list`, `conversation.list`, `cron.list`, …) drop rows that
 *    belong to out-of-scope agents.
 *
 * Conversation-addressed requests (any `conversation_id`, top level or under
 * `runtime`) are resolved to their host-recorded owner by
 * [AdminRpcRouter.conversationsInScope] before dispatch or viewer observation, and requests that name one agent's
 * record by its own id (a memory block, a scheduled task) by the owner their handler registered with
 * [registerOwned].
 */
object AgentScopeGuard {
    const val DENIED = "forbidden: agent not in this device's scope"

    private val AGENT_ID_KEYS = listOf("agent_id", "agentId", ca.oculair.baken.data.compaction.CHECK)
    // `tasks` is cron.list's rows and `scheduled_messages` schedule.list's: each row names its agent.
    private val LIST_KEYS = listOf("agents", "conversations", "items", "data", "tasks", "scheduled_messages")

    /**
     * Every agent a runtime/admin frame names: the top-level `agent_id` and `runtime.agent_id`,
     * each in either spelling. Admin handlers act on the top-level id; relayed runtime frames
     * (`input`, `abort_message`, queue controls) decode and act on `runtime.agent_id`. Checking
     * only the first one found let an in-scope top-level id smuggle an out-of-scope runtime id.
     */
    fun agentIdsOf(frame: JsonObject?): Set<String> {
        val carriers = listOfNotNull(frame, frame?.get("runtime") as? JsonObject)
        return carriers.flatMapTo(mutableSetOf()) { carrier -> AGENT_ID_KEYS.mapNotNull { carrier.stringField(listOf(it)) } }
    }

    /**
     * Unrestricted peers (null scope) and frames naming no agent pass. A scoped peer's frame
     * passes only when it names exactly one agent and that agent is in scope: no legitimate
     * frame carries two different agent ids, so disagreeing carriers are denied outright
     * rather than guessing which one the handler will act on.
     */
    fun allowsParams(scope: Set<String>?, params: JsonObject?): Boolean {
        if (scope == null) return true
        val ids = agentIdsOf(params)
        return ids.size <= 1 && ids.all { IrohPeerCapabilities.isAgentInScope(scope, it) }
    }

    /** Every conversation a runtime/admin frame names: top level and under `runtime`, in either spelling. */
    internal fun conversationIdsOf(frame: JsonObject?): Set<String> =
        listOfNotNull(frame, frame?.get("runtime") as? JsonObject).flatMapTo(mutableSetOf()) { carrier ->
            listOf("conversation_id", "conversationId").mapNotNull { carrier.stringField(listOf(it)) }
        }

    fun filterResult(scope: Set<String>?, method: String, result: JsonElement): JsonElement {
        if (scope == null) return result
        return when (result) {
            is JsonArray -> filterArray(scope, method.startsWith("agent."), result)
            is JsonObject -> filterListFields(scope, method, result)
            else -> result
        }
    }

    private fun filterListFields(scope: Set<String>, method: String, result: JsonObject): JsonObject {
        if (LIST_KEYS.none { result[it] is JsonArray }) return result
        return JsonObject(
            result.mapValues { (key, value) ->
                when {
                    key !in LIST_KEYS || value !is JsonArray -> value
                    method == "cron.list" && key == "tasks" -> JsonArray(value.filter { taskInScope(scope, it) })
                    else -> filterArray(scope, method.startsWith("agent."), value)
                }
            },
        )
    }

    // A cron task can expose the prompt. Both spellings of the owner must agree when present.
    private fun taskInScope(scope: Set<String>, row: JsonElement): Boolean {
        val task = row as? JsonObject ?: return false
        val owners = AGENT_ID_KEYS.mapNotNull { task[it] }.distinct()
        val owner = owners.singleOrNull() as? JsonPrimitive ?: return false
        return owner.isString && owner.content.isNotBlank() && owner.content in scope
    }

    private fun filterArray(scope: Set<String>, isAgentMethod: Boolean, rows: JsonArray): JsonArray =
        JsonArray(rows.filter { row -> rowInScope(scope, isAgentMethod, row) })

    private fun rowInScope(scope: Set<String>, isAgentMethod: Boolean, row: JsonElement): Boolean {
        val obj = row as? JsonObject ?: return true
        val owner = obj.stringField(AGENT_ID_KEYS)
            ?: if (isAgentMethod) obj.stringField(listOf("id")) else null
        return owner == null || owner in scope
    }

    private fun JsonObject.stringField(keys: List<String>): String? =
        keys.firstNotNullOfOrNull { key -> (this[key] as? JsonPrimitive)?.contentOrNull }
}
