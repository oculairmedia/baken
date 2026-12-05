package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.host.HostVoiceErrorCode
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveSession
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

private const val PHONE = "phone-endpoint-0001"
private const val TABLET = "tablet-endpoint-0002"
private val AGENT = AgentId("agent-a")

/** A relay over a real registry and a scripted duplex server. */
private class RelayHarness {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val devices = ActiveVoiceDevices()
    val connector = FakeDuplexConnector()
    val relay = LiveVoiceRelay(devices, connector, FakePersonas(), PassThroughOpus, scope)

    /** Makes [peer] active and opens its call, ready (handshake sent). */
    suspend fun callFor(peer: String, agent: AgentId? = AGENT): LiveSession {
        val epoch = devices.select(peer, takeover = true).shouldNotBeNull()
        val call = relay.open(peer, epoch, agent)
        connector.links.last().push(DuplexFrame.Handshake)
        call.next(1).single().type shouldBe LiveEventType.SESSION_CREATED
        return call
    }

    suspend fun refusal(block: suspend () -> Unit): String = shouldThrow<VoiceV2Refusal> { block() }.wire
}

private fun withRelay(body: suspend RelayHarness.() -> Unit): suspend () -> Unit = {
    val harness = RelayHarness()
    try {
        harness.body()
    } finally {
        harness.scope.cancel()
    }
}

/**
 * The host's live relay: only the active device at its current epoch opens a call, one call at a time, the call ends when its
 * device stops being active, the slot frees when a call ends or fails to open, and the persona is the host's choice.
 */
internal class LiveVoiceRelayTest : FunSpec({
    test("a device that is not active, or holds a stale epoch, cannot open a call") {
        withRelay {
            refusal { relay.open(PHONE, 1, AGENT) } shouldBe HostVoiceV2ErrorCode.STANDBY.wire
            val stale = devices.select(PHONE, takeover = true).shouldNotBeNull()
            devices.select(TABLET, takeover = true)
            devices.select(PHONE, takeover = true)
            refusal { relay.open(PHONE, stale, AGENT) } shouldBe HostVoiceV2ErrorCode.STANDBY.wire
            relay.busy shouldBe false
        }()
    }
    test("the active device opens a call with the persona the host chose for the agent") {
        withRelay {
            callFor(PHONE)
            connector.personas.single().textPrompt shouldBe "persona of agent-a"
            relay.busy shouldBe true
            relay.callOf(PHONE).shouldNotBeNull()
        }()
    }
    test("an unreachable model is voice.upstream_unreachable and frees the slot") {
        withRelay {
            connector.failure = HostVoiceErrorCode.UPSTREAM_UNREACHABLE
            val epoch = devices.select(PHONE, takeover = true).shouldNotBeNull()
            refusal { relay.open(PHONE, epoch, AGENT) } shouldBe HostVoiceErrorCode.UPSTREAM_UNREACHABLE.wire
            relay.busy shouldBe false
        }()
    }
    test("a second call while one is active is busy and leaves the first untouched") {
        withRelay {
            val first = callFor(PHONE)
            val epoch = devices.select(PHONE, takeover = true).shouldNotBeNull()
            refusal { relay.open(PHONE, epoch, AGENT) } shouldBe HostVoiceErrorCode.BUSY.wire
            connector.links.size shouldBe 1
            first.send(micAudio(2))
            connector.links.single().audioSamples().size shouldBe 2
        }()
    }
    test("the slot is free again once the call ended") {
        withRelay {
            val call = callFor(PHONE)
            call.send(LiveEvent(type = LiveEventType.END))
            call.untilEnd().last().type shouldBe LiveEventType.ENDED
            relay.busy shouldBe false
            callFor(PHONE)
            connector.links.size shouldBe 2
        }()
    }
    test("a call ends when its device is displaced, and the displaced device's later events are refused") {
        withRelay {
            val call = callFor(PHONE)
            devices.select(TABLET, takeover = true)
            refusal { call.send(micAudio(2)) } shouldBe HostVoiceV2ErrorCode.STANDBY.wire
            call.untilEnd().last().type shouldBe LiveEventType.ENDED
            relay.busy shouldBe false
            connector.links.single().audioSamples() shouldBe emptyList()
        }()
    }
    test("a call ends when its device releases itself") {
        withRelay {
            val call = callFor(PHONE)
            devices.release(PHONE)
            call.untilEnd().last().type shouldBe LiveEventType.ENDED
        }()
    }
    test("another device's release does not touch the call") {
        withRelay {
            val call = callFor(PHONE)
            devices.release(TABLET)
            call.send(micAudio(1))
            connector.links.single().audioSamples().size shouldBe 1
        }()
    }
})
