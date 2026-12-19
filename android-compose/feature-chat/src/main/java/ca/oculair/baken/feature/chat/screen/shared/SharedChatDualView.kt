package ca.oculair.baken.feature.chat.screen.shared

import ca.oculair.baken.data.subagents.SubagentView
import ca.oculair.baken.feature.chat.screen.ChatScreenNavigationCallbacks
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.SubagentViewSessions
import ca.oculair.baken.ui.chat.subagents.SubagentDualViewBinding
import ca.oculair.baken.ui.chat.subagents.SubagentDualViewOptions
import ca.oculair.baken.ui.chat.subagents.conversationOpener
import ca.oculair.baken.ui.chat.surface.ChatSurfaceAppearance

/*
 * letta-mobile-zxk2n.8: Android's binding of the shared subagent dual view. The view, its read-only
 * pane and its openers are the sharedUI ones; this only maps the page's navigation onto them.
 */

/** "Open the subagent's full conversation": the subagent conversation route (never an external view). */
internal fun SharedChatPageParams.fullSubagentView(): ((SubagentView) -> Unit)? =
    navigation.onViewSubagentConversation?.let { open ->
        { view -> view.conversationId?.let { conversation -> open(view.agentId.value, conversation.value) } }
    }

/** The page's navigation with "view conversation" (rings, todo sheet, roster) opening [dualView], when there is one. */
internal fun SharedChatPageParams.dualNavigation(dualView: SubagentDualViewBinding?): ChatScreenNavigationCallbacks {
    val open = dualView?.holder?.conversationOpener { subagents.source.rosterEntriesWithHistory.value } ?: return navigation
    return navigation.copy(onViewSubagentConversation = open)
}

/** How the subagent's pane is drawn: the page's own appearance and host, below its floating header. */
internal fun SharedChatPageParams.dualViewOptions(appearance: ChatSurfaceAppearance, host: ChatSurfaceHost) =
    SubagentDualViewOptions(appearance = appearance, host = host, topInset = topChromeInset)

/** Where the dual view reads a child's conversation: the subagent source's transport. */
internal val SharedChatPageParams.viewSessions: SubagentViewSessions? get() = subagents.source.viewSessions
