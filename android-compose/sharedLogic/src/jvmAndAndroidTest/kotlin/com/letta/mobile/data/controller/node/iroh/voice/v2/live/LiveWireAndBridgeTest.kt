package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.host.v2.live.LiveVoiceWire
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceItemId
import com.letta.mobile.data.voice.live.LiveVoiceSampleRange
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun range(start: Long, end: Long) = LiveVoiceSampleRange(SamplePosition(start), SamplePosition(end))

/** The Realtime-shaped JSON codec: every command and event round-trips, positions stay integers, unknown frames decode to nothing. */
internal class LiveVoiceWireTest : FunSpec({
    val commands = listOf(
        LiveVoiceCommand.SessionUpdate,
        LiveVoiceCommand.CommitAudio,
        LiveVoiceCommand.CancelResponse,
        LiveVoiceCommand.CancelAutoEnd,
        LiveVoiceCommand.End,
        LiveVoiceCommand.Truncate(LiveVoiceItemId("item-3"), SamplePosition(48_001)),
        LiveVoiceCommand.Playback(listOf(range(0, 1_920), range(1_920, 3_840)), listOf(range(5_000, 5_100))),
    )
    commands.forEach { command ->
        test("command ${command::class.simpleName} round-trips") {
            LiveVoiceWire.decodeCommand(LiveVoiceWire.encode(command)) shouldBe command
        }
    }
    test("appended audio round-trips as base64 of the same bytes") {
        val decoded = LiveVoiceWire.decodeCommand(LiveVoiceWire.encode(LiveVoiceCommand.AppendAudio(byteArrayOf(1, 2, 3, -1))))
        decoded.shouldBeInstanceOf<LiveVoiceCommand.AppendAudio>().audio.toList() shouldBe listOf<Byte>(1, 2, 3, -1)
    }
    val events = listOf(
        LiveVoiceEvent.Ready, LiveVoiceEvent.SpeechStarted, LiveVoiceEvent.SpeechStopped, LiveVoiceEvent.ResponseDone,
        LiveVoiceEvent.AutoEndProposed, LiveVoiceEvent.Busy, LiveVoiceEvent.Ended,
        LiveVoiceEvent.TextDelta(LiveVoiceItemId("item-1"), "hello"),
        LiveVoiceEvent.Flush(range(48_000, 72_000)),
        LiveVoiceEvent.Error(VoiceErrorCode.BUSY),
    )
    events.forEach { event ->
        test("event ${event::class.simpleName} round-trips") {
            val decoded = LiveVoiceWire.decodeEvent(LiveVoiceWire.encode(event))
            if (event is LiveVoiceEvent.TextDelta) {
                // A plain class (it carries words, so no generated toString): compare its fields.
                val delta = decoded.shouldBeInstanceOf<LiveVoiceEvent.TextDelta>()
                delta.itemId shouldBe event.itemId
                delta.text shouldBe event.text
            } else {
                decoded shouldBe event
            }
        }
    }
    test("audio delta round-trips with its item and bytes") {
        val decoded = LiveVoiceWire.decodeEvent(LiveVoiceWire.encode(LiveVoiceEvent.AudioDelta(LiveVoiceItemId("item-2"), byteArrayOf(4, 5))))
        val delta = decoded.shouldBeInstanceOf<LiveVoiceEvent.AudioDelta>()
        delta.itemId shouldBe LiveVoiceItemId("item-2")
        delta.audio.toList() shouldBe listOf<Byte>(4, 5)
    }
    test("positions are written as integers, never fractions") {
        val frame = LiveVoiceWire.encode(LiveVoiceEvent.Flush(range(48_000, 72_000)))
        frame["start"].toString() shouldBe "48000"
        frame["end"].toString() shouldBe "72000"
    }
    test("a Realtime event name is used where one exists") {
        LiveVoiceWire.encode(LiveVoiceCommand.AppendAudio(byteArrayOf())).get("type") shouldBe JsonPrimitive("input_audio_buffer.append")
        LiveVoiceWire.encode(LiveVoiceCommand.Truncate(LiveVoiceItemId("i"), SamplePosition(1))).get("type") shouldBe JsonPrimitive("conversation.item.truncate")
        LiveVoiceWire.encode(LiveVoiceEvent.ResponseDone).get("type") shouldBe JsonPrimitive("response.done")
    }
    test("an unknown type or a malformed frame decodes to nothing") {
        LiveVoiceWire.decodeEvent(buildJsonObject { put("type", "session.teleported") }).shouldBeNull()
        LiveVoiceWire.decodeCommand(buildJsonObject { put("type", "conversation.item.truncate"); put("item_id", "i") }).shouldBeNull()
        LiveVoiceWire.decodeCommand(buildJsonObject { put("type", "conversation.item.truncate"); put("item_id", "i"); put("position", -4) }).shouldBeNull()
        LiveVoiceWire.decodeCommand(buildJsonObject { put("type", "input_audio_buffer.append"); put("audio", "!!not base64!!") }).shouldBeNull()
        LiveVoiceWire.decodeEvent(buildJsonObject { put("type", "output_audio.flush"); put("start", 10); put("end", 5) }).shouldBeNull()
        LiveVoiceWire.decodeEvent(buildJsonObject { put("start", 1) }).shouldBeNull()
    }
    test("an error code this build does not know reads as engine failed") {
        val frame = buildJsonObject { put("type", "error"); put("code", "from_the_future") }
        LiveVoiceWire.decodeEvent(frame) shouldBe LiveVoiceEvent.Error(VoiceErrorCode.ENGINE_FAILED)
    }
})

/** The duplex frame codec: kind bytes, JSON events, and what is never sent. */
internal class DuplexWireTest : FunSpec({
    test("every kind byte decodes to its frame") {
        DuplexWire.decode(byteArrayOf(0x00)) shouldBe DuplexFrame.Handshake
        DuplexWire.decode(byteArrayOf(0x01, 1, 2)).shouldBeInstanceOf<DuplexFrame.Audio>().bytes.toList() shouldBe listOf<Byte>(1, 2)
        DuplexWire.decode(byteArrayOf(0x02) + "héllo".encodeToByteArray()).shouldBeInstanceOf<DuplexFrame.Text>().text shouldBe "héllo"
        DuplexWire.decode(byteArrayOf(0x05)) shouldBe DuplexFrame.Error
        DuplexWire.decode(byteArrayOf(0x06)) shouldBe DuplexFrame.Ping
        DuplexWire.decode(byteArrayOf(0x07) + """{"type":"playback","epoch":3}""".encodeToByteArray())
            .shouldBeInstanceOf<DuplexFrame.Event>().json["epoch"] shouldBe JsonPrimitive(3)
    }
    test("an unknown kind, an empty message and a malformed event are ignored, never fatal") {
        DuplexWire.decode(byteArrayOf(0x33, 1)) shouldBe DuplexFrame.Unknown
        DuplexWire.decode(byteArrayOf()) shouldBe DuplexFrame.Unknown
        DuplexWire.decode(byteArrayOf(0x07) + "not json".encodeToByteArray()) shouldBe DuplexFrame.Unknown
    }
    test("only audio and acks are ever sent, with their kind bytes") {
        DuplexWire.encode(DuplexFrame.Audio(byteArrayOf(9)))!!.toList() shouldBe listOf<Byte>(0x01, 9)
        DuplexWire.encode(DuplexFrame.Ack(buildJsonObject { put("epoch", 1) }))!![0] shouldBe 0x08.toByte()
        DuplexWire.encode(DuplexFrame.Handshake).shouldBeNull()
        DuplexWire.encode(DuplexFrame.Unknown).shouldBeNull()
    }
    test("frames print no audio or words") {
        DuplexFrame.Audio(byteArrayOf(1, 2, 3)).toString() shouldNotContain "[1"
        DuplexFrame.Text("a private sentence").toString() shouldNotContain "private"
    }
})

/** The bridge between a transport lane and a session. */
internal class LiveVoiceBridgeTest : FunSpec({
    test("a command frame reaches the session and a session event is written as its frame") {
        val fake = FakeLiveVoiceSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lane = Channel<JsonObject>(Channel.UNLIMITED)
            val written = Channel<JsonObject>(Channel.UNLIMITED)
            val serving = scope.launchServe(LiveVoiceBridge(fake), lane, written)
            fake.handshake()
            withTimeout(3_000) { written.receive() } shouldBe LiveVoiceWire.encode(LiveVoiceEvent.Ready)
            lane.send(LiveVoiceWire.encode(LiveVoiceCommand.AppendAudio(byteArrayOf(7))))
            lane.send(LiveVoiceWire.encode(LiveVoiceCommand.End))
            withTimeout(3_000) { written.receive() } shouldBe LiveVoiceWire.encode(LiveVoiceEvent.Ended)
            withTimeout(3_000) { serving.join() }
            fake.received().map { it.toList() } shouldBe listOf(listOf<Byte>(7))
        } finally {
            scope.cancel()
        }
    }
    test("a frame that is not a command is answered with a rejected error and the call goes on") {
        val fake = FakeLiveVoiceSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lane = Channel<JsonObject>(Channel.UNLIMITED)
            val written = Channel<JsonObject>(Channel.UNLIMITED)
            val serving = scope.launchServe(LiveVoiceBridge(fake), lane, written)
            lane.send(frameOf("session.teleported"))
            withTimeout(3_000) { written.receive() } shouldBe LiveVoiceWire.encode(LiveVoiceEvent.Error(VoiceErrorCode.REJECTED))
            lane.send(LiveVoiceWire.encode(LiveVoiceCommand.End))
            withTimeout(3_000) { written.receive() } shouldBe LiveVoiceWire.encode(LiveVoiceEvent.Ended)
            withTimeout(3_000) { serving.join() }
        } finally {
            scope.cancel()
        }
    }
    test("the lane ending ends the call") {
        val fake = FakeLiveVoiceSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val lane = Channel<JsonObject>(Channel.UNLIMITED)
            val written = Channel<JsonObject>(Channel.UNLIMITED)
            val serving = scope.launchServe(LiveVoiceBridge(fake), lane, written)
            lane.close()
            withTimeout(3_000) { serving.join() }
        } finally {
            scope.cancel()
        }
    }
})

private fun CoroutineScope.launchServe(bridge: LiveVoiceBridge, lane: Channel<JsonObject>, written: Channel<JsonObject>): Job =
    launch { bridge.serve(lane.receiveAsFlow()) { written.send(it) } }
