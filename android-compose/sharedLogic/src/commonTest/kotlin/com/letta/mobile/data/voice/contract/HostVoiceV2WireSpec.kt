package com.letta.mobile.data.voice.contract

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.HostVoiceV2SettingsWrite
import com.letta.mobile.data.voice.host.v2.WakeAssignment
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.base.VoiceSettingsRevision
import com.letta.mobile.data.voice.host.v2.base.WakeCatalogRevision
import com.letta.mobile.data.voice.host.v2.live.ItemPhase
import com.letta.mobile.data.voice.host.v2.live.ItemType
import com.letta.mobile.data.voice.host.v2.live.LiveDrop
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItem
import com.letta.mobile.data.voice.host.v2.turn.TurnInput
import com.letta.mobile.data.voice.host.v2.turn.TurnInputKind
import com.letta.mobile.data.voice.host.v2.turn.TurnRoute
import com.letta.mobile.data.voice.host.v2.turn.TurnStartRequest
import com.letta.mobile.data.voice.host.v2.turn.TurnTarget
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.serialization.KSerializer

/** Round-trip and law properties of the v2 wire types, over generated ids, positions and shapes. */
class HostVoiceV2WireSpec : FunSpec({
    fun <T> roundTrips(serializer: KSerializer<T>, value: T) {
        val text = LettaJson.wire.encodeToString(serializer, value)
        LettaJson.wire.decodeFromString(serializer, text) shouldBe value
    }

    val drop = Arb.bind(VoiceContractArbs.sample, VoiceContractArbs.sample) { a, b ->
        LiveDrop(CallSample(minOf(a.value, b.value)), CallSample(maxOf(a.value, b.value)))
    }

    val event: Arb<LiveEvent> = Arb.bind(
        VoiceContractArbs.itemId, VoiceContractArbs.sample, VoiceContractArbs.sample, Arb.list(drop, 0..4),
    ) { item, a, b, drops ->
        LiveEvent(
            LiveEventType.PLAYBACK_PROGRESS, itemId = item, contentIndex = 0,
            playedSample = a, dropped = drops, bufferedSample = b,
        )
    }

    test("a declined barge-in is the documented client event, naming the reply that kept playing") {
        val event = com.letta.mobile.data.voice.host.v2.live.LiveClientEvents.declineBargeIn(
            com.letta.mobile.data.voice.host.v2.live.LiveItemId("item-1"),
        )
        LettaJson.wire.encodeToString(LiveEvent.serializer(), event) shouldBe
            """{"type":"voice.barge_in.declined","item_id":"item-1"}"""
        LettaJson.wire.decodeFromString(LiveEvent.serializer(), """{"type":"voice.barge_in.declined"}""").type shouldBe
            LiveEventType.BARGE_IN_DECLINED
    }

    test("sample positions are never negative") {
        shouldThrow<IllegalArgumentException> { CallSample(-1) }
        checkAll(VoiceContractArbs.sample) { (it.value >= 0) shouldBe true }
    }

    test("a sample range cannot end before it starts") {
        shouldThrow<IllegalArgumentException> {
            com.letta.mobile.data.voice.host.v2.base.CallSampleRange(CallSample(5), CallSample(4))
        }
    }

    test("positions encode as JSON integers, never fractions") {
        checkAll(VoiceContractArbs.sample) { sample ->
            val text = LettaJson.wire.encodeToString(
                LiveEvent.serializer(), LiveEvent(LiveEventType.SPEECH_STARTED, audioStartSample = sample),
            )
            ("audio_start_sample\":${sample.value}" in text) shouldBe true
            ('.' in text.substringAfter("audio_start_sample")) shouldBe false
        }
    }

    test("a playback report round-trips") {
        checkAll(event) { roundTrips(LiveEvent.serializer(), it) }
    }

    test("a reply audio delta and a truncate round-trip with integer positions") {
        checkAll(VoiceContractArbs.itemId, VoiceContractArbs.sample, VoiceContractArbs.sample) { item, offset, played ->
            roundTrips(
                LiveEvent.serializer(),
                LiveEvent(LiveEventType.RESPONSE_AUDIO_DELTA, itemId = item, contentIndex = 0, sampleOffset = offset, delta = "AAAA"),
            )
            roundTrips(
                LiveEvent.serializer(),
                LiveEvent(LiveEventType.ITEM_TRUNCATE, itemId = item, contentIndex = 0, audioEndSample = played),
            )
        }
    }

    test("a timeline row round-trips for every phase") {
        checkAll(Arb.element(ItemPhase.entries.filter { it != ItemPhase.UNKNOWN }), VoiceContractArbs.itemId) { phase, id ->
            roundTrips(LiveItem.serializer(), LiveItem(id, ItemType.FUNCTION_CALL, name = "lookup", phase = phase))
        }
    }

    test("a turn start round-trips, naming a phrase or an agent") {
        val input = Arb.string(1..80).map { TurnInput(TurnInputKind.TEXT, text = it) }
        checkAll(
            VoiceContractArbs.turnId, VoiceContractArbs.modelId, VoiceContractArbs.agentId, Arb.boolean(), input,
        ) { id, model, agent, byPhrase, text ->
            val target = if (byPhrase) TurnTarget(wakeModelId = model) else TurnTarget(agentId = agent)
            roundTrips(TurnStartRequest.serializer(), TurnStartRequest(id, target, text))
        }
    }

    test("a target cannot name a phrase and an agent") {
        shouldThrow<IllegalArgumentException> {
            TurnTarget(
                wakeModelId = com.letta.mobile.data.voice.host.v2.base.WakeModelId("a"),
                agentId = VoiceAgentId("agent-a"),
            )
        }
    }

    test("settings and settings writes round-trip") {
        val assignment = Arb.bind(VoiceContractArbs.agentId, VoiceContractArbs.modelId) { a, m -> WakeAssignment(a, m) }
        checkAll(Arb.list(assignment, 0..HostVoiceV2Wire.MAX_WAKE_ASSIGNMENTS), VoiceContractArbs.agentId.orNull()) {
                list, primary ->
            roundTrips(
                HostVoiceV2Settings.serializer(),
                HostVoiceV2Settings(
                    revision = VoiceSettingsRevision("s-1"), primaryAgentId = primary,
                    wakeAssignments = list, catalogRevision = WakeCatalogRevision("c-1"),
                ),
            )
            roundTrips(
                HostVoiceV2SettingsWrite.serializer(), HostVoiceV2SettingsWrite(primaryAgentId = primary, wakeAssignments = list),
            )
        }
    }

    test("an enum value the client does not know decodes as unknown, never fails") {
        LettaJson.wire.decodeFromString(LiveEvent.serializer(), """{"type":"something.new"}""").type shouldBe LiveEventType.UNKNOWN
        LettaJson.wire.decodeFromString(
            LiveEvent.serializer(), """{"type":"error","error":{"code":"x"},"future_field":1}""",
        ).type shouldBe LiveEventType.ERROR
        LettaJson.wire.decodeFromString(
            com.letta.mobile.data.voice.host.v2.turn.TurnStreamFrame.serializer(),
            """{"request_id":"r","seq":0,"event":"new","route":"teleport"}""",
        ).route shouldBe TurnRoute.UNKNOWN
    }

    test("every wire enum round-trips every known value") {
        LiveEventType.entries.filter { it != LiveEventType.UNKNOWN }.forEach { roundTrips(LiveEvent.serializer(), LiveEvent(it)) }
        TurnRoute.entries.filter { it != TurnRoute.UNKNOWN }.forEach {
            LettaJson.wire.encodeToString(TurnRoute.serializer(), it) shouldBe "\"${it.wire}\""
        }
    }

    test("v2 error codes are unique, namespaced and never collide with v1") {
        val wires = HostVoiceV2ErrorCode.entries.map { it.wire }
        wires.toSet().size shouldBe wires.size
        wires.all { it.startsWith("voice.v2.") } shouldBe true
        wires.none {
            com.letta.mobile.data.voice.host.HostVoiceErrorCode.fromWire(it) !=
                com.letta.mobile.data.voice.host.HostVoiceErrorCode.INTERNAL
        } shouldBe true
        HostVoiceV2ErrorCode.fromWire("voice.busy") shouldBe null
    }

    test("the method set is exactly the thirteen contract methods under the family prefix") {
        HostVoiceV2Wire.METHODS.size shouldBe 13
        HostVoiceV2Wire.METHODS.all { it.startsWith("voice.v2.") } shouldBe true
        HostVoiceV2Wire.CAPABILITY shouldBe "voice_endpoint_v2"
        HostVoiceV2Wire.METHODS.shouldContainAll("voice.v2.turn.start", "voice.v2.live.start", "voice.v2.settings.get")
    }
})
