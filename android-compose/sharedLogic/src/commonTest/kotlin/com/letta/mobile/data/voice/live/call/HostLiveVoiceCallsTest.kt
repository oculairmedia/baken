package com.letta.mobile.data.voice.live.call

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.pcm.VoiceAudioException
import com.letta.mobile.data.voice.host.client.FakeHostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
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
import kotlinx.coroutines.flow.first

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
})
