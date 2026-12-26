package ca.oculair.baken.data.chat.branch

import ca.oculair.baken.data.catalog.lineage.CatalogLineageWire
import ca.oculair.baken.data.catalog.lineage.ConversationParent
import ca.oculair.baken.data.catalog.lineage.LineageEdge
import ca.oculair.baken.data.catalog.lineage.LineageKind
import ca.oculair.baken.data.catalog.lineage.LineageRecordParams
import ca.oculair.baken.data.catalog.lineage.LineageTreeParams
import ca.oculair.baken.data.catalog.lineage.LineageTreeResult
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** One client branch to record: [conversation] made from [parent] of [agent], at [message] when it has one. */
data class LineageBranch(
    val agent: AgentId,
    val conversation: ConversationId,
    val parent: ConversationId,
    val kind: LineageKind,
    val message: MessageId? = null,
)

/** The host's lineage routes over one connection; [supported] is whether the host advertised them. */
interface CatalogLineageLink {
    val supported: Boolean

    /** One `admin_rpc` call; throws with the host's refusal. */
    suspend fun call(method: String, params: JsonObject): JsonElement?
}

/** A refusal of a lineage route, carrying only the host's code. */
internal class CatalogLineageException(code: String) : Exception(code)

/**
 * Every conversation's parent as the host-held catalog session tree records it (catalog-v1 §6.4), the
 * one lineage every device reads: forks, edits, reruns and asides a person made, subagent
 * conversations and memory divergences alike. A branch is recorded on the host through [record]; the
 * device keeps no lineage of its own, only the trees it last [refresh]ed, in memory. A host without
 * the routes ([CatalogLineageLink.supported] false), or with no catalog running, shows no parents.
 *
 * [link] is read per call, since the connected host can change. [failure] is the last refusal's code
 * (null after a success), the health signal of a tree that stopped answering; it never carries an id.
 */
class CatalogLineage(private val link: () -> CatalogLineageLink?) {
    private val trees = MutableStateFlow<Map<AgentId, List<LineageEdge>>>(emptyMap())
    private val _parents = MutableStateFlow<Map<String, ConversationParent>>(emptyMap())

    /** Each known branch's parent, by conversation id. */
    val parents: StateFlow<Map<String, ConversationParent>> = _parents.asStateFlow()

    private val _failure = MutableStateFlow<String?>(null)

    /** The host's code for the last call that failed, or null once one succeeds. */
    val failure: StateFlow<String?> = _failure.asStateFlow()

    /**
     * Asks the holder to record [branch]; false when the host has no lineage, is out of reach or
     * refused it. Only a cancellation throws.
     */
    suspend fun record(branch: LineageBranch): Boolean {
        val current = link()?.takeIf { it.supported } ?: return false
        val params = LineageRecordParams(
            agentId = branch.agent.value,
            conversationId = branch.conversation.value,
            parentId = branch.parent.value,
            kind = branch.kind.wire,
            messageId = branch.message?.value,
        )
        val recorded = attempt { current.call(CatalogLineageWire.RECORD, json.encodeToJsonElement(params).jsonObject) ?: Unit } != null
        if (recorded) remember(branch.agent, LineageEdge(params.conversationId, params.parentId, params.kind))
        return recorded
    }

    /** Reads [agent]'s tree from the host and shows its parents; keeps the last tree when the host cannot answer. */
    suspend fun refresh(agent: AgentId) {
        val current = link()?.takeIf { it.supported } ?: return
        val params = json.encodeToJsonElement(LineageTreeParams(agent.value)).jsonObject
        val tree = attempt {
            json.decodeFromJsonElement(LineageTreeResult.serializer(), requireNotNull(current.call(CatalogLineageWire.GET, params)))
        }
        if (tree?.available == true) replace(agent, tree.branches)
    }

    /** Drops cached edges for [conversation] after permanent deletion so it is not re-synthesized. */
    internal fun forget(conversation: ConversationId) {
        val id = conversation.value
        trees.update { current ->
            current.mapValues { (_, edges) ->
                edges.filterNot { (it.divergence?.branchConversationId ?: it.conversationId) == id }
            }
        }
        rebuildParents()
    }

    private fun remember(agent: AgentId, edge: LineageEdge) =
        replace(agent, trees.value[agent].orEmpty().filterNot { it.conversationId == edge.conversationId } + edge)

    private fun replace(agent: AgentId, edges: List<LineageEdge>) {
        trees.update { it + (agent to edges) }
        rebuildParents()
    }

    private fun rebuildParents() {
        // A divergence's stranded line lives in its branch conversation, so that is the one with the parent.
        _parents.value = trees.value.values.flatten().associate { edge ->
            (edge.divergence?.branchConversationId ?: edge.conversationId) to
                ConversationParent(edge.parentId, LineageKind.fromWire(edge.kind), edge.divergence)
        }
    }

    /** [call]'s value, or null after recording the failure; a cancellation is never swallowed. */
    private suspend fun <T : Any> attempt(call: suspend () -> T): T? = try {
        call().also { _failure.value = null }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (refused: CatalogLineageException) {
        _failure.value = refused.message
        null
    } catch (_: IllegalArgumentException) {
        _failure.value = MALFORMED
        null
    } catch (expectedUnreachable: Exception) {
        // The connection failed (a closed channel, a timeout): the tree is out of reach, and the branch stands.
        _failure.value = expectedUnreachable::class.simpleName ?: UNREACHABLE
        null
    }

    private companion object {
        const val MALFORMED = "malformed_answer"
        const val UNREACHABLE = "unreachable"

        /** Admin RPC params and results: absent optionals are left out, and newer fields are ignored. */
        val json = LettaJson.adminRpc
    }
}
