package ca.oculair.baken.testutil

import ca.oculair.baken.data.model.UserMessage
import kotlinx.serialization.json.JsonPrimitive

object TestMessageFactory {
    fun userMessage(id: String = "message-1", content: String = "hello"): UserMessage = UserMessage(
        id = id,
        contentRaw = JsonPrimitive(content),
    )
}
