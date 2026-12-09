package com.letta.mobile.data.voice.live.call

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.pcm.VoiceAudioException
import com.letta.mobile.data.voice.host.client.DeviceIntent
import com.letta.mobile.data.voice.host.client.DeviceOwnership
import com.letta.mobile.data.voice.host.client.FakeHostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
import com.letta.mobile.data.voice.host.client.LiveVoiceStream
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.live.LiveStartRequest
import com.letta.mobile.data.voice.host.v2.turn.TurnTarget
import com.letta.mobile.data.voice.live.port.LiveVoiceEvent
import com.letta.mobile.data.voice.session.RecordingLiveTransport
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The host's live.start refusals become the voice loop's own codes: the host's v2 codes first, then
 * v1's (and the transport's). None of them is reported as the speech server refusing the request.
 */
class HostLiveVoiceCallsTest : FunSpec({
    fun refused(code: String): HostLiveVoiceSession {
        val host = FakeHostVoiceLink()
        host.answer = { method, _ ->
            when (method) {
                HostVoiceV2Wire.LIVE_START -> HostVoiceReply(success = false, error = code)
                HostVoiceV2Wire.DEVICE_SELECT -> HostVoiceReply(success = false, error = HostVoiceV2ErrorCode.STANDBY.wire)
                else -> error("unscripted: $method")
            }
        }
        return HostLiveVoiceSession(host, LiveStartRequest(target = TurnTarget(agentId = VoiceAgentId("agent-a"))))
    }

    test("a forbidden pairing is a missing permission, not the speech server's refusal") {
        shouldThrow<VoiceAudioException> { refused("forbidden").events.first() }.code shouldBe VoiceErrorCode.PERMISSION_REQUIRED
    }

    test("a standby device is told to become active, not that the speech server refused it") {
        shouldThrow<VoiceAudioException> { refused("voice.v2.standby").events.first() }.code shouldBe VoiceErrorCode.DEVICE_NOT_SELECTED
    }

    test("a missing grant is consent the setup asks for, not the speech server's refusal") {
        shouldThrow<VoiceAudioException> { refused("voice.consent_required").events.first() }.code shouldBe
            VoiceErrorCode.PERMISSION_REQUIRED
    }

    test("a host at its limit reports busy, not the speech server's refusal") {
        shouldThrow<VoiceAudioException> { refused("voice.busy").events.first() }.code shouldBe VoiceErrorCode.BUSY
    }

    test("unavailable conversation reaches the voice loop before session ready") {
        val host = RecordingLiveTransport()
        host.receive("""{"type":"error","error":{"code":"voice.context_unavailable"}}""")
        val session = HostLiveVoiceSession(host, LiveStartRequest(target = TurnTarget(agentId = VoiceAgentId("agent-a"))))
        session.events.first() shouldBe LiveVoiceEvent.Error(VoiceErrorCode.NOT_DELIVERED)
        session.close()
    }

    test("a code the client does not know is the host's own failure, never the speech server's") {
        shouldThrow<VoiceAudioException> { refused("voice.v2.something_new").events.first() }.code shouldBe
            VoiceErrorCode.ENGINE_FAILED
    }

    /** A host where another device holds the selection until a takeover; its live stream says session.created at once. */
    class OccupiedHost(var holder: String? = "desktop") : HostVoiceLink {
        val selects = mutableListOf<Boolean>()
        val methods = mutableListOf<String>()
        override val hostCapabilities = setOf(HostVoiceV2Wire.CAPABILITY)
        override fun stream(method: String, params: JsonObject) = emptyFlow<JsonObject>()
        override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
            methods += method
            return when (method) {
                HostVoiceV2Wire.DEVICE_SELECT -> {
                    // The wire omits a false takeover (it is the contract's default).
                    val takeover = params["takeover"]?.jsonPrimitive?.content == "true"
                    selects += takeover
                    if (holder == null || takeover) {
                        holder = "phone"
                        HostVoiceReply(success = true)
                    } else HostVoiceReply(success = false, error = HostVoiceV2ErrorCode.STANDBY.wire)
                }
                HostVoiceV2Wire.LIVE_START ->
                    if (holder == "phone") HostVoiceReply(true, Json.parseToJsonElement(
                        """{"call_id":"call-1","conversation_id":"c1","agent_id":"agent-1","transport":{"audio_format":"opus"}}""",
                    )) else HostVoiceReply(success = false, error = HostVoiceV2ErrorCode.STANDBY.wire)
                else -> HostVoiceReply(success = true)
            }
        }
        override suspend fun openLiveStream(alpn: String): LiveVoiceStream = object : LiveVoiceStream {
            override val frames = flowOf("""{"type":"session.created"}""")
            override suspend fun send(frame: String) = Unit
            override suspend fun close() = Unit
        }
    }
    val target = LiveStartRequest(target = TurnTarget(agentId = VoiceAgentId("agent-a")))

    test("an explicit start takes the device over from the one that holds it, and then the call proceeds") {
        val host = OccupiedHost()
        val session = HostLiveVoiceSession(host, target, ownership = DeviceOwnership.forCall(DeviceIntent.TAKE_OVER))
        session.events.first() shouldBe LiveVoiceEvent.Ready
        host.selects shouldBe listOf(true)
        host.holder shouldBe "phone"
        host.methods.filter { it != HostVoiceV2Wire.DEVICE_SELECT } shouldBe listOf(HostVoiceV2Wire.LIVE_START, HostVoiceV2Wire.LIVE_START)
        session.close()
    }

    test("a call the host's triage escalated to claims a free device but never steals one from another device") {
        val occupied = OccupiedHost()
        shouldThrow<VoiceAudioException> {
            HostLiveVoiceSession(occupied, target, ownership = DeviceOwnership.forCall(DeviceIntent.CLAIM)).events.first()
        }.code shouldBe VoiceErrorCode.DEVICE_NOT_SELECTED
        occupied.holder shouldBe "desktop"
        occupied.selects shouldBe listOf(false)
        val free = OccupiedHost(holder = null)
        val claiming = HostLiveVoiceSession(free, target, ownership = DeviceOwnership.forCall(DeviceIntent.CLAIM))
        claiming.events.first() shouldBe LiveVoiceEvent.Ready
        free.selects shouldBe listOf(false)
    }

    test("a call holds the device once the host accepts live.start, and not when it is refused") {
        val ownership = DeviceOwnership.forCall(DeviceIntent.TAKE_OVER)
        ownership.holds shouldBe false
        val session = HostLiveVoiceSession(OccupiedHost(), target, ownership = ownership)
        session.events.first() shouldBe LiveVoiceEvent.Ready
        ownership.holds shouldBe true
        session.close()
        val refused = DeviceOwnership.forCall(DeviceIntent.CLAIM)
        shouldThrow<VoiceAudioException> {
            HostLiveVoiceSession(OccupiedHost(), target, ownership = refused).events.first()
        }
        refused.holds shouldBe false
    }

    test("a call with no device intent never selects at all") {
        val host = OccupiedHost()
        shouldThrow<VoiceAudioException> {
            HostLiveVoiceSession(host, target, ownership = DeviceOwnership.forCall(DeviceIntent.NONE)).events.first()
        }.code shouldBe VoiceErrorCode.DEVICE_NOT_SELECTED
        host.selects shouldBe emptyList()
        host.holder shouldBe "desktop"
    }
})
