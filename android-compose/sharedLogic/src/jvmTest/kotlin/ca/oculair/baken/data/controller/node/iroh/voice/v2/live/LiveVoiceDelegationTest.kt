package ca.oculair.baken.data.controller.node.iroh.voice.v2.live

import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceReply
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVoiceDelegationTest {
    private val fixture = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { it.resolve("docs/reference/contracts/fixtures/live-voice-delegation.json") }
        .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject }
    private val agent = AgentId("call-agent")
    private val conversation = ConversationId("originating-chat")
    private val output = mutableListOf<String>()
    private val statuses = mutableListOf<String>()

    @Test
    fun `delegation submits one turn to the originating chat and returns its reply`() = runTest {
        var submits = 0
        val relay = handler(VoiceTurns { a, c, _, request ->
            assertEquals(agent, a)
            assertEquals(conversation, c)
            assertEquals("Summarize our next steps.", request.substringBefore("\n\n<system-reminder>"))
            submits++
            flow {
                emit(VoiceReply.Text("Here are "))
                emit(VoiceReply.Text("the next steps."))
                emit(VoiceReply.Finished(false))
            }
        })
        assertTrue(relay.consume(event("request")))
        runCurrent()
        assertTrue(relay.consume(event("request")))
        runCurrent()
        assertEquals(1, submits)
        assertEquals(listOf(event("reply")), output)
        assertEquals(listOf("checking", "ready"), statuses)
    }

    @Test
    fun `call end cancels its running turn and sends no output`() = runTest {
        val cancelled = CompletableDeferred<Unit>()
        val relay = handler(blockingTurns(cancelled))
        assertTrue(relay.consume(event("request")))
        runCurrent()
        relay.cancel()
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertTrue(output.isEmpty())
    }

    @Test
    fun `concurrent delegation is busy and the first can still finish`() = runTest {
        val finish = CompletableDeferred<Unit>()
        var submits = 0
        val relay = handler(VoiceTurns { _, _, _, _ ->
            submits++
            flow {
                finish.await()
                emit(VoiceReply.Text("Here are the next steps."))
                emit(VoiceReply.Finished(false))
            }
        })
        assertTrue(relay.consume(event("request")))
        runCurrent()
        assertTrue(relay.consume(event("concurrent")))
        finish.complete(Unit)
        runCurrent()
        assertEquals(1, submits)
        assertEquals(listOf(event("busy"), event("reply")), output)
    }

    @Test
    fun `timeout cancels the turn and returns timeout`() = runTest {
        val cancelled = CompletableDeferred<Unit>()
        val relay = handler(blockingTurns(cancelled))
        assertTrue(relay.consume(event("request")))
        advanceTimeBy(60_001)
        assertTrue(cancelled.isCompleted)
        assertEquals(listOf(event("timeout")), output)
    }

    private fun event(key: String): String = fixture.getValue(key).toString()

    private fun TestScope.handler(turns: VoiceTurns) = LiveVoiceDelegation(
        backgroundScope, agent, conversation, turns, { output.add(it) },
        { statuses.add(Json.parseToJsonElement(it).jsonObject.getValue("item").jsonObject.getValue("phase").toString().trim('"')) },
    )

    private fun blockingTurns(cancelled: CompletableDeferred<Unit>) = VoiceTurns { _, _, _, _ ->
        flow { try { awaitCancellation() } finally { cancelled.complete(Unit) } }
    }
}
