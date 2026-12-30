package ca.oculair.baken.ui.chat.surface.timeline

import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter

/** Collects a conversation reply preview without carrying rows across feed windows. */
public suspend fun CanonicalTimelinePresentation.collectReplyPreview(
    conversationId: ConversationId,
    publish: (Pair<String, List<ChatRenderItem>>?) -> Unit,
) {
    val frames = feedFrame
    if (frames == null) {
        live.filter(List<*>::isNotEmpty).collect { publish(conversationId.value to it) }
    } else {
        frames.collectReplyPreview({ it.settled }, { it.live }) { rows ->
            publish(rows?.let { conversationId.value to it })
        }
    }
}

/** Retains the last nonempty reply only while the feed window is unchanged. */
public suspend fun <Frame, Key, Row> Flow<Frame?>.collectReplyPreview(
    generation: (Frame) -> Key,
    rows: (Frame) -> List<Row>,
    publish: (List<Row>?) -> Unit,
) {
    var previous: Key? = null
    collect { frame ->
        val key = frame?.let(generation)
        val live = frame?.let(rows).orEmpty()
        if (live.isNotEmpty()) publish(live)
        else if (frame == null || key != previous) publish(null)
        previous = key
    }
}
