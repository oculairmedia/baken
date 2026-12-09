package com.letta.mobile.data.voice.session

import com.letta.mobile.data.voice.audio.port.VoiceAudio
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoiceError
import com.letta.mobile.data.voice.VoicePort
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.vad.ear.ScriptedSource
import com.letta.mobile.data.voice.consent.EndpointOrigin
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.host.HostVoiceWire
import com.letta.mobile.data.voice.host.client.FakeHostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
import com.letta.mobile.data.voice.host.client.SharedVoiceSetup
import com.letta.mobile.data.voice.host.client.VoiceFixtures
import com.letta.mobile.data.voice.host.client.reply
import com.letta.mobile.data.voice.live.FakeCapture
import com.letta.mobile.data.voice.live.FakeLiveVoiceSession
import com.letta.mobile.data.voice.live.FakeOpusCodec
import com.letta.mobile.data.voice.live.FakeTrackingPlayer
import com.letta.mobile.data.voice.live.port.LiveVoiceCommand
import com.letta.mobile.data.voice.live.LiveVoiceConfig
import com.letta.mobile.data.voice.live.LiveVoiceDriver
import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.call.LiveVoiceCallRequest
import com.letta.mobile.data.voice.live.call.LiveVoiceCalls
import com.letta.mobile.data.voice.live.call.LiveVoiceSeed
import com.letta.mobile.data.voice.loop.EngineLog
import com.letta.mobile.data.voice.loop.FakeEar
import com.letta.mobile.data.voice.loop.FakeMouth
import com.letta.mobile.data.voice.loop.FakeResponder
import com.letta.mobile.data.voice.loop.VoiceEngines
import com.letta.mobile.data.voice.loop.VoiceLoopRuntime
import com.letta.mobile.data.voice.responder.ClientMessageId
import com.letta.mobile.data.voice.responder.SentUtterance
import com.letta.mobile.data.voice.responder.VoiceChatSession
import com.letta.mobile.data.voice.responder.VoiceChatState
import com.letta.mobile.data.voice.responder.VoiceConversationKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive

internal class EscalationChat : VoiceChatSession {
    val mutable = MutableStateFlow(VoiceChatState(conversation = VoiceConversationKey("c1")))
    var stops = 0
    override val state: StateFlow<VoiceChatState> = mutable
    override suspend fun send(text: VoiceText): SentUtterance = SentUtterance(ClientMessageId("m1"))
    override fun stopRun() {
        stops++
    }
}

/** One live call's fakes, built by the factory the controller is given. */
internal class CallFakes(test: TestScope, request: LiveVoiceCallRequest) {
    val host = FakeLiveVoiceSession()
    val capture = FakeCapture()
    val player = FakeTrackingPlayer()
    val codec: OpusCodec = FakeOpusCodec()
    val seed = request.seed
    val driver = LiveVoiceDriver(
        host, capture, request.speaker(player), codec, LiveVoiceConfig(), request.microphoneMuted,
        StandardTestDispatcher(test.testScheduler),
    )
}

/** The controller over a host-shared setup, scripted loop engines and a factory of fake live calls. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class EscalationHarness(
    private val test: TestScope,
    microphoneAllowed: Boolean = true,
    offerCalls: Boolean = true,
    acknowledgeAudio: Boolean = true,
    link: FakeHostVoiceLink = hostLink(),
    private val listensOnServer: Boolean = true,
    private val failCalls: Boolean = false,
    private val transportCall: LiveVoiceCalls? = null,
    /** Whether the loop's engines take part in the host's voice device selection (the host-triage pipeline does, a speech server of its own does not). */
    private val usesHostDevice: Boolean = true,
) {
    val log = EngineLog()
    val ear = FakeEar(log)
    val chat = EscalationChat()
    val responder = FakeResponder()
    val engineRequests = mutableListOf<VoiceEngineRequest>()
    var allowed = microphoneAllowed
    var loops = 0
    var releases = 0
    var permissionAsks = 0
    val calls = mutableListOf<CallFakes>()
    val requests = mutableListOf<LiveVoiceCallRequest>()
    val store = VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore()).apply {
        if (acknowledgeAudio) acknowledgeHostAudio(EndpointOrigin("https://speech.example.invalid:443"))
    }
    val controller = VoiceModeController(
        sessions = VoiceChatSessions { chat },
        store = store,
        engines = object : VoiceEngineFactory {
            override fun create(request: VoiceEngineRequest): VoiceEngineSet {
                loops++
                engineRequests += request
                return VoiceEngineSet(VoiceEngines(ear, responder, FakeMouth(log)), usesHostDevice = usesHostDevice) { releases++ }
            }

            override fun listensOnServer(setup: VoiceSetup): Boolean = listensOnServer

            override val liveCalls: LiveVoiceCalls? = transportCall ?: if (offerCalls) LiveVoiceCalls { request ->
                requests += request
                check(!failCalls) { "the call could not be prepared" }
                CallFakes(test, request).also { calls += it }.driver
            } else null
        },
        microphone = object : MicrophoneAccess {
            override fun granted(): Boolean = allowed
            override fun request(onResult: (Boolean) -> Unit) {
                permissionAsks++
                onResult(allowed)
            }
        },
        runtime = VoiceLoopRuntime(test.backgroundScope, StandardTestDispatcher(test.testScheduler)),
        shared = SharedVoiceSetup(link),
    )
    val state: VoiceModeState get() = controller.state.value

    fun settle() = test.runCurrent()
}

/** Devices that open and say nothing: a microphone with no frames and a speaker that renders nothing. */
private class SilentAudio : VoiceAudio {
    override fun microphone(format: AudioFrameFormat): AudioFrameSource = ScriptedSource(emptyList())

    override fun deviceChanges(): kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow()

    override fun speaker(): com.letta.mobile.data.voice.audio.AudioPlayer = FakeTrackingPlayer()
}

/** A host link whose `voice.v2.device.state` answers [deviceState]: this device's standing on the host right now. */
private fun hostLink(deviceState: () -> String = { "standby" }): FakeHostVoiceLink =
    FakeHostVoiceLink(setOf(HostVoiceWire.CAPABILITY)).apply {
        val both = VoiceFixtures.case(HostVoiceWire.SETUP_GET, "listening and speaking available")
        answer = { method, _ ->
            when (method) {
                HostVoiceWire.SETUP_GET -> reply(both.response)
                "voice.v2.device.state" -> HostVoiceReply(true, kotlinx.serialization.json.buildJsonObject {
                    put("state", kotlinx.serialization.json.JsonPrimitive(deviceState()))
                })
                else -> HostVoiceReply(false, error = "voice.not_configured")
            }
        }
    }

private fun standbyPush() = kotlinx.serialization.json.Json.parseToJsonElement(
    """{"type":"voice_v2_device","state":"standby","reason":"taken_over"}""",
) as kotlinx.serialization.json.JsonObject

/** Escalation: the loop gives way to a live call and comes back, under the rules of a press. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceModeEscalationTest {
    @Test
    fun anEscalationFromATurnStartsTheCallWithThatTurnSoTheHostCanSeedIt() = runTest {
        val transport = RecordingLiveTransport()
        val calls = com.letta.mobile.data.voice.live.call.HostLiveVoiceCalls(transport, SilentAudio(), FakeOpusCodec())
        val h = EscalationHarness(this, transportCall = calls)
        h.settle()
        h.controller.escalate(LiveVoiceSeed(turn = VoiceTurnRef("turn-7")))
        h.settle()
        val start = transport.calls.first { it.first == "voice.v2.live.start" }.second
        assertEquals("turn-7", start["turn_id"]?.jsonPrimitive?.content)
        h.controller.stop()
        h.settle()
    }

    @Test
    fun aManualCallStartsWithoutATurn() = runTest {
        val transport = RecordingLiveTransport()
        val calls = com.letta.mobile.data.voice.live.call.HostLiveVoiceCalls(transport, SilentAudio(), FakeOpusCodec())
        val h = EscalationHarness(this, transportCall = calls)
        h.settle()
        h.controller.escalate()
        h.settle()
        val start = transport.calls.first { it.first == "voice.v2.live.start" }.second
        assertNull(start["turn_id"])
        h.controller.stop()
        h.settle()
    }

    @Test
    fun whatThePersonSaidOnACallReachesTheWordsVoiceModeShows() = runTest {
        val transport = RecordingLiveTransport()
        val calls = LiveVoiceCalls { request ->
            LiveVoiceDriver(
                com.letta.mobile.data.voice.live.call.HostLiveVoiceSession(
                    transport, com.letta.mobile.data.voice.host.v2.live.LiveStartRequest(),
                ),
                FakeCapture(), request.speaker(FakeTrackingPlayer()), FakeOpusCodec(),
                codecDispatcher = StandardTestDispatcher(testScheduler),
            )
        }
        val h = EscalationHarness(this, transportCall = calls)
        h.settle()
        h.controller.escalate()
        h.settle()
        transport.receive("""{"type":"session.created"}""")
        transport.receive("""{"type":"conversation.item.created","item":{"id":"item_u1","type":"message","role":"user"}}""")
        h.settle()
        assertNull(h.controller.partialTranscript.value)
        transport.receive("""{"type":"input_audio_buffer.speech_started","item_id":"item_u1"}""")
        h.settle()
        assertEquals(VoiceModeState.Hearing, h.controller.state.value)
        assertEquals(true, h.controller.liveWords.value?.awaitingTranscript)
        transport.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"item_u1"}""")
        h.settle()
        assertEquals(true, h.controller.liveWords.value?.awaitingTranscript)
        transport.receive(
            """{"type":"conversation.item.done","item":{"id":"item_u1","type":"message","role":"user","transcript":"is it raining"}}""",
        )
        h.settle()
        assertEquals(VoiceText("is it raining"), h.controller.partialTranscript.value)
        assertEquals(false, h.controller.liveWords.value?.awaitingTranscript)
        transport.receive("""{"type":"response.audio_transcript.delta","item_id":"item_a1","delta":"Not"}""")
        h.settle()
        assertEquals(VoiceText("Not"), h.controller.liveWords.value?.caption)
        transport.receive("""{"type":"response.audio_transcript.delta","item_id":"item_a1","delta":" yet"}""")
        h.settle()
        assertEquals(VoiceText("Not yet"), h.controller.liveWords.value?.caption)
        transport.receive(
            """{"type":"conversation.item.done","item":{"id":"item_a1","type":"message","role":"assistant","transcript":"Not yet."}}""",
        )
        h.settle()
        assertEquals(VoiceText("Not yet."), h.controller.liveWords.value?.caption)
        h.controller.stop()
        h.settle()
    }

    @Test
    fun onceTheReplyEndsAndTheCallListensAgainTheFinishedTurnsWordsAreNotShown() = runTest {
        val transport = RecordingLiveTransport()
        val player = FakeTrackingPlayer()
        val calls = LiveVoiceCalls { request ->
            LiveVoiceDriver(
                com.letta.mobile.data.voice.live.call.HostLiveVoiceSession(
                    transport, com.letta.mobile.data.voice.host.v2.live.LiveStartRequest(),
                ),
                FakeCapture(), request.speaker(player), FakeOpusCodec(),
                codecDispatcher = StandardTestDispatcher(testScheduler),
            )
        }
        val h = EscalationHarness(this, transportCall = calls)
        h.settle()
        h.controller.escalate()
        h.settle()
        transport.receive("""{"type":"session.created"}""")
        transport.receive("""{"type":"input_audio_buffer.speech_started","item_id":"item_u1"}""")
        transport.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"item_u1"}""")
        transport.receive(
            """{"type":"conversation.item.done","item":{"id":"item_u1","type":"message","role":"user","transcript":"is it raining"}}""",
        )
        h.settle()
        // Awaiting the reply: the words just finished are still there to show.
        assertEquals(VoiceModeState.WaitingForReply, h.state)
        assertEquals(VoiceText("is it raining"), h.controller.partialTranscript.value)
        assertEquals(VoiceText("is it raining"), h.controller.liveWords.value?.transcript)
        transport.receive("""{"type":"response.audio_transcript.delta","item_id":"item_a1","delta":"Not yet."}""")
        transport.receive("""{"type":"response.audio.delta","item_id":"item_a1","delta":"AAA="}""")
        h.settle()
        assertEquals(VoiceModeState.Speaking, h.state)
        assertEquals(VoiceText("Not yet."), h.controller.liveWords.value?.caption)
        // The reply is heard in full and over: the call listens again, and the old turn's words are gone.
        player.render(player.submitted)
        transport.receive("""{"type":"response.audio.done","item_id":"item_a1"}""")
        transport.receive("""{"type":"response.done"}""")
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertNull(h.controller.partialTranscript.value)
        assertNull(h.controller.liveWords.value?.transcript)
        // A new turn's words show again.
        transport.receive("""{"type":"input_audio_buffer.speech_started","item_id":"item_u2"}""")
        transport.receive("""{"type":"input_audio_buffer.speech_stopped","item_id":"item_u2"}""")
        transport.receive(
            """{"type":"conversation.item.done","item":{"id":"item_u2","type":"message","role":"user","transcript":"and tomorrow"}}""",
        )
        h.settle()
        assertEquals(VoiceText("and tomorrow"), h.controller.partialTranscript.value)
        h.controller.stop()
        h.settle()
    }

    @Test
    fun escalationOpensAdminThenLiveStreamAndMovesFramesInBothDirections() = runTest {
        val transport = RecordingLiveTransport()
        val capture = FakeCapture()
        val player = FakeTrackingPlayer()
        val calls = LiveVoiceCalls { request ->
            LiveVoiceDriver(
                com.letta.mobile.data.voice.live.call.HostLiveVoiceSession(
                    transport, com.letta.mobile.data.voice.host.v2.live.LiveStartRequest(),
                ),
                capture, request.speaker(player), FakeOpusCodec(),
                codecDispatcher = StandardTestDispatcher(testScheduler),
            )
        }
        val h = EscalationHarness(this, transportCall = calls)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(listOf("voice.v2.live.start", "/letta/voice-live/1"), transport.opens)
        assertEquals(VoiceModeState.Connecting, h.state)
        transport.receive("""{"type":"session.created"}""")
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        capture.feed(ByteArray(3840))
        transport.receive("""{"type":"response.audio.delta","item_id":"reply","delta":"AAA="}""")
        h.settle()
        assertTrue(transport.sent.any { "input_audio_buffer.append" in it })
        assertTrue(player.submitted > 0)
        h.controller.stop()
        h.settle()
        assertTrue("voice.v2.live.end" in transport.opens)
    }

    @Test
    fun escalationDoesNotStartWithoutThisDevicesHostAudioAcknowledgement() = runTest {
        val h = EscalationHarness(this, acknowledgeAudio = false)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(VoiceModeState.NeedsSetup(VoiceSetupGap.NO_DEVICE_ACK), h.state)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.ear.listening)
    }

    @Test
    fun escalationNeedsTheHostAudioAcknowledgementEvenWhenTheLoopListensOnTheDevice() = runTest {
        val h = EscalationHarness(this, acknowledgeAudio = false, listensOnServer = false)
        h.settle()
        h.controller.press()
        h.settle()
        assertTrue(h.ear.listening, "the loop needs no acknowledgement: it listens on the device")
        h.controller.escalate()
        h.settle()
        assertTrue(h.calls.isEmpty(), "a call sends the microphone to the host, so it needs this device's acknowledgement")
        assertTrue(h.requests.isEmpty())
        assertTrue(h.ear.listening, "the running loop is left alone")
    }

    @Test
    fun aCallFactoryThatThrowsOnAColdStartSettlesInAPreparationError() = runTest {
        val h = EscalationHarness(this, failCalls = true)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(VoiceModeState.Error(VoiceErrorCode.PREPARATION_FAILED), h.state)
        assertTrue(h.calls.isEmpty())
        h.controller.press()
        h.settle()
        assertTrue(h.ear.listening, "the controller still takes commands")
    }

    @Test
    fun aCallFactoryThatThrowsLeavesTheRunningLoopAndStopStillWorks() = runTest {
        val h = EscalationHarness(this, failCalls = true)
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate()
        h.settle()
        assertTrue(h.ear.listening, "the loop keeps the microphone when the call cannot be prepared")
        assertEquals(VoiceModeState.Listening, h.state)
        h.controller.stop()
        h.settle()
        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.ear.listening)
    }

    @Test
    fun escalatingFromTheLoopHandsTheMicrophoneToTheCallAndBackWhenItEnds() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        assertTrue(h.ear.listening)

        h.controller.escalate(LiveVoiceSeed(VoiceText("hello")))
        h.settle()

        assertFalse(h.ear.listening, "the loop gave up the microphone before the call opened it")
        assertEquals(1, h.releases)
        assertTrue(h.calls.single().capture.active)
        assertEquals(VoiceModeState.Listening, h.state)

        h.calls.single().driver.end()
        h.settle()

        assertEquals(2, h.loops, "the loop comes back")
        assertTrue(h.ear.listening)
        assertFalse(h.calls.single().capture.active)
        assertTrue(h.calls.single().host.closed)
        assertEquals(VoiceModeState.Listening, h.state)
    }

    @Test
    fun hostEscalationStartsOneCallAndATapDoesNotStartAnother() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        val turn = VoiceTurnRef("host-turn")
        h.ear.hear(VoiceEarEvent.EndOfTurn(VoiceUtterance(
            VoiceText("call me"), decision = VoiceDecision.EscalateToCall(wantsSeedAudio = true), turn = turn,
        )))
        h.settle()
        assertEquals(1, h.calls.size, "the host request starts a call without a tap")
        assertTrue(h.calls.single().capture.active)
        assertEquals(turn, h.requests.single().seed.turn)
        assertTrue(h.requests.single().seed.wantsSeedAudio)
        h.controller.escalate()
        h.settle()
        assertEquals(1, h.calls.size, "the tap cannot start a second call")
    }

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
        assertEquals(com.letta.mobile.data.voice.host.client.DeviceIntent.CLAIM, h.requests.single().deviceIntent)
    }

    @Test
    fun aCallTheButtonStartsTakesTheVoiceDeviceOver() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(com.letta.mobile.data.voice.host.client.DeviceIntent.TAKE_OVER, h.requests.single().deviceIntent)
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
        h.engineRequests.single().nextDeviceIntent()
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
        h.engineRequests.single().nextDeviceIntent()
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
        h.engineRequests.single().nextDeviceIntent()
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

    @Test
    fun theSeedAndTheHostRouteReachTheCallFactoryWithoutLeakingWords() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate(LiveVoiceSeed(VoiceText("secret words")))
        h.settle()
        val request = h.requests.single()
        assertEquals("secret words", request.seed.utterance?.value)
        assertEquals(VoiceConversationKey("c1"), request.conversation)
        assertFalse("secret" in request.toString() || "secret" in request.seed.toString())
    }

    @Test
    fun aColdEscalationStartsACallWithNoLoopAndEndsInOff() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(0, h.loops)
        assertTrue(h.calls.single().capture.active)

        h.controller.stop()
        h.settle()

        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.calls.single().capture.active)
        assertTrue(h.calls.single().host.closed)
        assertEquals(0, h.loops)
    }

    @Test
    fun stopEndsTheCallLikeItEndsALoopAndTheLoopDoesNotComeBack() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate()
        h.settle()

        h.controller.stop()
        h.settle()

        assertEquals(VoiceModeState.Off, h.state)
        assertEquals(1, h.loops)
        assertFalse(h.ear.listening)
        assertTrue(h.calls.single().host.sent.any { it === LiveVoiceCommand.End })
    }

    @Test
    fun aConversationChangeEndsTheCall() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate()
        h.settle()

        h.chat.mutable.value = VoiceChatState(conversation = VoiceConversationKey("c2"))
        h.settle()

        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.calls.single().capture.active)
        assertTrue(h.calls.single().host.closed)
        assertEquals(1, h.loops, "no loop is resumed into the conversation the person left")
        assertEquals(0, h.chat.stops)
    }

    @Test
    fun aRefusedMicrophoneSettlesInNeedsPermissionAndStartsNoCall() = runTest {
        val h = EscalationHarness(this, microphoneAllowed = false)
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(1, h.permissionAsks)
        assertEquals(VoiceModeState.NeedsMicPermission, h.state)
        assertTrue(h.calls.isEmpty())
    }

    @Test
    fun withoutAHostRouteTheLoopKeepsRunningAndNoCallStarts() = runTest {
        val h = EscalationHarness(this, link = FakeHostVoiceLink(emptySet()))
        h.store.save(VoiceSetupDraft("http://127.0.0.1:8880", consent = true))
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate()
        h.settle()
        assertTrue(h.calls.isEmpty())
        assertTrue(h.ear.listening, "the running loop is not taken down by a refused escalation")
        assertEquals(VoiceModeState.Listening, h.state)
    }

    @Test
    fun withoutACallFactoryEscalationDoesNothing() = runTest {
        val h = EscalationHarness(this, offerCalls = false)
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate()
        h.settle()
        assertTrue(h.ear.listening)
        assertEquals(1, h.loops)
    }

    @Test
    fun aSecondEscalationWhileACallRunsIsIgnored() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.escalate()
        h.settle()
        h.controller.escalate()
        h.settle()
        assertEquals(1, h.calls.size)
    }

    @Test
    fun theHostHangingUpEndsTheCallAndResumesTheLoop() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate()
        h.settle()
        val hostSide = h.calls.single()
        hostSide.host.hangUp()
        h.settle()
        assertEquals(2, h.loops)
        assertEquals(VoiceModeState.Listening, h.state)
    }

    @Test
    fun aFailedCallStopsVoiceModeWithTheCallsCode() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.press()
        h.settle()
        h.controller.escalate()
        h.settle()
        h.calls.single().host.fail(VoiceErrorCode.UNAUTHORIZED)
        h.settle()
        assertEquals(VoiceModeState.Error(VoiceErrorCode.UNAUTHORIZED), h.state)
        assertEquals(1, h.loops)
        assertFalse(h.calls.single().capture.active)
    }

    @Test
    fun shutdownEndsARunningCallAndReleasesEverything() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.escalate()
        h.settle()
        h.controller.shutdown()
        h.settle()
        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.calls.single().capture.active)
        assertTrue(h.calls.single().host.closed)
    }

    @Test
    fun theSpeakerMuteFollowsTheCallsSpeaker() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.escalate()
        h.settle()
        h.controller.controls.setMicrophoneMuted(true)
        assertTrue(h.requests.single().microphoneMuted.value)
        assertNull(h.requests.single().agentId)
    }

    @Test
    fun aPressWhileTheCallIsSpeakingInterruptsIt() = runTest {
        val h = EscalationHarness(this)
        h.settle()
        h.controller.escalate()
        h.settle()
        val call = h.calls.single()
        val item = LiveVoiceItemId("i1")
        call.host.speak(item, 2, 480)
        call.host.pump(2)
        h.settle()
        call.player.awaitSubmitted(960)
        h.settle()
        assertEquals(VoiceModeState.Speaking, h.state)

        assertEquals(VoicePress.INTERRUPTED, h.controller.press())
        h.settle()

        assertTrue(call.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        assertEquals(VoiceModeState.Listening, h.state)
    }
}
