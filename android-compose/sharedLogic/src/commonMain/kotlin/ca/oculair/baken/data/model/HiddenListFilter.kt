package ca.oculair.baken.data.model

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The ONE rule for what user-facing agent and
 * conversation LISTS leave out. Every list source applies it at the point it
 * decodes a list; opening an agent or conversation by id (deep links, a
 * subagent's own chat) never goes through it.
 *
 * Mirrors the App Server's own default (`normalizeAgentHiddenFlag`,
 * `include_hidden`), so it is a guard for paths that bypass that default (the
 * host's on-disk readers), not a second policy.
 */
internal object HiddenListFilter {
    private val SUBAGENT_TAG_PREFIXES = listOf("type:", "parent:")

    /** The App Server's subagent marker tag (`LETTA_CODE_SUBAGENT_TAG`). */
    private const val SUBAGENT_ROLE_TAG = "role:subagent"

    /**
     * Hidden when `hidden == true`, or when `hidden` is unset and the tags mark
     * a subagent (`type:` / `parent:` prefixes, or exactly `role:subagent`).
     * An explicit `false` always wins. Other `role:` tags (tester, coder, ...)
     * are ordinary agents.
     */
    fun isHidden(agent: Agent): Boolean = when (agent.hidden) {
        true -> true
        false -> false
        null -> agent.tags.any(::isSubagentTag)
    }

    fun isHidden(conversation: Conversation): Boolean = conversation.hidden == true

    /**
     * A listed conversation row that belongs to no agent (`agent_id` absent, null or blank). The
     * Letta API's ephemeral conversations are these: letta-code makes one for each one-shot
     * subagent / workflow worker (`--ephemeral` headless runs, agent-free App Server runtimes,
     * the OpenAI-compatible endpoint). They are worker transcripts, never a user's chat, so no
     * list shows them; opening one by id is unaffected.
     */
    fun isAgentFreeRow(row: JsonObject): Boolean = when (val agent = row[AGENT_ID_KEY]) {
        null, JsonNull -> true
        is JsonPrimitive -> agent.isString && agent.content.isBlank()
        else -> false
    }

    private const val AGENT_ID_KEY = "agent_id"
    private const val WORK_LANE_TAG = "lane:work"
    private const val FIRST_AGENT_STARTED_TITLE = "Started by an agent"
    private val BACKGROUND_THREAD_EXACT_TAGS = setOf(
        "worker",
        "subagent",
        "quick-ask",
        "quick_ask",
    )
    private val BACKGROUND_THREAD_PREFIXES = listOf(
        "type:",
        "parent:",
        "worker:",
        "subagent:",
        "quick-ask:",
        "quick_ask:",
    )

    internal fun isEligibleFirstAgentStartedConversation(conversation: Conversation): Boolean =
        conversation.archived != true &&
            conversation.agentId.value.isNotBlank() &&
            conversation.effectiveClass != ConversationClass.AUTONOMOUS &&
            conversation.tags.none(::isBackgroundThreadTag)

    internal fun withDerivedAgentStartedTitle(conversation: Conversation): Conversation =
        if (conversation.summary.isNullOrBlank()) {
            conversation.copy(summary = FIRST_AGENT_STARTED_TITLE)
        } else {
            conversation
        }

    private fun isBackgroundThreadTag(rawTag: String): Boolean {
        val tag = rawTag.trim().lowercase()
        if (tag == WORK_LANE_TAG || tag in BACKGROUND_THREAD_EXACT_TAGS) return true
        if (BACKGROUND_THREAD_PREFIXES.any(tag::startsWith)) return true
        val valueAfterColon = tag.substringAfter(':', missingDelimiterValue = "")
        return valueAfterColon in BACKGROUND_THREAD_EXACT_TAGS
    }

    private fun isSubagentTag(tag: String): Boolean =
        tag == SUBAGENT_ROLE_TAG || SUBAGENT_TAG_PREFIXES.any(tag::startsWith)
}

/** The agents a user-facing list shows. */
fun List<Agent>.visibleInLists(): List<Agent> = filterNot(HiddenListFilter::isHidden)

/**
 * The conversations a user-facing list shows.
 *
 * Hidden conversations stay out whenever an agent already has a visible conversation. When a fresh
 * agent has no visible conversation yet and its first conversation was started by another agent
 * (not a worker, subagent, or quick-ask thread), that conversation is surfaced with a derived
 * title when its summary is missing so the owner can see and continue the work.
 */
fun List<Conversation>.visibleConversationsInLists(): List<Conversation> =
    visibleConversationsInLists(knownVisibleAgents = emptySet())

internal fun List<Conversation>.visibleConversationsInLists(
    knownVisibleAgents: Set<AgentId>,
): List<Conversation> {
    val visibleAgents = knownVisibleAgents.toMutableSet()
    forEach { conversation ->
        if (!HiddenListFilter.isHidden(conversation)) {
            visibleAgents += conversation.agentId
        }
    }
    val surfacedAgents = mutableSetOf<AgentId>()
    return mapNotNull { conversation ->
        when {
            !HiddenListFilter.isHidden(conversation) -> conversation
            conversation.agentId in visibleAgents -> null
            !HiddenListFilter.isEligibleFirstAgentStartedConversation(conversation) -> null
            surfacedAgents.add(conversation.agentId) -> HiddenListFilter.withDerivedAgentStartedTitle(conversation)
            else -> null
        }
    }
}
