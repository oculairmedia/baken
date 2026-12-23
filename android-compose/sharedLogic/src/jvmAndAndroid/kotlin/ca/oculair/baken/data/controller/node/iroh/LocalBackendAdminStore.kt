package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.listcache.recordFilesSignature
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.BlockId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.ConversationId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * Native admin-query tier that reads the letta-code on-disk backend
 * store DIRECTLY, replacing the lettashim HTTP proxy for reads. lettashim is not
 * a proxy — its admin queries are `admin-shim/lib/store.ts` functions reading
 * `<baseDir>/agents/{id}.json` + `<baseDir>/memfs/<agentId>/memory/system/{label}.md`. This
 * ports the `agent.list` read + the `translate.ts:agentToLettaState` projection so
 * the wrapper serves it without the shim.
 *
 * SAFE BY CONSTRUCTION, two ways:
 *  1. constructed only when [baseDir] is explicitly configured (the wrapper
 *     leaves it null unless `LETTA_LOCAL_BACKEND_DIR` is set), and every public
 *     reader returns null on ANY failure so the caller FAILS CLOSED with a typed
 *     capability error — never a fall-back dial to lettashim;
 *  2. **read-only**. Not one reader here opens a file for writing. The epic
 *     constraint is explicit — "do not run multiple writers against one
 *     local-backend root" — so admin WRITES never touch this store: they route
 *     to a native App Server command (which is the store's writer) or fail
 *     closed. See `ToolAdminHandlers` / `ScheduleAdminHandlers`.
 *
 * Field mapping is a faithful port of admin-shim `agentToLettaState` /
 * `readBlocksForAgent` — including the locked wire invariants (e.g. `metadata`
 * is `null`, not `{}`; block ids are sha256(`agentId:label`)[..24]).
 *
 * This class is a thin facade: it wires the shared [LocalBackendStoreSupport]
 * into the per-concern readers (agent / conversation / message / block / run /
 * context) and delegates each public query.
 *
 * `open` so tests in the host-endpoint address-book module can supply an
 * in-memory subclass (the [ca.oculair.baken.data.transport.iroh.HostEndpointAddressStore]
 * membership gate does not need a real on-disk backend to exercise the
 * resolve contract — see `HostEndpointAddressStoreBackendMembershipTest`).
 */
open class LocalBackendAdminStore(
    private val baseDir: File,
    /** Mirrors admin-shim's `process.env.LMSTUDIO_BASE_URL || "https://api.openai.com/v1"`. */
    lmstudioBaseUrl: String =
        System.getenv("LMSTUDIO_BASE_URL")?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL_ENDPOINT,
) {
    internal val conversationsDirectory: File = File(baseDir, LocalBackendLayout.CONVERSATIONS_DIR)
    private val support = LocalBackendStoreSupport(baseDir, lmstudioBaseUrl)
    internal val blockReader = LocalBackendBlockReader(support)
    private val agentReader = LocalBackendAgentReader(support, blockReader)
    private val conversationReader = LocalBackendConversationReader(support)
    private val messageReader = LocalBackendMessageReader(support)
    private val runReader = LocalBackendRunReader(support)
    private val contextReader = LocalBackendContextReader(support, messageReader)

    /** See [LocalBackendAgentReader.listAgentsProjected]. */
    fun listAgentsProjected(limit: Int?, offset: Int?): JsonArray? =
        agentReader.listAgentsProjected(limit, offset)

    /** See [LocalBackendAgentReader.countAgents]. */
    fun countAgents(): Int? = agentReader.countAgents()

    /**
     * A value that changes whenever what the App Server serves for an agent can have changed on disk:
     * its agent file, or its default conversation's `conversation.json` (the App Server takes the
     * agent's message ids, last run time and so its roster order from there). Null when unreadable.
     */
    open fun agentFilesSignature(): Long? = runCatching {
        support.agentIndex.signature { id -> support.defaultConversationFile(AgentId(id)) }
    }.getOrNull()

    /**
     * A value that changes whenever a conversation record (`conversations/<key>/conversation.json`,
     * which the App Server re-reads for every list) is added, removed or rewritten. Null when unreadable.
     */
    open fun conversationRecordsSignature(): Long? = runCatching {
        recordFilesSignature(File(support.baseDir, "conversations"), "conversation.json")
    }.getOrNull()

    /** See [LocalBackendAgentReader.hiddenAgentIds]. */
    open fun hiddenAgentIds(): Set<String>? = agentReader.hiddenAgentIds()

    /**
     * A recipient must have a real directory or a matching record in this backend's agents directory.
     * A file name alone is ambiguous: the base64url spelling of one id can be another bare id.
     */
    open fun agentExists(agentId: String): Boolean {
        if (agentId != agentId.trim() || !isSafeMemfsSegment(agentId)) return false
        return runCatching {
            val agents = baseDir.toPath().resolve(LocalBackendLayout.AGENTS_DIR)
            if (!Files.isDirectory(agents, NOFOLLOW_LINKS)) return@runCatching false
            val bare = agents.resolve(agentId)
            val agent = AgentId(agentId)
            (Files.isDirectory(bare, NOFOLLOW_LINKS) && bare.toRealPath().fileName.toString() == agentId) ||
                matchesAgent(agents.resolve("$agentId.json"), agent) ||
                matchesAgent(LocalBackendLayout.agentRecordFile(baseDir, agent).toPath(), agent)
        }.getOrDefault(false)
    }

    private fun matchesAgent(path: Path, agent: AgentId): Boolean {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return false
        val text = Files.newInputStream(path, NOFOLLOW_LINKS).bufferedReader().use { it.readText() }
        val record = support.json.parseToJsonElement(text) as? JsonObject
        return record?.get("id")?.stringOrNull() == agent.value
    }

    /** See [LocalBackendConversationReader.listConversationsProjected]. */
    fun listConversationsProjected(
        agentId: String?,
        archiveStatus: String?,
        limit: Int?,
        offset: Int?,
    ): JsonArray? = conversationReader.listConversationsProjected(agentId, archiveStatus, limit, offset)

    /** Read exactly one conversation's metadata, with an owner check and a bounded input. */
    fun conversationRecord(conversationId: ConversationId, agentId: AgentId): JsonObject? = runCatching {
        val resolved = messageReader.resolveConversation(conversationId.value, null) ?: return@runCatching null
        if (resolved.second != agentId.value) return@runCatching null
        val key = support.b64UrlEncode(support.conversationKey(resolved.first, agentId.value))
        val file = File(conversationsDirectory, "$key/conversation.json")
        if (!file.isFile || file.length() > MAX_CONVERSATION_RECORD_BYTES) return@runCatching null
        (support.json.parseToJsonElement(file.readText()) as? JsonObject)
            ?.takeIf { it["agent_id"]?.stringOrNull() == agentId.value }
    }.getOrNull()

    /** Missing and foreign conversations look identical; corrupt owned history must not look empty. */
    internal fun feedHistory(conversationId: ConversationId, agentId: AgentId): List<JsonObject> {
        val resolved = messageReader.resolveConversation(conversationId.value, agentId.value)
        if (resolved == null || resolved.second != agentId.value) return emptyList()
        val (internalId, owner) = resolved
        val key = support.b64UrlEncode(support.conversationKey(internalId, owner))
        val dir = File(conversationsDirectory, key)
        return try {
            if (historyOwner(File(dir, "conversation.json")) == owner) {
                messageReader.projectHistory(dir, agentId, ConversationId(internalId))
            } else emptyList()
        } catch (e: IllegalArgumentException) {
            throw java.io.IOException("Invalid feed history", e)
        } catch (e: SecurityException) {
            throw java.io.IOException("Cannot access feed history", e)
        }
    }

    private fun historyOwner(file: File): String? {
        if (java.nio.file.Files.notExists(file.toPath())) return null
        val bytes = file.inputStream().use { it.readBytesLimitedForHistory() }
        if (bytes.size > MAX_CONVERSATION_RECORD_BYTES) throw java.io.IOException("Oversized conversation record")
        val record = support.json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
        return record?.get("agent_id")?.stringOrNull() ?: throw java.io.IOException("Invalid conversation record")
    }

    private fun java.io.InputStream.readBytesLimitedForHistory(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() <= MAX_CONVERSATION_RECORD_BYTES) {
            val count = read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    /** Match one committed user message in a bounded transcript tail, without unrelated run/roster reads. */
    fun committedUserMessageId(conversationId: ConversationId, agentId: AgentId, clientId: MessageId): String? =
        messageReader.committedUserMessageId(conversationId, agentId, clientId)

    /** The newest [count] messages' ids, types and content, read from the transcript's end; null on error. */
    fun newestMessageContents(conversationId: ConversationId, count: Int): JsonArray? =
        messageReader.newestMessageContents(conversationId, count)

    /** See [LocalBackendMessageReader.listMessagesProjected]. */
    fun listMessagesProjected(
        conversationId: String,
        agentId: String?,
        page: MessagePage,
    ): JsonArray? = messageReader.listMessagesProjected(conversationId, agentId, page)

    /** See [LocalBackendBlockReader.listAllBlocks]. */
    fun listBlocksProjected(limit: Int?, offset: Int?): JsonArray? = blockReader.listAllBlocks(limit, offset)

    /** See [LocalBackendBlockReader.blockCount]. */
    fun blockCountProjected(): Int = blockReader.blockCount()

    /** The same window over the blocks of [agents] only. */
    internal fun listBlocksProjected(limit: Int?, offset: Int?, agents: Set<String>): JsonArray? =
        blockReader.listAllBlocks(limit, offset, agents)

    /** How many blocks [agents] hold together. */
    internal fun blockCountProjected(agents: Set<String>): Int = blockReader.blockCount(agents)

    /** See [LocalBackendBlockReader.getBlock]. */
    fun getBlockProjected(blockId: String): JsonObject? = blockReader.getBlock(blockId)

    /** See [LocalBackendBlockReader.ownerOf]. */
    internal fun blockOwner(block: BlockId): AgentId? = blockReader.ownerOf(block)

    /** See [LocalBackendBlockReader.blocksForAgent]. */
    fun blocksForAgentProjected(agentId: String): JsonArray = blockReader.blocksForAgent(agentId)

    /** The file holding [agentId]'s [label] block (read-only use; it need not exist); null for an unsafe name. */
    internal fun agentBlockFile(agentId: AgentId, label: String): File? =
        runCatching { blockReader.blockFile(agentId, label) }.getOrNull()

    /** See [LocalBackendRunReader.listRuns]. */
    internal fun listRunsProjected(query: RunQuery): JsonArray? = runReader.listRuns(query)

    /**
     * Set of conversationIds with at least one `active=true` run for
     * [agentId]. Used by the a2a receiver's `conversationsFor` closure to mark
     * a conversation `busy` so the router queues instead of re-triggering.
     *
     * Empty on any read failure — the router will treat every candidate as
     * idle, which is the safe default for a freshness-critical routing decision.
     *
     * **Truncation caveat (N1):** the underlying `limit = 200` is a SAFETY
     * CAP, not a page size. If an agent has more than 200 active runs we
     * return only the first 200's conversation_ids — busy conversations on
     * longer-tailed agents can be reported as idle, causing the a2a router
     * to return [Deliver][IrohAgentMessageRouter.RoutingDecision.Deliver]
     * instead of [Queue][IrohAgentMessageRouter.RoutingDecision.Queue].
     * Layer-2 fix: bump the limit (it caps the JSON page, not the disk walk)
     * or replace the boolean with a separate authoritative count store.
     * Filed as a follow-up bead; not blocking layer-1 because a `busy=false`
     * miss at most costs a same-runtime second turn, not a deliver/queue
     * correctness violation.
     */
    fun activeConversationIds(agentId: String): Set<String> = runCatching {
        val runs = runReader.listRuns(
            RunQuery(agentId = agentId, active = true, limit = 200),
        ) ?: return@runCatching emptySet()
        runs.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val prim = obj["conversation_id"] as? JsonPrimitive
            if (prim != null && prim.isString) prim.content else null
        }.toSet()
    }.getOrDefault(emptySet())

    /** See [LocalBackendRunReader.getRun]. */
    fun getRunProjected(runId: String): JsonObject? = runReader.getRun(runId)

    /** See [LocalBackendRunReader.listSteps]. */
    internal fun listStepsProjected(runId: String, query: StepQuery): JsonArray? =
        runReader.listSteps(runId, query)

    /** See [LocalBackendRunReader.runExists]. */
    fun runExists(runId: String): Boolean = runReader.runExists(runId)

    /** See [LocalBackendContextReader.agentContextProjected]. */
    fun agentContextProjected(agentId: String, conversationId: String?): JsonObject? =
        agentContextProjected(AgentContextQuery(agentId, conversationId))

    /** As above, matched to the client's streamed total when it sends one. */
    fun agentContextProjected(query: AgentContextQuery): JsonObject? = contextReader.agentContextProjected(query)

    /** See [LocalBackendContextReader.transcriptTokens]. */
    fun transcriptTokens(query: AgentContextQuery): Long? = contextReader.transcriptTokens(query)

    companion object {
        const val DEFAULT_MODEL_ENDPOINT = "https://api.openai.com/v1"
    }
}

private const val MAX_CONVERSATION_RECORD_BYTES = 1024L * 1024
