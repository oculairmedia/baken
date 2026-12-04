package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.controller.node.iroh.voice.v2.core.VoiceV2Refusal
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.InMemoryActiveVoiceDevices
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.host.v2.HostVoiceV2ErrorCode
import com.letta.mobile.data.voice.host.v2.PairedPeerId
import com.letta.mobile.data.voice.live.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceEvent
import com.letta.mobile.data.voice.live.LiveVoiceSession
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

private val PHONE = PairedPeerId("phone-endpoint-0001")
private val TABLET = PairedPeerId("tablet-endpoint-0002")
private val AGENT = AgentId("agent-a")

/** A live relay under test with the registry it fences on and the model sockets it opened. */
internal class RelayUnderTest(
    /** The relay. */
    val relay: LiveVoiceRelay,
    /** The active-device registry the relay fences on. */
    val devices: ActiveVoiceDevices,
    /** The model server behind the relay. */
    val connector: FakeDuplexConnector,
    /** Releases the relay's scope. */
    val cleanup: () -> Unit = {},
) {
    /** Makes [peer] active and opens a call for it. */
    suspend fun callFor(peer: PairedPeerId, agent: AgentId? = AGENT): LiveVoiceSession {
        val epoch = devices.select(peer)
        return relay.open(peer, epoch, agent)
    }
}

/** The subject of [LiveVoiceRelayContractSpec]. */
internal fun relaySubject(name: String, build: () -> RelayUnderTest): ContractSubject<RelayUnderTest> =
    ContractSubject(name = name, create = { build() }, dispose = { it.cleanup() })

private suspend fun RelayUnderTest.refusal(block: suspend () -> Unit): HostVoiceV2ErrorCode =
    shouldThrow<VoiceV2Refusal> { block() }.code

/**
 * The laws every host live relay satisfies: only the active device at its current epoch may open a call, one call at a time
 * (a second is busy and the first is untouched), the call ends when its device stops being active, the slot is free again
 * once a call ended or failed to open, the persona is the host's choice for the agent, and an unreachable model is the closed
 * `voice.upstream_unreachable`.
 */
internal abstract class LiveVoiceRelayContractSpec(
    subject: ContractSubject<RelayUnderTest>,
) : ContractSpec<RelayUnderTest>(subject, { relayLaws() })

private fun ContractScope<RelayUnderTest>.relayLaws() {
    admissionLaws()
    arbitrationLaws()
    fencingLaws()
}

private fun ContractScope<RelayUnderTest>.admissionLaws() {
    law("a device that is not active cannot open a call") {
        refusal { relay.open(PHONE, 1, AGENT) } shouldBe HostVoiceV2ErrorCode.NO_ACTIVE_DEVICE
        devices.select(TABLET)
        refusal { relay.open(PHONE, 1, AGENT) } shouldBe HostVoiceV2ErrorCode.STANDBY
        relay.busy shouldBe false
    }
    law("a stale epoch cannot open a call") {
        val epoch = devices.select(PHONE)
        devices.select(TABLET)
        devices.select(PHONE)
        refusal { relay.open(PHONE, epoch, AGENT) } shouldBe HostVoiceV2ErrorCode.STANDBY
        relay.busy shouldBe false
    }
    law("the active device opens a call with the persona the host chose for the agent") {
        callFor(PHONE, AGENT)
        connector.personas.single().textPrompt shouldBe "persona of agent-a"
        relay.busy shouldBe true
    }
    law("an unreachable model is voice.upstream_unreachable and frees the slot") {
        connector.failure = HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE
        refusal { callFor(PHONE) } shouldBe HostVoiceV2ErrorCode.UPSTREAM_UNREACHABLE
        relay.busy shouldBe false
        connector.failure = null
        callFor(PHONE)
        relay.busy shouldBe true
    }
}

private fun ContractScope<RelayUnderTest>.arbitrationLaws() {
    law("a second call while one is active is busy and leaves the first untouched") {
        val first = callFor(PHONE)
        connector.links.single().push(DuplexFrame.Handshake)
        first.next(1) shouldBe listOf(LiveVoiceEvent.Ready)
        val epoch = devices.select(PHONE)
        refusal { relay.open(PHONE, epoch, AGENT) } shouldBe HostVoiceV2ErrorCode.BUSY
        connector.links.size shouldBe 1
        connector.links.single().closed shouldBe false
        first.send(LiveVoiceCommand.AppendAudio(byteArrayOf(1)))
        connector.links.single().sent.size shouldBe 1
    }
    law("the slot is free again once the call ended") {
        val call = callFor(PHONE)
        connector.links.single().push(DuplexFrame.Handshake)
        call.send(LiveVoiceCommand.End)
        call.untilEnd().last() shouldBe LiveVoiceEvent.Ended
        relay.busy shouldBe false
        callFor(PHONE)
        connector.links.size shouldBe 2
    }
    law("closing the session frees the slot") {
        callFor(PHONE).close()
        relay.busy shouldBe false
    }
}

private fun ContractScope<RelayUnderTest>.fencingLaws() {
    law("a call ends when its device is displaced by another") {
        val call = callFor(PHONE)
        connector.links.single().push(DuplexFrame.Handshake)
        devices.select(TABLET)
        val events = call.untilEnd()
        events.last() shouldBe LiveVoiceEvent.Ended
        relay.busy shouldBe false
    }
    law("a call ends when its device releases itself") {
        val call = callFor(PHONE)
        connector.links.single().push(DuplexFrame.Handshake)
        devices.release(PHONE)
        call.untilEnd().last() shouldBe LiveVoiceEvent.Ended
    }
    law("a call ends when its device's connection ends") {
        val call = callFor(PHONE)
        connector.links.single().push(DuplexFrame.Handshake)
        devices.connectionClosed(PHONE)
        call.untilEnd().last() shouldBe LiveVoiceEvent.Ended
    }
    law("a displaced device's later commands are refused as standby and reach no model") {
        val call = callFor(PHONE)
        connector.links.single().push(DuplexFrame.Handshake)
        call.next(1)
        devices.select(TABLET)
        refusal { call.send(LiveVoiceCommand.AppendAudio(byteArrayOf(5))) } shouldBe HostVoiceV2ErrorCode.STANDBY
        connector.links.single().sent.none { it is DuplexFrame.Audio } shouldBe true
    }
    law("another device's takeover does not touch a call that is not its device's") {
        val call = callFor(PHONE)
        connector.links.single().push(DuplexFrame.Handshake)
        call.next(1)
        devices.release(TABLET)
        call.send(LiveVoiceCommand.AppendAudio(byteArrayOf(2)))
        connector.links.single().sent.size shouldBe 1
    }
}

/** The real relay over the in-memory registry and a scripted duplex server. */
internal class LiveVoiceRelayRealContractSpec : LiveVoiceRelayContractSpec(
    relaySubject("LiveVoiceRelay(in-memory devices, scripted duplex)") {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val devices = InMemoryActiveVoiceDevices()
        val connector = FakeDuplexConnector()
        RelayUnderTest(LiveVoiceRelay(devices, connector, FakePersonas(), scope), devices, connector, cleanup = { scope.cancel() })
    },
)
