package ca.oculair.baken.data.voice.loop

import ca.oculair.baken.data.voice.VoiceLoopConfig
import ca.oculair.baken.data.voice.VoicePhase
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import ca.oculair.baken.data.voice.loop.machine.LoopEffect
import ca.oculair.baken.data.voice.loop.machine.LoopInput
import ca.oculair.baken.data.voice.loop.machine.LoopModel
import ca.oculair.baken.data.voice.loop.machine.rules.VoiceLoopMachine
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.VoiceChatResponder
import ca.oculair.baken.data.voice.responder.VoiceChatRow
import ca.oculair.baken.data.voice.responder.VoiceRowKey
import ca.oculair.baken.data.voice.responder.VoiceRowKind
import ca.oculair.baken.data.voice.responder.VoiceRunId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TypedQueueTest {
    private val session = StaticSession()
    private val inputs = Channel<LoopInput>(Channel.UNLIMITED)
    private var model = LoopModel(VoiceLoopConfig(), phase = VoicePhase.LISTENING)
    private val spoken = mutableListOf<String>()

    private fun TestScope.listen() {
        FollowUpFeed(VoiceChatResponder(session).incoming, model.config, backgroundScope, inputs).follow(model.phase)
        runCurrent()
    }

    private fun apply(input: LoopInput) {
        val step = VoiceLoopMachine.reduce(model, input)
        model = step.model
        spoken += step.effects.filterIsInstance<LoopEffect.Speak>().map { it.segment.text.value }
    }

    private fun TestScope.reply(id: String, count: Int, done: Boolean = false) {
        val run = VoiceRunId(id)
        val state = session.rows.value
        val text = (1..count).joinToString(" ") { "Sentence $id number $it." }
        val row = VoiceChatRow(VoiceRowKey(id), VoiceRowKind.ASSISTANT_TEXT, VoiceText(text), runId = run)
        session.rows.value = state.copy(
            rows = state.rows.filterNot { it.key == row.key } + row,
            startedRuns = state.startedRuns + (ClientMessageId(id) to setOf(run)),
            activeRuns = if (done) state.activeRuns - run else state.activeRuns + run,
        )
        runCurrent()
        while (true) apply(inputs.tryReceive().getOrNull() ?: break)
    }

    private fun drain() {
        while (model.outputActive) apply(LoopInput.FromMouth(VoiceMouthEvent.Finished(model.speech.outstanding.keys.first())))
    }

    @Test
    fun fortySentencesPrefetchWithoutDroppingOrMixing() = runTest {
        listen()
        for (i in 1..40) reply("A", i)
        assertEquals(true, model.speech.outstanding.size > 1)
        reply("B", 2, done = true)
        reply("A", 40, done = true)
        drain()
        val expected = (1..40).map { "Sentence A number $it." } + (1..2).map { "Sentence B number $it." }
        assertEquals(expected.joinToString(" "), spoken.joinToString(" "))
    }

    @Test
    fun bargeInDiscardsRemainder() = runTest {
        listen()
        reply("A", 3)
        apply(LoopInput.FromEar(VoiceEarEvent.SpeechStarted))
        val before = spoken.toList()
        reply("A", 40, done = true)
        assertEquals(before, spoken)
        assertEquals(false, model.outputActive)
        assertEquals(0, model.late.held.size)
    }
}
