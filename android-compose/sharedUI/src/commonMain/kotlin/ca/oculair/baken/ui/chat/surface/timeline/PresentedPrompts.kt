package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.chat.projection.ChatRenderItem

/** A late server queue notice must not retract an already presented prompt during handover. */
@Composable
internal fun rememberUndrawnQueue(params: PagedTimelineParams, live: List<ChatRenderItem>): Set<String> {
    val queue = params.state.sendQueue
    val queued = remember(queue) { params.state.queuedPromptIdentities() }
    var presented by remember(params.presentation) { mutableStateOf(emptySet<String>()) }
    val parked = queue.queuedOnServer?.id?.value
    val hidden = if (parked != null && parked in presented) queued - parked else queued
    val current = remember(live, hidden, parked) {
        presentedPrompts(live, hidden, parked)
    }
    SideEffect { presented = current }
    return hidden
}

private fun presentedPrompts(live: List<ChatRenderItem>, hidden: Set<String>, parked: String?): Set<String> = buildSet {
    for (item in live) {
        val id = item.promptIdentity() ?: continue
        if (id !in hidden) add(id)
    }
    // The settled twin may replace the live row before the queue mark clears.
    if (parked != null && parked !in hidden) add(parked)
}

private fun ChatRenderItem.promptIdentity(): String? {
    if (this !is ChatRenderItem.Single || !isUserPrompt()) return null
    return message.clientMessageId ?: message.id
}
