package com.letta.mobile.data.voice.session

import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoiceError
import com.letta.mobile.data.voice.VoicePort
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.host.HostVoiceWire
import com.letta.mobile.data.voice.host.client.FakeHostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
import com.letta.mobile.data.voice.host.client.VoiceFixtures
import com.letta.mobile.data.voice.host.client.reply
import com.letta.mobile.data.voice.live.FakeCapture
import com.letta.mobile.data.voice.live.FakeOpusCodec
import com.letta.mobile.data.voice.live.FakeTrackingPlayer
import com.letta.mobile.data.voice.live.LiveVoiceDriver
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.live.LiveStartRequest
import com.letta.mobile.data.voice.live.call.HostLiveVoiceSession
import com.letta.mobile.data.voice.live.call.LiveVoiceCalls
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Device handoff: who may take the host's voice device, and how a session ends when it loses it. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceModeDeviceHandoffTest {
    @Test
    fun aCallTheHostEscalatedToClaimsAFreeDeviceAndNeverStealsOne() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        h.ear.hear(VoiceEarEvent.EndOfTurn(VoiceUtterance(
            VoiceText("call me"), decision = VoiceDecision.EscalateToCall(), turn = VoiceTurnRef("host-turn"),
        )))
        h.settle()
        assertEquals(com.letta.mobile.data.voice.host.client.DeviceIntent.CLAIM, h.callIntents.single())
    }

    @Test
    fun aCallTheButtonStartsTakesTheVoiceDeviceOver() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(com.letta.mobile.data.voice.host.client.DeviceIntent.TAKE_OVER, h.callIntents.single())
    }

    @Test
    fun aDisplacedDeviceEndsItsLoopCalmlyAndDoesNotLoop() = runTest {
        val link = hostLink()
        val h = EscalationHarness(this, link = link)
        h.settle()
        h.controller.press()
        h.settle()
        assertTrue(h.ear.listening)
        // The session's first turn spent its takeover: it now holds the device.
        h.engineRequests.single().holdDevice()
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.MovedToAnotherDevice, h.state)
        assertFalse(h.state.active)
        assertFalse(h.ear.listening)
        assertEquals(1, h.releases, "the microphone and speaker are released")
        assertEquals(1, h.loops, "nothing restarts by itself")
        // A push that is not a loss of the selection changes nothing: voice mode is off, and a press starts it here again.
        link.devicePushes.emit(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"type":"voice_v2_device","state":"active","reason":"selected"}""",
        ) as kotlinx.serialization.json.JsonObject)
        h.settle()
        assertEquals(VoiceModeState.MovedToAnotherDevice, h.state)
        assertEquals(VoicePress.STARTED, h.controller.press())
        h.settle()
        assertTrue(h.ear.listening)
    }

    @Test
    fun aLateStandbyPushDoesNotKillASessionThatHasTheDeviceAgain() = runTest {
        var standing = "standby"
        val link = hostLink { standing }
        val h = EscalationHarness(this, link = link)
        h.settle()
        h.controller.press()
        h.settle()
        h.engineRequests.single().holdDevice()
        // The device was lost and taken back (the session restarted and re-selected) before the old push arrived.
        standing = "active"
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
        assertEquals(0, h.releases)
        // The same push while the host still says standby is a real loss and stops the session.
        standing = "standby"
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.MovedToAnotherDevice, h.state)
        assertEquals(1, h.releases)
    }

    @Test
    fun aStandbyPushBeforeTheHostAcceptsTheTakeoverDoesNotEndTheNewSession() = runTest {
        val link = hostLink()
        val h = EscalationHarness(this, link = link)
        h.settle()
        h.controller.press()
        h.settle()
        val request = h.engineRequests.single()
        // The first turn spent the takeover and sent voice.v2.device.select, which the host has not answered yet.
        request.nextDeviceIntent()
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
        assertEquals(0, h.releases)
        // The host accepts the selection: the session holds the device now, and a current displacement ends it.
        request.deviceSelected()
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.MovedToAnotherDevice, h.state)
        assertEquals(1, h.releases)
    }

    @Test
    fun aStandbyReadIssuedBeforeThisLoopsTakeoverWasSpentDoesNotEndIt() = runTest {
        lateinit var request: VoiceEngineRequest
        val link = hostLink {
            // The loop's takeover is spent (it selected the device) while the host is still being asked.
            request.holdDevice()
            "standby"
        }
        val h = EscalationHarness(this, link = link)
        h.settle()
        h.controller.press()
        h.settle()
        request = h.engineRequests.single()
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
        assertEquals(0, h.releases)
    }

    /** A call whose `live.start` the host answers only when the test says so, over the recording transport. */
    private class GatedLiveStart(val inner: RecordingLiveTransport) : HostVoiceLink by inner {
        val accepted = CompletableDeferred<Unit>()

        override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
            if (method == HostVoiceV2Wire.LIVE_START) accepted.await()
            return inner.call(method, params)
        }
    }

    private fun TestScope.callsOver(transport: HostVoiceLink) = LiveVoiceCalls { request ->
        LiveVoiceDriver(
            HostLiveVoiceSession(transport, LiveStartRequest(), ownership = request.ownership),
            FakeCapture(), request.speaker(FakeTrackingPlayer()), FakeOpusCodec(),
            codecDispatcher = StandardTestDispatcher(testScheduler),
        )
    }

    @Test
    fun aDisplacementBeforeTheHostAcceptsAnExplicitCallDoesNotEndIt() = runTest {
        val transport = GatedLiveStart(RecordingLiveTransport())
        val link = hostLink()
        val h = EscalationHarness(this, link = link, transportCall = callsOver(transport))
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(VoiceModeState.Connecting, h.state)
        // live.start is unanswered: a loss the host reports now is about the device's earlier holder, not this call.
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.Connecting, h.state)
        transport.accepted.complete(Unit)
        h.settle()
        transport.inner.receive("""{"type":"session.created"}""")
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
    }

    @Test
    fun aDisplacementAfterTheHostAcceptsTheCallButBeforeItIsReadyEndsItCalmly() = runTest {
        val transport = GatedLiveStart(RecordingLiveTransport())
        val link = hostLink()
        val h = EscalationHarness(this, link = link, transportCall = callsOver(transport))
        h.settle()
        h.controller.escalate()
        h.settle()
        transport.accepted.complete(Unit)
        h.settle()
        // live.start succeeded and session.created has not come: the call holds the device, so a loss is the call's.
        assertEquals(VoiceModeState.Connecting, h.state)
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.MovedToAnotherDevice, h.state)
        assertFalse(h.state.active)
    }

    @Test
    fun aLoopStartsOnTheRouteTheStartCheckedNotOnASecondReadOfTheSharedSetup() = runTest {
        var reads = 0
        val both = VoiceFixtures.case(HostVoiceWire.SETUP_GET, "listening and speaking available")
        val nothing = VoiceFixtures.case(HostVoiceWire.SETUP_GET, "nothing stored")
        val link = FakeHostVoiceLink(setOf(HostVoiceWire.CAPABILITY)).apply {
            // The first two reads (the controller's own, and the start's) see the setup; a third would see it cleared.
            answer = { _, _ -> reply(if (++reads <= 2) both.response else nothing.response) }
        }
        val h = EscalationHarness(this, link = link)
        h.settle()
        h.controller.press()
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(
            h.engineRequests.single().route is com.letta.mobile.data.voice.host.client.VoiceRoute.Host,
            "the loop runs on the route that was checked",
        )
    }

    @Test
    fun aSessionThatHasNotSelectedTheDeviceYetIsNotEndedByAPushAboutAnEarlierLoss() = runTest {
        val link = hostLink()
        val h = EscalationHarness(this, link = link)
        h.settle()
        h.controller.press()
        h.settle()
        // No turn yet: the takeover is unspent, so the push cannot be about this session.
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
    }

    @Test
    fun aSessionOnASpeechServerOfItsOwnIgnoresTheHostsDeviceSelection() = runTest {
        val link = hostLink()
        val h = EscalationHarness(this, link = link, usesHostDevice = false)
        h.settle()
        h.controller.press()
        h.settle()
        h.engineRequests.single().holdDevice()
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
        assertEquals(0, h.releases)
    }

    @Test
    fun aDeviceThatMissedThePushLeavesTheSessionOnItsRefusedTurnInsteadOfRepeatingIt() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        // The first turn spent the takeover and the host accepted it; this device then lost the device without hearing of it.
        h.engineRequests.single().holdDevice()
        h.ear.say(VoiceText("what time is it"))
        h.settle()
        h.responder.last.send(VoiceReplyEvent.Failed(VoiceError(VoiceErrorCode.DEVICE_NOT_SELECTED, VoicePort.RESPONDER)))
        h.settle()
        assertEquals(VoiceModeState.MovedToAnotherDevice, h.state)
        assertFalse(h.ear.listening, "the microphone is released")
        assertEquals(1, h.releases)
        assertEquals(1, h.loops, "nothing restarts by itself")
    }

    @Test
    fun aRetryQueuedBeforeAnOldRefusalIsActedOnIsNotEndedByIt() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        h.engineRequests.single().holdDevice()
        h.ear.say(VoiceText("what time is it"))
        h.settle()
        h.responder.last.send(VoiceReplyEvent.Failed(VoiceError(VoiceErrorCode.DEVICE_NOT_SELECTED, VoicePort.RESPONDER)))
        // The person presses Retry in the same instant, before the refusal has been acted on.
        h.controller.retry()
        h.settle()
        assertFalse(h.state == VoiceModeState.MovedToAnotherDevice, "the retry's new turn was ended by the old turn's refusal")
        assertEquals(0, h.releases)
    }

    @Test
    fun aRefusedTurnOnASpeechServerOfItsOwnIsNotADeviceLoss() = runTest {
        val h = EscalationHarness(this, usesHostDevice = false)
        h.settle()
        h.controller.press()
        h.settle()
        h.ear.say(VoiceText("what time is it"))
        h.settle()
        h.responder.last.send(VoiceReplyEvent.Failed(VoiceError(VoiceErrorCode.DEVICE_NOT_SELECTED, VoicePort.RESPONDER)))
        h.settle()
        assertTrue(h.state is VoiceModeState.TurnFailed)
        assertEquals(0, h.releases)
    }

    @Test
    fun aDisplacedDeviceEndsItsCallCalmly() = runTest {
        val link = hostLink()
        val h = EscalationHarness(this, link = link)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertTrue(h.calls.single().capture.active)
        link.devicePushes.emit(standbyPush())
        h.settle()
        assertEquals(VoiceModeState.MovedToAnotherDevice, h.state)
        assertFalse(h.calls.single().capture.active, "the microphone is released")
        assertEquals(1, h.calls.size, "no second call opens")
    }
}

/** Spends the takeover on a turn and has the host accept its selection: the session holds the device. */
private fun VoiceEngineRequest.holdDevice() {
    nextDeviceIntent()
    deviceSelected()
}
