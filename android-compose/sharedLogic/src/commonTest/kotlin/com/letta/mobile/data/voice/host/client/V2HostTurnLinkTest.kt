package com.letta.mobile.data.voice.host.client

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.engine.VoiceCancelOutcome
import com.letta.mobile.data.voice.host.client.turn.HostAgentRef
import com.letta.mobile.data.voice.host.client.turn.HostConversationRef
import com.letta.mobile.data.voice.host.client.turn.HostTurnException
import com.letta.mobile.data.voice.host.client.turn.HostTurnItem
import com.letta.mobile.data.voice.host.client.turn.HostTurnRequest
import com.letta.mobile.data.voice.host.client.turn.HostTurnTarget
import com.letta.mobile.data.voice.host.client.turn.ReplyKind
import com.letta.mobile.data.voice.host.client.turn.TriageRoute
import com.letta.mobile.data.voice.host.client.turn.TurnEnd
import com.letta.mobile.data.voice.host.client.turn.V2HostTurnLink
import com.letta.mobile.data.voice.host.client.turn.WakeModelRef
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64

/** The v2 turn link against a fake host connection: frames in, items out; the request on the wire is the contract's. */
class V2HostTurnLinkTest : FunSpec({
    fun frame(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    fun stream(seq: Int, event: String, fields: String = "") =
        frame("""{"type":"admin_rpc_stream","request_id":"r1","seq":$seq,"event":"$event"$fields}""")
    fun done(outcome: String) = frame("""{"type":"admin_rpc_response","request_id":"r1","success":true,"result":{"outcome":"$outcome"}}""")
    fun failed(error: String) = frame("""{"type":"admin_rpc_response","request_id":"r1","success":false,"error":"$error"}""")
    val pcm = Base64.encode(ByteArray(8) { 1 })
    val request = HostTurnRequest(VoiceTurnRef("voice-1"), VoiceText("what is up"))


    fun link(frames: List<JsonObject>, host: FakeHostVoiceLink = FakeHostVoiceLink()): Pair<V2HostTurnLink, FakeHostVoiceLink> {
        host.frames = { flowOf(*frames.toTypedArray()) }
        return V2HostTurnLink(host) to host
    }

    test("an empty stream is not a completed turn") {
        val (turns, _) = link(emptyList())
        shouldThrow<HostTurnException> { turns.startTurn(request).toList() }.code shouldBe VoiceErrorCode.BAD_RESPONSE
    }

    test("device admission follows the request's intent: only an explicit start takes the device over") {
        for (owner in listOf<String?>(null, "desktop", "phone")) {
            for (intent in DeviceIntent.entries) {
                for (callBusy in listOf(false, true)) {
                    var selected = owner
                    val takeovers = mutableListOf<Boolean>()
                    val host = FakeHostVoiceLink().apply {
                        answer = { method, params ->
                            method shouldBe "voice.v2.device.select"
                            val takeover = params["takeover"]!!.jsonPrimitive.content.toBooleanStrict()
                            takeovers += takeover
                            if (takeover || selected in listOf(null, "phone")) {
                                selected = "phone"
                                HostVoiceReply(success = true)
                            } else HostVoiceReply(success = false, error = "voice.v2.standby")
                        }
                        frames = {
                            flowOf(when {
                                selected != "phone" -> failed("voice.v2.standby")
                                callBusy -> failed("voice.busy")
                                else -> done("answered")
                            })
                        }
                    }
                    val turns = V2HostTurnLink(host)
                    val admitted = when (intent) {
                        DeviceIntent.NONE -> owner == "phone"
                        DeviceIntent.CLAIM -> owner == null || owner == "phone"
                        DeviceIntent.TAKE_OVER -> true
                    }
                    if (!admitted || callBusy) {
                        val error = shouldThrow<HostTurnException> { turns.startTurn(request.copy(deviceIntent = intent)).toList() }
                        error.code shouldBe if (admitted) VoiceErrorCode.BUSY else VoiceErrorCode.DEVICE_NOT_SELECTED
                    } else {
                        turns.startTurn(request.copy(deviceIntent = intent)).toList() shouldContainExactly
                            listOf(HostTurnItem.Done(TurnEnd.ANSWERED))
                    }
                    // The wire says takeover exactly for an explicit start, and an automatic turn selects nothing.
                    takeovers shouldBe when (intent) {
                        DeviceIntent.NONE -> emptyList()
                        DeviceIntent.CLAIM -> listOf(false)
                        DeviceIntent.TAKE_OVER -> listOf(true)
                    }
                    when (intent) {
                        DeviceIntent.NONE -> selected shouldBe owner
                        DeviceIntent.CLAIM -> if (owner == "desktop") selected shouldBe owner
                        DeviceIntent.TAKE_OVER -> selected shouldBe "phone"
                    }
                }
            }
        }
    }

    test("malformed known acceptance and terminal frames fail closed") {
        listOf(
            listOf(stream(0, "accepted"), done("answered")),
            listOf(frame("""{"type":"admin_rpc_response","success":true,"result":{}}""")),
        ).forEach { frames ->
            val (turns, _) = link(frames)
            shouldThrow<HostTurnException> { turns.startTurn(request).toList() }.code shouldBe VoiceErrorCode.BAD_RESPONSE
        }
    }

    test("an explicit start takes the device over before its turn and a claim never does") {
        val takeovers = mutableListOf<String>()
        val host = FakeHostVoiceLink().apply {
            answer = { _, params ->
                takeovers += params["takeover"]!!.jsonPrimitive.content
                HostVoiceReply(success = true)
            }
        }
        val (turns, _) = link(listOf(done("answered")), host)
        turns.startTurn(request.copy(deviceIntent = DeviceIntent.TAKE_OVER)).toList()
        turns.startTurn(request.copy(deviceIntent = DeviceIntent.CLAIM)).toList()
        takeovers shouldContainExactly listOf("true", "false")
        host.methods() shouldContainExactly listOf(
            "voice.v2.device.select", "voice.v2.turn.start", "voice.v2.device.select", "voice.v2.turn.start",
        )
    }

    test("the turn tells its caller when the host has accepted the device selection, and not when it refuses it") {
        var accepted = 0
        val taking = request.copy(deviceIntent = DeviceIntent.TAKE_OVER, onDeviceSelected = { accepted++ })
        val granting = FakeHostVoiceLink().apply { answer = { _, _ -> HostVoiceReply(success = true) } }
        val (turns, _) = link(listOf(done("answered")), granting)
        turns.startTurn(taking).toList()
        accepted shouldBe 1
        val refusing = FakeHostVoiceLink().apply { answer = { _, _ -> HostVoiceReply(success = false, error = "voice.v2.standby") } }
        val (refused, _) = link(listOf(done("answered")), refusing)
        shouldThrow<HostTurnException> { refused.startTurn(taking).toList() }
        accepted shouldBe 1
        // An automatic turn selects nothing and so has nothing to report.
        link(listOf(done("answered")), FakeHostVoiceLink()).first.startTurn(request.copy(onDeviceSelected = { accepted++ })).toList()
        accepted shouldBe 1
    }

    test("an automatic turn never selects a device and is refused as standby when another device is active") {
        val host = FakeHostVoiceLink()
        val (turns, _) = link(listOf(failed("voice.v2.standby")), host)
        shouldThrow<HostTurnException> { turns.startTurn(request).toList() }.code shouldBe VoiceErrorCode.DEVICE_NOT_SELECTED
        host.methods() shouldContainExactly listOf("voice.v2.turn.start")
    }

    test("a refused selection never starts or retries a turn") {
        val host = FakeHostVoiceLink().apply {
            answer = { _, _ -> HostVoiceReply(success = false, error = "voice.v2.standby") }
        }
        val (turns, _) = link(listOf(done("answered")), host)
        shouldThrow<HostTurnException> { turns.startTurn(request.copy(deviceIntent = DeviceIntent.TAKE_OVER)).toList() }
        host.methods() shouldContainExactly listOf("voice.v2.device.select")
    }

    test("an answered turn is decoded frame by frame, then done") {
        val (link, _) = link(
            listOf(
                stream(0, "accepted", ""","turn_id":"voice-1","agent_id":"agent-a","conversation_id":"conv-1","duplicate":false"""),
                stream(1, "decision", ""","route":"answer""""),
                stream(2, "reply_text", ""","role":"answer","segment":0,"text":"It is sunny.""""),
                stream(3, "speech_format", ""","sample_rate_hz":24000,"channels":1,"sample_format":"s16le""""),
                stream(4, "speech_audio", ""","segment":0,"sample_position":0,"pcm":"$pcm""""),
                done("answered"),
            ),
        )
        val items = link.startTurn(request).toList()
        items[0] shouldBe HostTurnItem.Accepted(HostAgentRef("agent-a"), HostConversationRef("conv-1"))
        items[1] shouldBe HostTurnItem.Decision(TriageRoute.ANSWER)
        items[2] shouldBe HostTurnItem.ReplyText(ReplyKind.ANSWER, 0, VoiceText("It is sunny."))
        items[3].shouldBeInstanceOf<HostTurnItem.Speech>().audio.samples.size shouldBe 4
        items[4] shouldBe HostTurnItem.Done(TurnEnd.ANSWERED)
    }

    test("the request on the wire is the contract's: id, text input, a wake target and a follow-up") {
        val (link, host) = link(listOf(stream(0, "accepted", ""","agent_id":"a","conversation_id":"c""""), done("ignored")))
        link.startTurn(
            HostTurnRequest(
                VoiceTurnRef("voice-2"), VoiceText("hello"), HostTurnTarget.Wake(WakeModelRef("wake_a")), VoiceTurnRef("voice-1"),
            ),
        ).toList()
        val (method, params) = host.calls.single()
        method shouldBe "voice.v2.turn.start"
        params["turn_id"]!!.jsonPrimitive.content shouldBe "voice-2"
        params["target"]!!.jsonObject["wake_model_id"]!!.jsonPrimitive.content shouldBe "wake_a"
        params["input"]!!.jsonObject["kind"]!!.jsonPrimitive.content shouldBe "text"
        params["input"]!!.jsonObject["text"]!!.jsonPrimitive.content shouldBe "hello"
        params["follow_up"]!!.jsonObject["of_turn"]!!.jsonPrimitive.content shouldBe "voice-1"
    }

    test("an agent target names the agent and, when one is open, its conversation as focus") {
        val (link, host) = link(listOf(done("ignored")))
        link.startTurn(
            HostTurnRequest(
                VoiceTurnRef("v"), VoiceText("hi"), HostTurnTarget.Agent(HostAgentRef("agent-a"), HostConversationRef("conv-9")),
            ),
        ).toList()
        val target = host.calls.single().second["target"]!!.jsonObject
        target["agent_id"]!!.jsonPrimitive.content shouldBe "agent-a"
        target["focus"]!!.jsonObject["conversation_id"]!!.jsonPrimitive.content shouldBe "conv-9"
    }

    test("a client sends text, never a persona, device, epoch or credential") {
        val (link, host) = link(listOf(done("ignored")))
        link.startTurn(request).toList()
        val params = host.calls.single().second.toString()
        listOf("persona", "device", "epoch", "lease", "token", "voice_prompt").forEach { (it in params) shouldBe false }
    }

    test("unknown frames, events and routes are ignored or read as an answer") {
        val (link, _) = link(
            listOf(
                stream(0, "something_new"),
                stream(1, "decision", ""","route":"teleport""""),
                frame("""{"type":"future_frame"}"""),
                done("future_outcome"),
            ),
        )
        val items = link.startTurn(request).toList()
        items shouldContainExactly listOf(HostTurnItem.Decision(TriageRoute.ANSWER), HostTurnItem.Done(TurnEnd.ANSWERED))
    }

    test("a frame out of sequence is a bad response") {
        val (link, _) = link(
            listOf(stream(0, "accepted", ""","agent_id":"a","conversation_id":"c""""), stream(2, "decision", ""","route":"answer"""")),
        )
        shouldThrow<HostTurnException> { link.startTurn(request).toList() }.code shouldBe VoiceErrorCode.BAD_RESPONSE
    }

    test("speech before its format, or not whole sample frames, is a bad response") {
        val early = link(listOf(stream(0, "speech_audio", ""","segment":0,"pcm":"$pcm"""")))
        shouldThrow<HostTurnException> { early.first.startTurn(request).toList() }.code shouldBe VoiceErrorCode.BAD_RESPONSE
        val odd = link(
            listOf(
                stream(0, "speech_format", ""","sample_rate_hz":24000,"channels":1,"sample_format":"s16le""""),
                stream(1, "speech_audio", ""","segment":0,"pcm":"${Base64.encode(ByteArray(3))}""""),
            ),
        )
        shouldThrow<HostTurnException> { odd.first.startTurn(request).toList() }.code shouldBe VoiceErrorCode.BAD_RESPONSE
    }

    test("a failed response becomes the voice loop's code for its error string") {
        mapOf(
            "voice.v2.standby" to VoiceErrorCode.DEVICE_NOT_SELECTED,
            "voice.v2.no_target" to VoiceErrorCode.UNAVAILABLE,
            "voice.consent_required" to VoiceErrorCode.PERMISSION_REQUIRED,
            "voice.busy" to VoiceErrorCode.BUSY,
            "voice.upstream_timeout" to VoiceErrorCode.TIMED_OUT,
            "forbidden" to VoiceErrorCode.PERMISSION_REQUIRED,
            "something nobody knows" to VoiceErrorCode.ENGINE_FAILED,
        ).forEach { (error, code) ->
            val (link, _) = link(listOf(failed(error)))
            shouldThrow<HostTurnException> { link.startTurn(request).toList() }.code shouldBe code
        }
    }

    test("a quick action and an escalation decode to their typed items") {
        val (link, _) = link(
            listOf(
                stream(0, "decision", ""","route":"quick_action""""),
                stream(1, "quick_action", ""","action":{"kind":"timer_set","seconds":300,"label":"pasta"}"""),
                done("quick_action"),
            ),
        )
        val items = link.startTurn(request).toList()
        val action = items.filterIsInstance<HostTurnItem.QuickAction>().single().action
        action.kind.value shouldBe "timer_set"
        action.arguments shouldBe mapOf("label" to "pasta", "seconds" to "300")
        val (escalating, _) = link(listOf(stream(0, "decision", ""","route":"escalate","seed_audio_requested":true"""), done("escalated")))
        escalating.startTurn(request).toList().first() shouldBe HostTurnItem.Decision(TriageRoute.ESCALATE, wantsSeedAudio = true)
    }

    test("cancelling asks the host to cancel the turn and reads its answer") {
        val host = FakeHostVoiceLink()
        host.answer = { _, _ -> HostVoiceReply(success = true) }
        V2HostTurnLink(host).cancelTurn(VoiceTurnRef("voice-1")) shouldBe VoiceCancelOutcome.STOPPED
        host.calls.single().first shouldBe "voice.v2.turn.cancel"
        host.answer = { _, _ -> HostVoiceReply(success = false, error = "voice.v2.unknown_turn") }
        V2HostTurnLink(host).cancelTurn(VoiceTurnRef("voice-1")) shouldBe VoiceCancelOutcome.ALREADY_FINISHED
        host.answer = { _, _ -> HostVoiceReply(success = false, error = "internal") }
        V2HostTurnLink(host).cancelTurn(VoiceTurnRef("voice-1")) shouldBe VoiceCancelOutcome.UNRESPONSIVE
    }
})
