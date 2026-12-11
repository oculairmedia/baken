package com.letta.mobile.data.voice.backend.relay

import com.letta.mobile.data.controller.node.iroh.voice.v2.live.LiveVoiceBridge
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.BackendCallRelay
import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.RelayedCallTarget
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.legacy.FakeBackendCall
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.base.WireEnumSerializer
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The executable half of *Live user words* in `docs/reference/contracts/voice-endpoint-v2.md`, over its fixture
 * `fixtures/voice-endpoint-v2/user-transcript-delta.json`: the plugin's `user.transcript.partial` events reach the device as
 * Realtime's `conversation.item.input_audio_transcription.delta`, the current client reads them, and a client that predates
 * the type ignores them.
 */
class LiveUserWordsContractTest {
    private val fixture: JsonObject = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, "docs/reference/contracts/fixtures/voice-endpoint-v2/user-transcript-delta.json") }.first { it.isFile }
        .let { LettaJson.wire.parseToJsonElement(it.readText()).jsonObject }

    private val hostFrames = fixture.getValue("frames").jsonArray.map { it.jsonObject }
        .filter { it.getValue("dir").jsonPrimitive.content == "host" }.map { it.getValue("event").jsonObject }

    private fun JsonObject.type() = getValue("type").jsonPrimitive.content

    @Test
    fun theRelaySendsEachPluginPartialAsTheRealtimeTranscriptionDelta() = runTest {
        val out = mutableListOf<String>()
        val target = RelayedCallTarget(VoiceCallId("call-1"), AgentId("agent"), ConversationId("chat"), "amphionlive")
        val relay = BackendCallRelay(FakeBackendCall(), target, backgroundScope, null, { out += it }, { true })
        fixture.getValue("plugin_events").jsonArray.forEach { relay.fromBackend(BackendFixtures.decode(it)) }
        assertEquals(hostFrames, out.map { LettaJson.wire.parseToJsonElement(it).jsonObject }, "the device's frames, in order")
    }

    @Test
    fun theCurrentClientReadsEveryFrameOfTheFixture() {
        for (frame in hostFrames) {
            val event = LiveVoiceBridge.decode(frame.toString())
            assertNotEquals(LiveEventType.UNKNOWN, event?.type, "the client knows ${frame.type()}")
            assertEquals(frame.type(), event?.type?.wire)
        }
    }

    @Test
    fun aClientThatPredatesTheTypeReadsItAsUnknownAndNothingElseChanges() {
        val old = WireEnumSerializer(
            "LiveEventType", LiveEventType.entries.filter { it.wire != DELTA }, { it.wire }, LiveEventType.UNKNOWN,
        )
        val types = hostFrames.map { frame -> LettaJson.wire.decodeFromJsonElement(old, frame.getValue("type")) }
        assertTrue(hostFrames.any { it.type() == DELTA }, "the fixture carries the new type")
        hostFrames.zip(types).forEach { (frame, type) ->
            if (frame.type() == DELTA) assertEquals(LiveEventType.UNKNOWN, type) else assertEquals(frame.type(), type.wire)
        }
    }

    private companion object {
        const val DELTA = "conversation.item.input_audio_transcription.delta"
    }
}
