package ca.oculair.baken.data.voice.session

import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.VoiceError
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoicePort
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.activation.VoiceActivationEvent
import ca.oculair.baken.data.voice.activation.VoiceActivationKind
import ca.oculair.baken.data.voice.host.client.DeviceIntent
import ca.oculair.baken.data.voice.session.choice.WakeActivations
import ca.oculair.baken.data.voice.audio.pcm.VoiceLevelMeter
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import ca.oculair.baken.data.voice.engine.VoiceReplyEvent
import ca.oculair.baken.data.voice.loop.EngineLog
import ca.oculair.baken.data.voice.loop.FakeEar
import ca.oculair.baken.data.voice.loop.FakeMouth
import ca.oculair.baken.data.voice.loop.FakeResponder
import ca.oculair.baken.data.voice.loop.VoiceEngines
import ca.oculair.baken.data.voice.loop.VoiceLoopRuntime
import ca.oculair.baken.data.voice.responder.ClientMessageId
import ca.oculair.baken.data.voice.responder.SentUtterance
import ca.oculair.baken.data.voice.responder.VoiceChatSession
import ca.oculair.baken.data.voice.responder.VoiceChatState
import ca.oculair.baken.data.voice.responder.VoiceConversationKey
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Long enough for a smoothed level to settle on a steady reading. */
private const val LEVEL_SETTLE_MILLIS = 600L

/** The quiet the tests give a goodbye before voice mode ends. */
private val GRACE = 6.seconds

/** A chat session whose conversation the test moves. */
private class FakeChatSession : VoiceChatSession {
    val mutable = MutableStateFlow(VoiceChatState(conversation = VoiceConversationKey("c1")))
    var stops = 0

    override val state: StateFlow<VoiceChatState> = mutable

    override suspend fun send(text: VoiceText): SentUtterance = SentUtterance(ClientMessageId("m1"))

    override fun stopRun() {
        stops++
    }
}

/** A permission that answers what the test says, synchronously. */
private class FakeMicrophone(var allowed: Boolean, var answer: Boolean = allowed) : MicrophoneAccess {
    var requests = 0

    override fun granted(): Boolean = allowed

    override fun request(onResult: (Boolean) -> Unit) {
        requests++
        allowed = answer
        onResult(answer)
    }
}

/** A wake listener the test fires by hand. */
private class FakeWake : WakeActivations {
    val hits = MutableSharedFlow<VoiceActivationEvent>(extraBufferCapacity = 8)
    override val activations: Flow<VoiceActivationEvent> = hits
    override fun listening(on: Boolean) = Unit
    override fun reclaim() = Unit
}

/** The controller over the loop's scripted fakes, on the test scheduler. */
@OptIn(ExperimentalCoroutinesApi::class)
private class ControllerHarness(
    private val test: TestScope,
    microphoneAllowed: Boolean = true,
    device: Boolean = false,
    bargeInByVoice: Boolean = true,
) {
    val log = EngineLog()
    val ear = FakeEar(log)
    val mouth = FakeMouth(log)
    val responder = FakeResponder()
    val chat = FakeChatSession()
    val microphone = FakeMicrophone(microphoneAllowed)
    val store = VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore())
    var creates = 0
    var intents = mutableListOf<DeviceIntent>()
    var lastRequest: VoiceEngineRequest? = null
    var releases = 0
    val wake = FakeWake()
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(test.testScheduler.currentTime)
    }
    val controller = VoiceModeController(
        sessions = VoiceChatSessions { chat },
        store = store,
        engines = object : VoiceEngineFactory {
            override val deviceSpeech = device
            override fun create(request: VoiceEngineRequest): VoiceEngineSet {
                intents += request.deviceIntent
                lastRequest = request
                creates++
                return VoiceEngineSet(VoiceEngines(ear, responder, mouth), bargeInByVoice = bargeInByVoice) { releases++ }
            }

            override val wakeActivations: WakeActivations = wake
        },
        microphone = microphone,
        runtime = VoiceLoopRuntime(test.backgroundScope, StandardTestDispatcher(test.testScheduler), clock),
    ).also { it.goodbyeGrace = GRACE }

    /** A turn the person says, answered with [farewell] and played to its end. */
    suspend fun converse(said: String, farewell: String = "Bye for now. ") {
        ear.say(VoiceText(said))
        settle()
        responder.last.send(VoiceReplyEvent.Text(VoiceText(farewell)))
        responder.last.send(VoiceReplyEvent.Completed)
        settle()
    }

    suspend fun finishSpeaking() {
        mouth.finishAll()
        settle()
    }

    val state: VoiceModeState get() = controller.state.value

    fun configure(consent: Boolean = true) {
        assertEquals(null, store.save(VoiceSetupDraft("http://127.0.0.1:8880", consent = consent)))
        settle()
    }

    fun settle() = test.runCurrent()

    fun press(): VoicePress = controller.press().also { settle() }
}

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceModeControllerTest {
    @Test
    fun configuredServerRemainsSelectedEvenIfUnreachable() = runTest {
        val h = ControllerHarness(this, device = true)
        h.configure()
        h.press()
        assertEquals(false, h.lastRequest?.onDevice)
    }

    @Test
    fun phoneOverrideLeavesTheServerReadyToSwitchBack() = runTest {
        val h = ControllerHarness(this, device = true)
        h.configure()
        val server = h.store.setup.value
        h.store.phoneSelected = true
        h.press()
        assertEquals(true, h.lastRequest?.onDevice)
        h.press()
        h.store.phoneSelected = false
        h.press()
        assertEquals(false, h.lastRequest?.onDevice)
        assertEquals(server, h.store.setup.value)
    }

    @Test
    fun phoneFailuresAllowAnotherStart() = runTest {
        val h = ControllerHarness(this, device = true)
        h.press()
        for (code in listOf(VoiceErrorCode.DEVICE_ENGINE, VoiceErrorCode.DEVICE_LANGUAGE,
            VoiceErrorCode.DEVICE_SPEAKING, VoiceErrorCode.DEVICE_RECOGNITION, VoiceErrorCode.PERMISSION_REQUIRED)) {
            h.ear.hear(VoiceEarEvent.Failed(VoiceError(code, VoicePort.EAR)))
            h.settle()
            assertTrue(!h.state.active)
            h.press()
            assertEquals(VoiceModeState.Listening, h.state)
        }
    }

    @Test
    fun deviceWakeKeepsHandsFreeIntent() = runTest {
        val h = ControllerHarness(this, device = true)
        h.settle()
        h.wake.hits.emit(VoiceActivationEvent.Activated(VoiceActivationKind.WAKE_WORD))
        h.settle()
        assertEquals(true, h.lastRequest?.onDevice)
        assertEquals(listOf(DeviceIntent.NONE), h.intents)
    }

    @Test
    fun deviceSpeechStartsWithoutSetupAndReleases() = runTest {
        val h = ControllerHarness(this, device = true)
        h.press()
        assertEquals(1, h.creates)
        h.press()
        assertEquals(1, h.releases)
    }

    @Test
    fun explicitPressCarriesDeviceSelectionIntentIntoTheEngines() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.settle()
        assertEquals(listOf(DeviceIntent.TAKE_OVER), h.intents)
    }

    @Test
    fun theWakePhraseNeverSelectsOrStealsTheVoiceDevice() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.wake.hits.emit(VoiceActivationEvent.Activated(VoiceActivationKind.WAKE_WORD))
        h.settle()
        assertEquals(listOf(DeviceIntent.NONE), h.intents)
        assertEquals(VoiceModeState.Listening, h.state)
    }

    @Test
    fun retryAsksForTheDeviceAgainBecauseThePersonAskedAgain() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        // The takeover was spent by the session's first turn; a failure then shows the card whose Retry asks again.
        h.lastRequest!!.deviceIntent = DeviceIntent.CLAIM
        h.controller.retry()
        h.settle()
        assertEquals(DeviceIntent.TAKE_OVER, h.lastRequest!!.deviceIntent)
        assertEquals(1, h.creates, "a retry keeps the running session")
    }

    @Test
    fun ofConcurrentTurnsExactlyOneTakesTheDeviceOver() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        val request = h.lastRequest!!
        val gate = CompletableDeferred<Unit>()
        val turns = (1..64).map { async(Dispatchers.Default) { gate.await(); request.nextDeviceIntent() } }
        gate.complete(Unit)
        val intents = turns.awaitAll()
        assertEquals(1, intents.count { it == DeviceIntent.TAKE_OVER })
        assertEquals(63, intents.count { it == DeviceIntent.CLAIM })
    }

    @Test
    fun aSessionNeverReadsAsHoldingTheDeviceWhileItsTakeoverIsBeingSpentAndNotYetAccepted() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        val request = h.lastRequest!!
        // One ownership value is swapped whole: whatever the racing turns do, no reader sees "holds" before the host accepts.
        val observedHolding = atomic(false)
        val stop = atomic(false)
        val gate = CompletableDeferred<Unit>()
        val reader = async(Dispatchers.Default) {
            gate.await()
            while (!stop.value) if (request.holdsDevice) observedHolding.value = true
        }
        val spenders = (1..32).map { async(Dispatchers.Default) { gate.await(); request.nextDeviceIntent() } }
        gate.complete(Unit)
        spenders.awaitAll()
        stop.value = true
        reader.await()
        assertFalse(observedHolding.value, "held before the host accepted the takeover")
        request.deviceSelected()
        assertTrue(request.holdsDevice)
    }

    @Test
    fun aSessionWithNoDeviceIntentNeverTakesOrClaimsConcurrently() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.wake.hits.emit(VoiceActivationEvent.Activated(VoiceActivationKind.WAKE_WORD))
        h.settle()
        val request = h.lastRequest!!
        val turns = (1..16).map { async(Dispatchers.Default) { request.nextDeviceIntent() } }
        assertTrue(turns.awaitAll().all { it == DeviceIntent.NONE })
    }

    @Test
    fun aTakeoverIsSpentOnItsTurnSoLaterTurnsOnlyClaimAFreeDevice() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        val request = h.lastRequest!!
        assertEquals(DeviceIntent.TAKE_OVER, request.nextDeviceIntent())
        assertEquals(DeviceIntent.CLAIM, request.nextDeviceIntent())
        val wakeStarted = ControllerHarness(this).also { it.configure() }
        wakeStarted.wake.hits.emit(VoiceActivationEvent.Activated(VoiceActivationKind.WAKE_WORD))
        wakeStarted.settle()
        assertEquals(DeviceIntent.NONE, wakeStarted.lastRequest!!.nextDeviceIntent())
    }

    @Test
    fun withoutAnEndpointAPressOpensSetupAndStartsNothing() = runTest {
        val h = ControllerHarness(this)
        h.settle()
        assertEquals(VoicePress.OPEN_SETUP, h.press())
        assertEquals(VoiceModeState.NeedsSetup(VoiceSetupGap.NO_ENDPOINT), h.state)
        assertEquals(0, h.creates)
        assertEquals(0, h.microphone.requests)
    }

    @Test
    fun withoutConsentAPressOpensSetup() = runTest {
        val h = ControllerHarness(this, device = true)
        h.configure(consent = false)
        assertEquals(VoicePress.OPEN_SETUP, h.press())
        assertEquals(VoiceModeState.NeedsSetup(VoiceSetupGap.NO_CONSENT), h.state)
        assertEquals(0, h.creates)
    }

    @Test
    fun completingTheSetupClearsTheSetupPrompt() = runTest {
        val h = ControllerHarness(this)
        h.press()
        h.configure()
        assertEquals(VoiceModeState.Off, h.state)
    }

    @Test
    fun aRefusedMicrophoneSettlesInNeedsPermissionWithNothingOpen() = runTest {
        val h = ControllerHarness(this, microphoneAllowed = false)
        h.configure()
        assertEquals(VoicePress.ASKED_PERMISSION, h.press())
        assertEquals(VoiceModeState.NeedsMicPermission, h.state)
        assertEquals(1, h.microphone.requests)
        assertEquals(0, h.creates)
        assertFalse(h.ear.listening)
    }

    @Test
    fun aGrantedRequestStartsListening() = runTest {
        val h = ControllerHarness(this, microphoneAllowed = false)
        h.microphone.answer = true
        h.configure()
        assertEquals(VoicePress.ASKED_PERMISSION, h.press())
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
    }

    @Test
    fun aTurnWalksThroughHearingWaitingAndSpeaking() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        assertEquals(VoicePress.STARTED, h.press())
        assertEquals(VoiceModeState.Listening, h.state)
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        h.settle()
        assertEquals(VoiceModeState.Hearing, h.state)
        h.ear.say(VoiceText("what time is it"))
        h.settle()
        assertEquals(VoiceModeState.WaitingForReply, h.state)
        h.responder.last.send(VoiceReplyEvent.Text(VoiceText("It is noon. ")))
        h.settle()
        h.mouth.started(SpeechSegmentId(1))
        h.settle()
        assertEquals(VoiceModeState.Speaking, h.state)
        assertEquals(VoicePress.INTERRUPTED, h.press())
        assertTrue("mouth:stop" in h.log.entries, "a press while speaking stops the speaker")
        assertEquals(VoiceModeState.Listening, h.state, "and voice mode listens on")
        assertTrue(h.ear.listening)
        assertEquals(VoicePress.STOPPED, h.press())
        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.ear.listening)
    }

    @Test
    fun halfDuplexSpeechOverTheReplyIsIgnoredAndOnlyAPressInterrupts() = runTest {
        val h = ControllerHarness(this, bargeInByVoice = false)
        h.configure()
        h.press()
        assertEquals(false, h.controller.bargeInByVoice.value)
        h.ear.say(VoiceText("what time is it"))
        h.settle()
        h.responder.last.send(VoiceReplyEvent.Text(VoiceText("It is noon. ")))
        h.settle()
        h.mouth.started(SpeechSegmentId(1))
        h.settle()
        assertEquals(VoiceModeState.Speaking, h.state)
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        h.settle()
        assertEquals(VoiceModeState.Speaking, h.state, "the app's own voice through the speakers interrupts nothing")
        assertEquals(0, h.mouth.stops)
        assertEquals(VoicePress.INTERRUPTED, h.press())
        assertEquals(1, h.mouth.stops)
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
        assertEquals(1, h.ear.opens(), "voice mode never left: the microphone stayed open")
    }

    @Test
    fun theLevelsFollowTheMicrophoneAndThePlaybackAndHalfDuplexMutesTheMicrophoneWhileSpeaking() = runTest {
        val h = ControllerHarness(this, bargeInByVoice = false)
        h.configure()
        h.press()
        assertEquals(0f, h.controller.microphoneLevel.value)
        h.ear.hear(VoiceEarEvent.InputLevel(AudioLevel(0.9f)))
        h.settle()
        testScheduler.advanceTimeBy(LEVEL_SETTLE_MILLIS)
        h.settle()
        assertTrue(h.controller.microphoneLevel.value > 0.9f, "loud speech reads near 1")
        assertEquals(0f, h.controller.playbackLevel.value, "nothing is playing")

        h.ear.say(VoiceText("what time is it"))
        h.settle()
        h.responder.last.send(VoiceReplyEvent.Text(VoiceText("It is noon. ")))
        h.settle()
        h.mouth.started(SpeechSegmentId(1))
        h.settle()
        assertEquals(VoiceModeState.Speaking, h.state)
        testScheduler.advanceTimeBy(VoiceLevelMeter.INTERVAL_MILLIS * 2)
        h.settle()
        assertEquals(0f, h.controller.microphoneLevel.value, "the ignored microphone reads 0 at once, not a decay")

        h.mouth.emit(VoiceMouthEvent.OutputLevel(AudioLevel(0.9f)))
        h.settle()
        testScheduler.advanceTimeBy(LEVEL_SETTLE_MILLIS)
        h.settle()
        assertTrue(h.controller.playbackLevel.value > 0.9f, "the reply's level drives the playback level")

        h.press()
        assertEquals(VoicePress.STOPPED, h.press())
        assertEquals(0f, h.controller.microphoneLevel.value, "voice mode off: both levels are 0")
        assertEquals(0f, h.controller.playbackLevel.value)
    }

    @Test
    fun aSecondPressStopsAndReleasesMicrophoneAndSpeaker() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        assertTrue(h.state.active)
        assertEquals(VoicePress.STOPPED, h.press())
        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.ear.listening)
        assertEquals(1, h.releases)
    }

    @Test
    fun aConversationChangeStopsVoiceModeWithoutStoppingTheNewConversationsRun() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.chat.mutable.value = VoiceChatState(conversation = VoiceConversationKey("c2"))
        h.settle()
        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.ear.listening)
        assertEquals(1, h.releases)
        assertEquals(0, h.chat.stops)
    }

    @Test
    fun aConversationCreatedByTheFirstSendDoesNotStopVoiceMode() = runTest {
        val h = ControllerHarness(this)
        h.chat.mutable.value = VoiceChatState(conversation = null)
        h.configure()
        h.press()
        h.chat.mutable.value = VoiceChatState(conversation = VoiceConversationKey("new"))
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
    }

    @Test
    fun aMicrophoneRefusedByTheOsMapsToNeedsPermission() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.ear.hear(VoiceEarEvent.Failed(VoiceError(VoiceErrorCode.PERMISSION_REQUIRED, VoicePort.EAR)))
        h.settle()
        assertEquals(VoiceModeState.NeedsMicPermission, h.state)
    }

    @Test
    fun aFailureShowsItsCodeAndRetryListensAgain() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.ear.hear(VoiceEarEvent.Failed(VoiceError(VoiceErrorCode.UNREACHABLE, VoicePort.EAR)))
        h.settle()
        assertEquals(VoiceModeState.Error(VoiceErrorCode.UNREACHABLE), h.state)
        h.controller.retry()
        h.settle()
        assertEquals(VoiceModeState.Listening, h.state)
        assertTrue(h.ear.listening)
    }

    @Test
    fun aFailedUtteranceKeepsVoiceModeOnAndRetrySendsItAgain() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.ear.say(VoiceText("what time is it"))
        h.settle()
        h.responder.last.send(VoiceReplyEvent.Failed(VoiceError(VoiceErrorCode.NOT_DELIVERED, VoicePort.RESPONDER)))
        h.settle()
        assertEquals(VoiceModeState.TurnFailed(VoiceErrorCode.NOT_DELIVERED, retryable = true), h.state)
        assertTrue(h.state.active)
        assertTrue(h.ear.listening)
        assertEquals(0, h.releases)
        h.controller.retry()
        h.settle()
        assertEquals(2, h.responder.replies.size)
        assertEquals("what time is it", h.responder.last.utterance.text.value)
        assertEquals(VoiceModeState.WaitingForReply, h.state)
    }

    @Test
    fun anUnattributedReplyIsShownWithoutARetryAndANewUtteranceClearsIt() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.ear.say(VoiceText("what time is it"))
        h.settle()
        h.responder.last.send(VoiceReplyEvent.Failed(VoiceError(VoiceErrorCode.UNATTRIBUTED, VoicePort.RESPONDER)))
        h.settle()
        assertEquals(VoiceModeState.TurnFailed(VoiceErrorCode.UNATTRIBUTED, retryable = false), h.state)
        h.ear.say(VoiceText("hello?"))
        h.settle()
        assertEquals(VoiceModeState.WaitingForReply, h.state)
    }

    @Test
    fun shutdownReleasesEverythingAndIgnoresLaterPresses() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.controller.shutdown()
        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.ear.listening)
        assertEquals(1, h.releases)
        assertEquals(VoicePress.IGNORED, h.press())
        assertEquals(1, h.creates)
    }

    @Test
    fun noSessionToSendThroughAsksForAConversation() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        val controller = VoiceModeController(
            sessions = VoiceChatSessions { null },
            store = h.store,
            engines = VoiceEngineFactory { error("not built") },
            microphone = MicrophoneAccess.Granted,
            runtime = VoiceLoopRuntime(backgroundScope, StandardTestDispatcher(testScheduler)),
        )
        controller.press()
        runCurrent()
        assertEquals(VoiceModeState.NeedsConversation, controller.state.value)
    }

    @Test
    fun theWordsInProgressAreSessionStateUntilTheTurnEnds() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        h.ear.hear(VoiceEarEvent.PartialTranscript(VoiceText("what time")))
        h.settle()
        assertEquals(VoiceText("what time"), h.controller.partialTranscript.value)

        h.ear.say(VoiceText("what time is it"))
        h.settle()
        assertEquals(null, h.controller.partialTranscript.value)
    }

    @Test
    fun stoppingClearsTheWordsInProgress() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.ear.hear(VoiceEarEvent.PartialTranscript(VoiceText("what")))
        h.settle()
        h.controller.stop()
        h.settle()

        assertEquals(null, h.controller.partialTranscript.value)
    }

    @Test
    fun aClearGoodbyeEndsVoiceModeOnlyAfterTheFarewellHasPlayed() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.converse("That's all, bye Meri")
        assertEquals(VoiceModeState.Speaking, h.state)
        advanceTimeBy(GRACE * 3)
        runCurrent()
        assertEquals(VoiceModeState.Speaking, h.state, "never while the farewell is still playing")
        h.finishSpeaking()
        assertEquals(VoiceModeState.Listening, h.state)
        advanceTimeBy(GRACE - 1.seconds)
        runCurrent()
        assertEquals(VoiceModeState.Listening, h.state, "the grace has not elapsed")
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(VoiceModeState.Off, h.state)
        assertFalse(h.ear.listening)
        assertEquals(1, h.releases)
        assertEquals(1, h.responder.replies.size, "exactly one farewell was asked for")
        assertEquals(listOf("Bye for now."), h.mouth.spokenTexts)
    }

    @Test
    fun speakingAgainDuringTheGraceCancelsTheHangUp() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.converse("goodbye")
        h.finishSpeaking()
        advanceTimeBy(GRACE - 1.seconds)
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        runCurrent()
        advanceTimeBy(GRACE * 3)
        runCurrent()
        assertTrue(h.state.active, "the person came back, so the call goes on")
        assertEquals(0, h.releases, "nothing was released")
    }

    @Test
    fun aPartialGoodbyeInTheGraceAlsoCancelsIt() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.converse("bye")
        h.finishSpeaking()
        advanceTimeBy(GRACE - 1.seconds)
        h.ear.hear(VoiceEarEvent.PartialTranscript(VoiceText("actually")))
        runCurrent()
        advanceTimeBy(GRACE * 3)
        runCurrent()
        assertTrue(h.state.active)
    }

    @Test
    fun aTurnAfterTheGoodbyeThatIsNotOneKeepsTheCallGoing() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.converse("bye")
        h.finishSpeaking()
        advanceTimeBy(GRACE - 1.seconds)
        h.converse("wait, what time is it", "It is noon. ")
        h.finishSpeaking()
        advanceTimeBy(GRACE * 3)
        runCurrent()
        assertTrue(h.state.active)
    }

    @Test
    fun thanksAQuotedGoodbyeAndAGoodbyeFollowedByMoreNeverEndTheCall() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        for (said in listOf("thanks", "she said goodbye to me", "bye, and what is on my calendar")) {
            h.converse(said, "Okay. ")
            h.finishSpeaking()
            advanceTimeBy(GRACE * 3)
            runCurrent()
            assertTrue(h.state.active, "must not end on: $said")
        }
    }

    @Test
    fun aGoodbyeStillBeingTranscribedAsAPartialNeverEndsTheCall() = runTest {
        val h = ControllerHarness(this)
        h.configure()
        h.press()
        h.ear.hear(VoiceEarEvent.SpeechStarted)
        h.ear.hear(VoiceEarEvent.PartialTranscript(VoiceText("goodbye")))
        runCurrent()
        advanceTimeBy(GRACE * 3)
        runCurrent()
        assertTrue(h.state.active)
        assertEquals(0, h.responder.replies.size)
    }
}
