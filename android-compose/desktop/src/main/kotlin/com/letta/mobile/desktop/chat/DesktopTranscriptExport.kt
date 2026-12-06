package com.letta.mobile.desktop.chat

import com.letta.mobile.data.chat.display.ChatDisplayOptions
import com.letta.mobile.data.chat.display.TranscriptInput
import com.letta.mobile.data.chat.display.TranscriptMarkdown
import com.letta.mobile.data.chat.runtime.displayTitle


/** A transcript ready to save: its suggested file name and its Markdown. */
internal data class SavedMarkdown(val fileName: String, val markdown: String)

/**
 * letta-mobile-zxk2n.5 (G91): "Download transcript" on the desktop: the shared Markdown builder,
 * then the platform Save dialog (FileKit). The transcript holds the messages the window has loaded.
 */
internal object DesktopTranscriptExport {
    /** The selected conversation as a transcript, or null when no conversation is selected. */
    fun transcriptOf(state: DesktopChatSurfaceState, options: ChatDisplayOptions): SavedMarkdown? {
        val selectedId = state.selectedConversationId ?: return null
        val conversation = state.conversations.firstOrNull { it.id == selectedId } ?: return null
        val title = conversation.displayTitle()
        val markdown = TranscriptMarkdown.build(
            TranscriptInput(
                title = title,
                agentName = conversation.agentName,
                messages = state.messagesByConversationId[selectedId].orEmpty(),
                options = options,
            ),
        )
        return SavedMarkdown(TranscriptMarkdown.fileName(title), markdown)
    }
}
