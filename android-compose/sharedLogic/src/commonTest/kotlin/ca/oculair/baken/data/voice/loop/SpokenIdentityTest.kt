package ca.oculair.baken.data.voice.loop

import ca.oculair.baken.data.voice.VoiceLoopConfig
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTimelineId
import ca.oculair.baken.data.voice.engine.VoiceReplyEvent
import ca.oculair.baken.data.voice.loop.machine.ReplySignal
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SpokenIdentityTest {
    @Test
    fun pendingWordsAndWholeSegmentsKeepTheirOriginalRows() = runTest {
        val first = VoiceTimelineId("first")
        val second = VoiceTimelineId("second")
        val ready = VoiceTimelineId("ready")
        val spoken = mutableListOf<VoiceTimelineId?>()
        val reader = ReplyForwarder(VoiceLoopConfig()) { if (it is ReplySignal.Segment) spoken.add(it.messageId) }
        reader.forward(VoiceReplyEvent.Text(VoiceText("Same"), first))
        reader.forward(VoiceReplyEvent.Text(VoiceText("Same"), second))
        reader.forward(VoiceReplyEvent.Segment(VoiceText("Same"), ready))
        reader.forward(VoiceReplyEvent.Completed)
        assertEquals(listOf(first, second, ready), spoken.toList())
    }
}
