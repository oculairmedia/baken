package ca.oculair.baken.data.voice.backend.port

import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.LiveVoiceBridge
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import ca.oculair.baken.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceReply
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.backend.legacy.FakeBackendCall
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.backend.wire.ToolErrorCode
import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.live.LiveClientEvents
import ca.oculair.baken.data.voice.host.v2.live.LiveEvent
import ca.oculair.baken.data.voice.host.v2.live.LiveEventType
import ca.oculair.baken.data.voice.host.v2.live.LiveItemId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The host relay talks to the backend only through the port: device events go in as contract events and plugin events come out
 * as the client's.
 */
class BackendCallRelayTest {
    private val out = mutableListOf<String>()
    private val backend = FakeBackendCall()

    private fun TestScope.relay(turns: VoiceTurns? = null) = BackendCallRelay(
        backend, target, backgroundScope, turns, { out += it }, { true },
    )

    private val target = RelayedCallTarget(VoiceCallId("call-1"), AgentId("a"), ConversationId("c"), "test")

    private fun toolCall(id: String, request: String) = BackendEvent(
        type = BackendEventType.TOOL_CALL, tMs = 1, callId = id, name = "delegate_to_chat",
        arguments = JsonObject(mapOf("request" to JsonPrimitive(request))),
    )

    @Test
    fun deviceEventsReachThePluginAsContractEventsAndAToolOutputFromADeviceDoesNot() = runTest {
        val relay = relay()
        relay.fromDevice(LiveVoiceBridge.encode(LiveClientEvents.append("AAAA")))
        relay.fromDevice(LiveVoiceBridge.encode(LiveClientEvents.truncate(LiveItemId("item-a1"), CallSample(2_880))))
        relay.fromDevice("""{"type":"conversation.item.create","item":{"type":"function_call_output","call_id":"x","output":"{}"}}""")
        relay.fromDevice("not json")
        assertEquals(listOf(BackendEventType.AUDIO_IN, BackendEventType.ITEM_TRUNCATE), backend.sent.map { it.type })
        assertEquals(2_880L, backend.sent[1].playedSamples!!.value)
    }

    @Test
    fun aToolCallIsDelegatedToTheAgentAndAnsweredWithItsReplyAndTheDeviceSeesTheRows() = runTest {
        val relay = relay(
            VoiceTurns { _, _, _, request ->
                flow {
                    emit(VoiceReply.Text("Answer to ${request.substringBefore("\n\n<system-reminder>")}"))
                    emit(VoiceReply.Finished(false))
                }
            },
        )
        relay.fromBackend(toolCall("delegate_1", "look it up"))
        runCurrent()
        val result = backend.sent.single()
        assertEquals(BackendEventType.TOOL_RESULT, result.type)
        assertEquals("Answer to look it up", result.text)
        assertEquals(listOf(LiveEventType.ITEM_CREATED, LiveEventType.ITEM_DONE), out.mapNotNull { LiveVoiceBridge.decode(it)?.type })
        assertTrue(out.none { "Answer to" in it }, "the agent's words go to the model, never to the device")
    }

    @Test
    fun aDelegationThatCannotRunIsAnsweredWithATypedErrorNeverFreeText() = runTest {
        val relay = relay(turns = null)
        relay.fromBackend(toolCall("delegate_2", "x"))
        relay.fromBackend(toolCall("delegate_2", "x"))
        runCurrent()
        assertEquals(1, backend.sent.size, "one answer per call id")
        assertEquals(BackendEventType.TOOL_ERROR, backend.sent.single().type)
        assertEquals(ToolErrorCode.UPSTREAM_UNREACHABLE, backend.sent.single().code)
    }

    @Test
    fun pluginEventsBecomeTheClientsRealtimeFramesInOrder() = runTest {
        val relay = relay()
        listOf(
            BackendEvent(type = BackendEventType.SESSION_READY, tMs = 1),
            BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 2, responseId = "resp-1", itemId = "item-a1"),
            BackendEvent(
                type = BackendEventType.REPLY_AUDIO, tMs = 3, responseId = "resp-1", itemId = "item-a1",
                sampleOffset = CallSample(0), samples = CallSample(1_920), audio = "AAAA",
            ),
            BackendEvent(type = BackendEventType.ENDED, tMs = 9),
        ).forEach { relay.fromBackend(it) }
        val types = out.map { LiveVoiceBridge.decode(it)!!.type }
        assertEquals(
            listOf(
                LiveEventType.SESSION_CREATED, LiveEventType.RESPONSE_CREATED, LiveEventType.ITEM_CREATED,
                LiveEventType.RESPONSE_AUDIO_DELTA, LiveEventType.ENDED,
            ),
            types,
        )
        val created: LiveEvent = LiveVoiceBridge.decode(out.first())!!
        assertEquals(VoiceCallId("call-1"), created.session?.callId)
    }
}
