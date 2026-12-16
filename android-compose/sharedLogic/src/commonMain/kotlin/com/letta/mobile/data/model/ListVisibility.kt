package com.letta.mobile.data.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// letta-mobile-fxoew.6: the ONE place that decides which agents and conversations belong in
// user-facing lists. Hidden items are still reachable by id (deep links, open-by-id); only lists
// drop them.

private val SUBAGENT_TAG_PREFIXES = listOf("type:", "parent:")

/**
 * Mirrors the server rule (`normalizeAgentHiddenFlag`): an explicit flag wins; when it is unset,
 * subagent tags (`type:<kind>` / `parent:<agentId>`) imply hidden, so servers that never set the
 * flag are covered too.
 */
val Agent.isHiddenFromLists: Boolean
    get() = hidden ?: tags.any { tag -> SUBAGENT_TAG_PREFIXES.any(tag::startsWith) }

val Conversation.isHiddenFromLists: Boolean
    get() = hidden == true

fun List<Agent>.visibleInLists(): List<Agent> = filterNot { it.isHiddenFromLists }

fun List<Conversation>.visibleInLists(): List<Conversation> = filterNot { it.isHiddenFromLists }

/**
 * A read-only [StateFlow] view of this roster without hidden agents. Computed synchronously from
 * the source so `value` never lags behind it; the source keeps every agent for by-id lookups.
 */
fun StateFlow<List<Agent>>.asVisibleAgents(): StateFlow<List<Agent>> = VisibleAgentsView(this)

private class VisibleAgentsView(private val source: StateFlow<List<Agent>>) : StateFlow<List<Agent>> {
    override val value: List<Agent> get() = source.value.visibleInLists()
    override val replayCache: List<List<Agent>> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<List<Agent>>): Nothing {
        val visible: Flow<List<Agent>> = source.map { it.visibleInLists() }.distinctUntilChanged()
        visible.collect(collector)
        error("StateFlow collection never completes")
    }
}
