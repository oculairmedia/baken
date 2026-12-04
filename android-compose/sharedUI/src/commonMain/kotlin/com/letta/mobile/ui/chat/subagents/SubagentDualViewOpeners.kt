package com.letta.mobile.ui.chat.subagents

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.subagents.SubagentDispatchTarget
import com.letta.mobile.data.subagents.SubagentView
import com.letta.mobile.data.subagents.SubagentViewLabel
import com.letta.mobile.data.subagents.subagentViewForDispatch
import com.letta.mobile.data.subagents.subagentViewOf
import com.letta.mobile.data.subagents.toSubagentView
import com.letta.mobile.runtime.ToolCallId
import com.letta.mobile.ui.chat.session.ChatSurfaceHost

/*
 * letta-mobile-zxk2n.8: every way into a subagent's conversation, bound to one dual view, so the
 * roster, the rings and the timeline rows open the same view the same way on every client.
 */

/** The roster's "View conversation": opens the row's conversation beside the parent, after [beforeOpen] (show the chat). */
fun SubagentDualViewHolder.rosterOpener(beforeOpen: () -> Unit = {}): OpenSubagentConversation = { item ->
    item.toSubagentView()?.let { view ->
        beforeOpen()
        open(view)
    }
}

/**
 * A ring's or the todo sheet's "view conversation", handed the child's agent and conversation: it
 * opens beside the parent, labelled from the registry [entries] when they list the child.
 */
fun SubagentDualViewHolder.conversationOpener(entries: () -> List<SubagentEntry>): (String, String) -> Unit = { agent, conversation ->
    val entry = entries().firstOrNull { it.subagentAgentId == agent }
    val label = SubagentViewLabel.of(entry?.description, entry?.subagentType, listOf(agent))
    subagentViewOf(AgentId(agent), ConversationId(conversation), label)?.let(::open)
}

/**
 * The page's [ChatSurfaceHost.openSubagent] with a dual view: a tapped dispatch (or its report, or
 * an agent task's chip above the composer) opens its subagent beside the parent once [entries] name
 * the child's conversation ([subagentViewForDispatch]), found by its tool call or task id, else (a Letta
 * run only, never an external one) by the newest run with the same description. A subagent whose conversation is not known yet opens nothing.
 */
fun ChatSurfaceHost.withSubagentDualView(holder: SubagentDualViewHolder, entries: () -> List<SubagentEntry>): ChatSurfaceHost =
    copy(
        openSubagent = { call, agent, description ->
            if (call.isNotBlank()) {
                val known = entries()
                val target = SubagentDispatchTarget(ToolCallId(call), agent?.takeIf { it.isNotBlank() }?.let(::AgentId), description)
                (known.subagentViewForDispatch(target) ?: known.viewByDescription(description))?.let(holder::open)
            }
        },
    )

/**
 * Opens an external coding agent's status view (Claude Code, Codex: no Letta conversation) for the
 * dispatch [call], found in [entries] by its tool call or task id; true when it opened one. A Letta
 * run, or a run [entries] have not resolved, opens nothing here, so a caller keeps its own route for it.
 */
fun SubagentDualViewHolder.openExternalDispatch(
    entries: List<SubagentEntry>,
    call: ToolCallId,
    childAgent: AgentId?,
    description: String,
): Boolean {
    val view = entries.subagentViewForDispatch(SubagentDispatchTarget(call, childAgent, description))
    if (view == null || view.conversationId != null) return false
    open(view)
    return true
}

/**
 * A tapped dispatch on a page whose own route is [otherwise] (Android's todo sheet): an external
 * coding agent's run opens its status view in this dual view ([openExternalDispatch]); a Letta run,
 * a run [entries] have not resolved, or a page without a dual view keeps [otherwise].
 */
fun SubagentDualViewBinding?.openDispatchOr(
    entries: List<SubagentEntry>,
    target: SubagentDispatchTarget,
    otherwise: () -> Unit,
) {
    val opened = this?.holder?.openExternalDispatch(entries, target.dispatch, target.childAgent, target.description.orEmpty())
    if (opened != true) otherwise()
}

/**
 * The dispatch a tapped chip names by its raw wire values: [call]'s tool call id, the child agent
 * when [childAgent] is not blank, and its [description].
 */
fun subagentDispatchTarget(call: String, childAgent: String?, description: String): SubagentDispatchTarget =
    SubagentDispatchTarget(ToolCallId(call), childAgent?.takeIf { it.isNotBlank() }?.let(::AgentId), description)

/**
 * The newest Letta run described as [description], for a caller that knows the run only by its
 * words. An external coding agent's run (no conversation) is never matched here: it is found by its
 * tool call or task id alone ([subagentViewForDispatch], as [openExternalDispatch] does), so a fresh
 * chip whose id is not registered yet cannot open an older finished run that shares its description.
 */
private fun List<SubagentEntry>.viewByDescription(description: String): SubagentView? {
    if (description.isBlank()) return null
    return asReversed().firstNotNullOfOrNull { entry ->
        if (entry.description != description) return@firstNotNullOfOrNull null
        subagentViewForDispatch(SubagentDispatchTarget(ToolCallId(entry.toolCallId), null, description))
            ?.takeIf { it.conversationId != null }
    }
}
