package ca.oculair.baken.feature.chat.send

import ca.oculair.baken.data.model.BackendKind
import ca.oculair.baken.data.model.MessageContentPart
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * letta-mobile-by4vm.110.6: every Android backend (Iroh, ws://, the on-device runtime) is served by
 * the session's App Server channel, so every send takes the one channel route.
 */
class ChatSendStrategySelectorTest {
    @Test
    fun `every backend kind sends through the channel route`() = runTest {
        for (kind in BackendKind.entries) {
            val channel = Recorder()
            val selector = ChatSendStrategySelector(channel.strategy)
            val image = MessageContentPart.Image(base64 = "abc", mediaType = "image/png")

            selector.send("hello", listOf(image), ChatSendContext(explicitConversationId = "conv-1", backendKind = kind))

            assertEquals("kind=$kind", listOf(RecordedSend("hello", listOf(image))), channel.sent)
        }
    }

    private class Recorder {
        val sent = mutableListOf<RecordedSend>()
        val strategy = ChatSendStrategy(
            routeName = "channel",
            sendVia = { text, attachments -> sent += RecordedSend(text, attachments); Job() },
        )
    }

    private data class RecordedSend(
        val text: String,
        val attachments: List<MessageContentPart.Image>,
    )
}
