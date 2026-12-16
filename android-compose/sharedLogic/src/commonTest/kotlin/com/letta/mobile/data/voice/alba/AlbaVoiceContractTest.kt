package com.letta.mobile.data.voice.alba

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.alba.frame.AlbaFrame
import com.letta.mobile.data.voice.alba.frame.AlbaFrameCodec
import com.letta.mobile.data.voice.alba.frame.DelegateEvent
import com.letta.mobile.data.voice.alba.frame.FlushEvent
import com.letta.mobile.data.voice.alba.frame.HelperEvent
import com.letta.mobile.data.voice.alba.frame.HelperWhat
import com.letta.mobile.data.voice.alba.frame.PlaybackEvent
import com.letta.mobile.data.voice.alba.frame.SeedEvent
import com.letta.mobile.data.voice.alba.frame.SeedFrame
import com.letta.mobile.data.voice.alba.frame.SegmentEvent
import com.letta.mobile.data.voice.alba.frame.UnknownEvent
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.AutoEndReport
import com.letta.mobile.data.voice.alba.wire.JobResponse
import com.letta.mobile.data.voice.alba.wire.JobStatus
import com.letta.mobile.data.voice.alba.wire.LeaseDenial
import com.letta.mobile.data.voice.alba.wire.LeaseFocus
import com.letta.mobile.data.voice.alba.wire.LeaseRequest
import com.letta.mobile.data.voice.alba.wire.LeaseResponse
import com.letta.mobile.data.voice.alba.wire.LiveTurnResponse
import com.letta.mobile.data.voice.alba.wire.PartialResponse
import com.letta.mobile.data.voice.alba.wire.QuickActionType
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageRoute
import com.letta.mobile.data.voice.alba.wire.TriageSeed
import com.letta.mobile.data.voice.alba.wire.TtsRequest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Decodes and re-encodes every case of every alba-voice-v1 fixture through the client wire types. */
class AlbaVoiceContractTest {
    private val fixtures: Map<String, JsonObject> =
        albaVoiceContractFixtures.mapValues { LettaJson.wire.parseToJsonElement(it.value).jsonObject }
    private val codec = AlbaFrameCodec()

    private fun cases(name: String): List<JsonObject> =
        fixtures.getValue(name).getValue("cases").jsonArray.map { it.jsonObject }

    /**
     * The JSON with every null member removed (the wire's `null` and an absent member mean the same) and every
     * number written as a double (the server writes `0` where a decoded double encodes as `0.0`).
     */
    private fun JsonElement.withoutNulls(): JsonElement = when (this) {
        is JsonObject -> JsonObject(filterValues { it !is JsonNull }.mapValues { it.value.withoutNulls() })
        is JsonArray -> JsonArray(map { it.withoutNulls() })
        is JsonPrimitive -> if (isString) this else content.toDoubleOrNull()?.let(::JsonPrimitive) ?: this
        else -> this
    }

    /** Decodes [json], encodes it again and checks that every member written came from the fixture and that decoding the result gives the same value. */
    private fun <T> assertDecodesWithoutLoss(serializer: KSerializer<T>, json: JsonElement, label: String, exact: Boolean = false): T {
        val value = LettaJson.wire.decodeFromJsonElement(serializer, json)
        val encoded = LettaJson.wire.encodeToJsonElement(serializer, value).withoutNulls()
        val original = json.withoutNulls()
        assertTrue(encoded.isSubsetOf(original), "$label: encoded members all come from the fixture")
        if (exact) assertEquals(original, encoded, "$label: a fully modelled message re-encodes to exactly the fixture")
        assertEquals(value, LettaJson.wire.decodeFromJsonElement(serializer, encoded), "$label: decoding the encoding gives the same value")
        return value
    }

    private fun JsonElement.isSubsetOf(other: JsonElement): Boolean = when {
        this is JsonObject && other is JsonObject -> all { (k, v) -> other[k]?.isSupersetOf(v) == true }
        else -> this == other
    }

    private fun JsonElement.isSupersetOf(inner: JsonElement): Boolean = inner.isSubsetOf(this)

    @Test
    fun theFixtureDirectoryHasEveryEndpointAndFrame() {
        val expected = setOf(
            "lease.select", "lease.turn", "lease.renew", "lease.release", "lease.state", "partial", "triage", "job", "job.speech", "tts",
            "live-turn", "auto-end", "chat.connect", "frame.handshake", "frame.audio", "frame.text", "frame.control", "frame.metadata",
            "frame.error", "frame.ping", "frame.event.playback", "frame.event.flush", "frame.event.helper", "frame.event.seed",
            "frame.event.segment", "frame.event.delegate", "frame.ack", "frame.delegate-answer", "frame.seed",
        )
        assertEquals(expected, fixtures.keys)
        fixtures.forEach { (name, doc) -> assertEquals("alba-voice-v1", doc.getValue("contract").jsonPrimitive.content, name) }
    }

    @Test
    fun leaseRequestsAndResponsesRoundTrip() {
        listOf("lease.select", "lease.turn", "lease.renew", "lease.release", "lease.state").forEach { name ->
            cases(name).forEach { case ->
                val label = "$name/${case.getValue("name").jsonPrimitive.content}"
                assertDecodesWithoutLoss(LeaseRequest.serializer(), case.getValue("request"), "$label request", exact = true)
                val reply = case.getValue("response").jsonObject
                assertDecodesWithoutLoss(LeaseResponse.serializer(), reply, "$label response", exact = true)
            }
        }
    }

    @Test
    fun leaseAnswersReadAsFocusAndDenial() {
        val denied = LettaJson.wire.decodeFromJsonElement(
            LeaseResponse.serializer(), cases("lease.turn").first { it.getValue("name").jsonPrimitive.content == "denied-standby" }.getValue("response"),
        )
        assertEquals(LeaseDenial.STANDBY, denied.denial)
        assertEquals(LeaseFocus.OTHER, denied.focus)
        val nobody = LettaJson.wire.decodeFromJsonElement(
            LeaseResponse.serializer(), cases("lease.state").first { it.getValue("name").jsonPrimitive.content == "nobody-active" }.getValue("response"),
        )
        assertEquals(LeaseFocus.NONE, nobody.focus)
        assertEquals(LeaseFocus.UNKNOWN, LeaseResponse(active = "someone").focus)
        assertEquals(LeaseDenial.UNKNOWN, LeaseResponse(reason = "new reason").denial)
    }

    @Test
    fun everyTriageDecisionRoundTripsAndReadsAsItsRoute() {
        val expected = mapOf(
            "direct-lookup" to TriageRoute.DIRECT, "direct-quick-action-timer" to TriageRoute.DIRECT,
            "direct-quick-action-cancel" to TriageRoute.DIRECT, "direct-timer-status" to TriageRoute.DIRECT,
            "escalate-prefill" to TriageRoute.ESCALATE, "escalate-replay" to TriageRoute.ESCALATE,
            "ignore-not-addressed" to TriageRoute.IGNORE, "ignore-no-request-words" to TriageRoute.IGNORE,
            "busy-standby" to TriageRoute.BUSY, "busy-lost-lease" to TriageRoute.BUSY,
            "replayed-first-decision" to TriageRoute.DIRECT, "error-502" to TriageRoute.ERROR,
        )
        val seen = mutableMapOf<String, TriageResponse>()
        cases("triage").forEach { case ->
            val name = case.getValue("name").jsonPrimitive.content
            seen[name] = assertDecodesWithoutLoss(TriageResponse.serializer(), case.getValue("response"), name)
        }
        assertEquals(expected.keys, seen.keys)
        expected.forEach { (name, route) -> assertEquals(route, seen.getValue(name).routeKind, name) }
        assertEquals(TriageSeed.PREFILL, seen.getValue("escalate-prefill").seedKind)
        assertEquals(TriageSeed.REPLAY, seen.getValue("escalate-replay").seedKind)
        assertEquals(true, seen.getValue("replayed-first-decision").replayed)
        assertEquals(QuickActionType.SET, seen.getValue("direct-quick-action-timer").action?.actionType)
        assertEquals(QuickActionType.CANCEL, seen.getValue("direct-quick-action-cancel").action?.actionType)
        assertTrue(seen.getValue("direct-timer-status").isTimerStatus)
        assertEquals("pasta timer", seen.getValue("direct-quick-action-timer").action?.label)
    }

    @Test
    fun triageRoutesAndSeedsThatAreUnknownAreInert() {
        assertEquals(TriageRoute.UNKNOWN, TriageResponse(route = "something-new").routeKind)
        assertEquals(TriageSeed.NONE, TriageResponse(route = "escalate", seed = "fresh").seedKind)
        assertEquals(QuickActionType.UNKNOWN, com.letta.mobile.data.voice.alba.wire.QuickAction(type = "action.future").actionType)
    }

    @Test
    fun triageNeverPrintsTheTranscript() {
        val response = LettaJson.wire.decodeFromJsonElement(TriageResponse.serializer(), cases("triage").first().getValue("response"))
        assertTrue("example transcript" !in response.toString())
        assertTrue("example transcript" !in response.transcript.toString())
    }

    @Test
    fun jobsPartialsTtsLiveTurnAndAutoEndRoundTrip() {
        cases("job").forEach { assertDecodesWithoutLoss(JobResponse.serializer(), it.getValue("response"), "job") }
        val statuses = cases("job").map { LettaJson.wire.decodeFromJsonElement(JobResponse.serializer(), it.getValue("response")).jobStatus }
        assertEquals(listOf(JobStatus.WORKING, JobStatus.DONE, JobStatus.DONE, JobStatus.DONE, JobStatus.UNKNOWN), statuses)
        cases("partial").filter { it.getValue("status").jsonPrimitive.int == 200 }
            .forEach { assertDecodesWithoutLoss(PartialResponse.serializer(), it.getValue("response"), "partial", exact = true) }
        cases("tts").filter { it["request"] != null }.forEach { assertDecodesWithoutLoss(TtsRequest.serializer(), it.getValue("request"), "tts", exact = true) }
        cases("live-turn").filter { it.getValue("status").jsonPrimitive.int == 200 }
            .forEach { assertDecodesWithoutLoss(LiveTurnResponse.serializer(), it.getValue("response"), "live-turn", exact = true) }
        cases("auto-end").forEach { assertDecodesWithoutLoss(AutoEndReport.serializer(), it.getValue("request"), "auto-end", exact = true) }
    }

    @Test
    fun everyFrameFixtureDecodesToItsKindAndRoundTrips() {
        val plain = mapOf(
            "frame.handshake" to AlbaFrame.Handshake::class, "frame.ping" to AlbaFrame.Ping::class,
            "frame.audio" to AlbaFrame.Audio::class, "frame.text" to AlbaFrame.Text::class,
            "frame.control" to AlbaFrame.Control::class, "frame.error" to AlbaFrame.Error::class,
        )
        plain.forEach { (name, kind) ->
            cases(name).forEach { case ->
                val bytes = hex(case.getValue("frame_hex").jsonPrimitive.content)
                val decoded = codec.decode(bytes)
                assertEquals(kind, decoded::class, "$name kind")
                assertTrue(codec.encode(decoded).contentEquals(bytes), "$name re-encodes to the same bytes")
            }
        }
        val json = mapOf(
            "frame.metadata" to AlbaFrame.Metadata::class, "frame.ack" to AlbaFrame.Ack::class,
            "frame.delegate-answer" to AlbaFrame.Delegate::class,
        )
        json.forEach { (name, kind) ->
            cases(name).forEach { case ->
                val bytes = hex(case.getValue("frame_hex").jsonPrimitive.content)
                val decoded = codec.decode(bytes)
                assertEquals(kind, decoded::class, "$name kind")
                val encoded = codec.encode(decoded)
                assertEquals(bytes[0], encoded[0], "$name keeps its kind byte")
                assertEquals(decoded, codec.decode(encoded), "$name decodes to the same value after re-encoding")
                val original = LettaJson.wire.parseToJsonElement(bytes.copyOfRange(1, bytes.size).decodeToString()).withoutNulls()
                val again = LettaJson.wire.parseToJsonElement(encoded.copyOfRange(1, encoded.size).decodeToString()).withoutNulls()
                assertTrue(again.isSubsetOf(original), "$name writes only members the fixture has")
            }
        }
    }

    @Test
    fun everyEventFixtureDecodesToItsEventAndRoundTrips() {
        val types = mapOf(
            "frame.event.playback" to PlaybackEvent::class, "frame.event.flush" to FlushEvent::class,
            "frame.event.helper" to HelperEvent::class, "frame.event.seed" to SeedEvent::class,
            "frame.event.segment" to SegmentEvent::class, "frame.event.delegate" to DelegateEvent::class,
        )
        types.forEach { (name, type) ->
            cases(name).forEach { case ->
                val frame = codec.decode(hex(case.getValue("frame_hex").jsonPrimitive.content))
                val event = (frame as AlbaFrame.Event).event
                assertEquals(type, event::class, name)
                val json = case.getValue("json").jsonObject
                assertTrue(codec.eventJson(event).withoutNulls().isSubsetOf(json.withoutNulls()), "$name encodes only fixture members")
                assertEquals(json.getValue("type"), codec.eventJson(event).getValue("type"), name)
                assertEquals(event, (codec.decode(codec.encode(frame)) as AlbaFrame.Event).event, name)
            }
        }
    }

    @Test
    fun helperEventsKeepTheirWhatAndNeverPrintWords() {
        val events = cases("frame.event.helper").map { (codec.decode(hex(it.getValue("frame_hex").jsonPrimitive.content)) as AlbaFrame.Event).event as HelperEvent }
        assertEquals(
            listOf(HelperWhat.CHECKING, HelperWhat.READY, HelperWhat.PLAYED, HelperWhat.INTERRUPTED, HelperWhat.GUARD),
            events.map { it.what },
        )
        assertTrue("It is sunny." !in events[1].toString())
        assertEquals(HelperWhat.UNKNOWN, HelperEvent(com.letta.mobile.data.voice.alba.wire.HelperRequestId(1), "from-the-future").what)
    }

    @Test
    fun theSeedFrameRoundTripsWithItsPcm() {
        val case = cases("frame.seed").single()
        val bytes = hex(case.getValue("frame_hex").jsonPrimitive.content)
        val seed = SeedFrame.decode(bytes)!!
        assertEquals(24_000, seed.meta.sr)
        assertEquals(4, seed.pcm.size)
        assertTrue(SeedFrame.encode(seed).contentEquals(bytes))
        assertEquals(null, SeedFrame.decode(byteArrayOf(0x09, 0, 0, 0)))
        assertEquals(null, SeedFrame.decode(byteArrayOf(0x01, 0, 0, 0, 0)))
    }

    @Test
    fun theSeedAndTheDelegateAnswerShareAKindByteButAreDistinctTypes() {
        val delegate = hex(cases("frame.delegate-answer").first().getValue("frame_hex").jsonPrimitive.content)
        val seed = hex(cases("frame.seed").first().getValue("frame_hex").jsonPrimitive.content)
        assertEquals(delegate[0], seed[0])
        assertTrue(codec.decode(delegate) is AlbaFrame.Delegate)
        assertTrue(codec.decode(seed) is AlbaFrame.Unknown, "a seed is never read as a delegate answer")
        val moved = AlbaFrameCodec(delegateKind = 0x0A)
        val frame = codec.decode(delegate) as AlbaFrame.Delegate
        assertEquals(0x0A, moved.encode(frame)[0].toInt())
        assertTrue(moved.decode(moved.encode(frame)) is AlbaFrame.Delegate)
    }

    @Test
    fun theConnectFixtureNamesTheQueryTheClientSends() {
        val seeded = cases("chat.connect").first { it.getValue("name").jsonPrimitive.content == "seeded-call" }.getValue("query").jsonObject
        val request = com.letta.mobile.data.voice.alba.live.CallRequest(
            device = com.letta.mobile.data.voice.alba.wire.AlbaDeviceId("dtestphone0001"),
            epoch = com.letta.mobile.data.voice.alba.wire.LeaseEpoch(3),
            persona = AlbaText("persona"),
            seed = com.letta.mobile.data.voice.alba.live.SeedMode.Prefill(com.letta.mobile.data.voice.alba.wire.TriageRid("mx938bog-bvh363"), null),
        )
        val names = request.toQuery().map { it.first }.toSet()
        assertTrue(names.all { it in seeded.keys }, "every parameter the client sends is in the fixture: ${names - seeded.keys}")
        assertEquals("mx938bog-bvh363", request.toQuery().toMap().getValue("hf_turn"))
        assertTrue(fixtures.getValue("chat.connect").getValue("close_codes").jsonArray.any { it.jsonObject.getValue("code").jsonPrimitive.int == 4409 })
    }

    @Test
    fun streamFixturesDeclareTheWavHeaderWithPlaceholderSizes() {
        val stream = cases("job.speech").first { it.getValue("name").jsonPrimitive.content == "stream" }
        val prefix = hex(stream.getValue("body_hex_prefix").jsonPrimitive.content)
        assertEquals("RIFF", prefix.copyOfRange(0, 4).decodeToString())
        assertEquals(listOf(0xFF, 0xFF, 0xFF, 0xFF), prefix.copyOfRange(4, 8).map { it.toInt() and 0xFF })
        assertTrue(stream.getValue("headers").jsonObject.containsKey("X-Text-Chars"))
        assertEquals(true, cases("job.speech").any { it.getValue("status").jsonPrimitive.int == 409 })
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
