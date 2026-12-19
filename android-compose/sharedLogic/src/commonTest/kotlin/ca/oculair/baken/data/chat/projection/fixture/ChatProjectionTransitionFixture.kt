package ca.oculair.baken.data.chat.projection.fixture

import ca.oculair.baken.data.chat.projection.ChatMessageListChange
import ca.oculair.baken.data.timeline.DeliveryState
import ca.oculair.baken.data.timeline.Role
import ca.oculair.baken.data.timeline.TimelineEvent
import ca.oculair.baken.data.timeline.TimelineMessageType
import ca.oculair.baken.data.timeline.parseTimelineInstant

internal object StreamingTransitionFixture {
    private val instant = parseTimelineInstant("2026-08-16T01:00:00Z")
    private val user = TimelineEvent.Confirmed(
        position = 0.0,
        otid = "otid-transition-user",
        content = "hello",
        serverId = "transition-user",
        messageType = TimelineMessageType.USER,
        date = instant,
        runId = null,
        stepId = null,
    )
    private val pending = TimelineEvent.Local(
        position = 1.0,
        otid = "transition-assistant",
        content = "H",
        role = Role.ASSISTANT,
        sentAt = instant,
        deliveryState = DeliveryState.SENDING,
        messageType = TimelineMessageType.ASSISTANT,
    )
    private val growing = pending.copy(content = "Hello")
    private val settled = growing.copy(deliveryState = DeliveryState.SENT)
    private val rewrittenHistory = user.copy(content = "hello edited")

    val sequence = ProjectionTransitionSequence(
        id = "append-replace-and-full-rebuild",
        frames = listOf(
            ProjectionFrame(listOf(user), ChatMessageListChange.Full),
            ProjectionFrame(listOf(user, pending), ChatMessageListChange.AppendTail),
            ProjectionFrame(listOf(user, growing), ChatMessageListChange.ReplaceTail),
            ProjectionFrame(listOf(user, settled), ChatMessageListChange.ReplaceTail),
            ProjectionFrame(listOf(rewrittenHistory, settled), ChatMessageListChange.Full),
        ),
    )
}
