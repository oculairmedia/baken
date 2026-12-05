package com.letta.mobile.data.shell

import com.letta.mobile.data.desktopshell.ConversationTabsReducer
import com.letta.mobile.data.model.ConversationId

// Tab-strip edits that only rewrite the tab state: kept beside the navigator so its own surface stays
// on navigation (open, back/forward, new chat, send).

/** Keep the preview until explicitly unpinned or closed. */
fun ShellWorkspaceNavigator.pinConversationTab(conversation: ConversationId) {
    state.tabs = ConversationTabsReducer.pin(state.tabs, state.tabs.openConversationIds.indexOf(conversation.value))
}

/** Unpin the owner-selected tab to preview, or close an inactive pinned tab. */
fun ShellWorkspaceNavigator.unpinConversationTab(conversation: ConversationId) {
    state.tabs = ConversationTabsReducer.unpin(
        state.tabs, state.tabs.pinnedConversationIds.indexOf(conversation.value), conversation == state.selectedConversationId,
    )
}

/** Reorder within the pinned group; a preview keeps its trailing position. */
fun ShellWorkspaceNavigator.reorderConversationTab(conversation: ConversationId, targetIndex: Int) {
    state.tabs = ConversationTabsReducer.reorder(state.tabs, conversation.value, targetIndex)
}
