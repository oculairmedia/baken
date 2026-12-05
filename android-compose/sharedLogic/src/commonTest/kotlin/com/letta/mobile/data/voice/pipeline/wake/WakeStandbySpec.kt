package com.letta.mobile.data.voice.pipeline.wake

import com.letta.mobile.data.voice.pipeline.SeenEvents
import com.letta.mobile.data.voice.WakeLanguage
import com.letta.mobile.data.voice.WakeModelId
import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.WakeSensitivity
import com.letta.mobile.data.voice.WakeWordEngineId
import com.letta.mobile.data.voice.activation.VoiceActivationEvent
import com.letta.mobile.data.voice.activation.VoiceActivationKind
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.host.client.turn.WakeModelRef
import com.letta.mobile.data.voice.session.choice.WakeWordKit
import com.letta.mobile.data.voice.wake.DetectionConfidence
import com.letta.mobile.data.voice.wake.PhraseOutcome
import com.letta.mobile.data.voice.wake.WakePhraseKind
import com.letta.mobile.data.voice.wake.WakeWordBinding
import com.letta.mobile.data.voice.wake.WakeWordEngine
import com.letta.mobile.data.voice.wake.WakeWordEngineDescriptor
import com.letta.mobile.data.voice.wake.WakeWordEngines
import com.letta.mobile.data.voice.wake.WakeWordHit
import com.letta.mobile.data.voice.wake.WakeWordSession
import com.letta.mobile.data.voice.wake.WakeWordSessionResult
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import com.letta.mobile.data.voice.wake.assets.WakeWordAsset
import com.letta.mobile.data.voice.wake.assets.WakeWordAssetState
import com.letta.mobile.data.voice.wake.assets.WakeWordAssets
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private val FORMAT = AudioFrameFormat(sampleRateHz = 16_000, channels = 1, frameSamples = 160)

/** A microphone fed by the test, counting opens. */
private class FedMicrophone : AudioFrameSource {
    override val format: AudioFrameFormat = FORMAT

    // overflow: test-only; consumed by the one capture.
    private val feed = Channel<AudioFrame>(Channel.UNLIMITED)
    var open = false
        private set
    var opens = 0
        private set

    override fun frames(): Flow<AudioFrame> = flow {
        opens++
        open = true
        try {
            for (frame in feed) emit(frame)
        } finally {
            open = false
        }
    }

    fun push(index: Int) {
        feed.trySend(
            AudioFrame(ShortArray(FORMAT.samplesPerFrame) { (index + 1).toShort() }, SamplePosition(index.toLong() * FORMAT.frameSamples)),
        )
    }
}

/** An engine that hears the phrase at frame [at]. */
private class HearsAt(private val at: Long, private val model: WakeModelId) : WakeWordEngine {
    override val descriptor = WakeWordEngineDescriptor(
        id = WakeWordEngineId("test"),
        phraseKinds = setOf(WakePhraseKind.FIXED_SET),
        languages = setOf(WakeLanguage.English),
        maxPhrases = 2,
        format = FORMAT,
    )

    override suspend fun open(assets: ReadyWakeWordAssets): WakeWordSessionResult = WakeWordSessionResult.Opened(
        object : WakeWordSession {
            private var armed: List<WakePhrase> = emptyList()

            override suspend fun setPhrases(phrases: List<WakePhrase>): List<PhraseOutcome> {
                armed = phrases
                return phrases.map { PhraseOutcome.Accepted(it) }
            }

            override fun process(frame: AudioFrame): WakeWordHit? {
                if (frame.start.value / FORMAT.frameSamples != at) return null
                val phrase = armed.firstOrNull { it.modelId == model } ?: return null
                return WakeWordHit(phrase, DetectionConfidence(0.9f), SamplePosition(frame.start.value + FORMAT.frameSamples))
            }

            override fun reset() = Unit

            override fun close() = Unit
        },
    )
}

private object NoAssets : WakeWordAssets {
    override val state: StateFlow<WakeWordAssetState> = MutableStateFlow(WakeWordAssetState.Missing)

    override suspend fun ensure(required: List<WakeWordAsset>): WakeWordAssetState = state.value

    override suspend fun remove() = Unit
}

private suspend fun waitFor(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(2) }

/**
 * Standby listening and the handoff to a session: a wake hit activates the loop and names its model; the
 * listener lets go when a session claims the microphone and listens again when it returns it, and the
 * ear is given the audio from the hit's position on.
 */
class WakeStandbySpec : FunSpec({
    val phrase = WakePhrase("hey letta", sensitivity = WakeSensitivity(0.5f), modelId = WakeModelId("wake_a"))
    fun kit() = WakeWordKit(
        WakeWordEngines().apply { register(WakeWordBinding(HearsAt(at = 2, model = WakeModelId("wake_a")), NoAssets)) },
        FORMAT, listOf(phrase),
    )

    suspend fun activations(standby: WakeStandby, scope: CoroutineScope, into: SeenEvents<VoiceActivationEvent>): Job =
        scope.launch { standby.activations.collect { into.add(it) } }

    test("a hit activates the loop as a wake word and names the model, until the session returns to rest") {
        val mic = FedMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val standby = WakeStandby(kit(), SharedMicrophone(mic, scope))
        val seen = SeenEvents<VoiceActivationEvent>()
        val job = activations(standby, scope, seen)
        standby.listening(true)
        waitFor { mic.open }
        (0..3).forEach { mic.push(it) }
        waitFor { seen.snapshot().any { it is VoiceActivationEvent.Activated } }
        seen.snapshot().filterIsInstance<VoiceActivationEvent.Activated>().single().kind shouldBe VoiceActivationKind.WAKE_WORD
        standby.wakeModel() shouldBe WakeModelRef("wake_a")
        standby.release()
        standby.reclaim()
        standby.wakeModel().shouldBeNull()
        job.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    test("nothing is listened to until the person opts in, and switching it off releases the microphone") {
        val mic = FedMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val standby = WakeStandby(kit(), SharedMicrophone(mic, scope))
        val job = activations(standby, scope, SeenEvents())
        delay(50)
        mic.opens shouldBe 0
        standby.listening(true)
        waitFor { mic.open }
        standby.listening(false)
        waitFor { !mic.open }
        job.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    test("claiming the microphone stops the listener, and returning it makes it listen again") {
        val mic = FedMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val standby = WakeStandby(kit(), SharedMicrophone(mic, scope))
        standby.earShares(false)
        val job = activations(standby, scope, SeenEvents())
        standby.listening(true)
        waitFor { mic.open }
        standby.release()
        waitFor { !mic.open }
        standby.reclaim()
        waitFor { mic.open }
        mic.opens shouldBe 2
        job.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    test("a sharing ear keeps the device open through the handoff, and it closes when the session is over") {
        val mic = FedMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val standby = WakeStandby(kit(), SharedMicrophone(mic, scope))
        standby.earShares(true)
        val job = activations(standby, scope, SeenEvents())
        standby.listening(true)
        waitFor { mic.open }
        standby.release()
        delay(50)
        mic.open shouldBe true
        mic.opens shouldBe 1
        standby.listening(false)
        standby.reclaim()
        waitFor { !mic.open }
        job.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    test("the ear's view starts at the hit, and reading it consumes the hit") {
        val mic = FedMicrophone()
        val scope = CoroutineScope(Dispatchers.Default)
        val standby = WakeStandby(kit(), SharedMicrophone(mic, scope))
        standby.earShares(true)
        val seen = SeenEvents<VoiceActivationEvent>()
        val job = activations(standby, scope, seen)
        standby.listening(true)
        waitFor { mic.open }
        (0..4).forEach { mic.push(it) }
        waitFor { seen.snapshot().any { it is VoiceActivationEvent.Activated } }
        standby.release()
        val first = SeenEvents<AudioFrame>()
        val ear = scope.launch { standby.earSource().frames().collect { first.add(it) } }
        waitFor { first.snapshot().isNotEmpty() }
        // The hit ended after frame 2 (its position is the end of frame 2): the ear opens on frame 3, the first after the phrase.
        first.snapshot().first().samples[0].toInt() shouldBe 4
        first.snapshot().first().start.value shouldBe 0L
        ear.cancel()
        job.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    test("a degraded listener reports it and the loop carries on") {
        val scope = CoroutineScope(Dispatchers.Default)
        val none = WakeWordKit(WakeWordEngines(), FORMAT, listOf(phrase))
        val standby = WakeStandby(none, SharedMicrophone(FedMicrophone(), scope))
        val seen = SeenEvents<VoiceActivationEvent>()
        val job = activations(standby, scope, seen)
        standby.listening(true)
        waitFor { seen.snapshot().any { it is VoiceActivationEvent.Degraded } }
        seen.snapshot().filterIsInstance<VoiceActivationEvent.Degraded>().first().kind shouldBe VoiceActivationKind.WAKE_WORD
        seen.snapshot().filterIsInstance<VoiceActivationEvent.Activated>().isEmpty() shouldBe true
        standby.wakeModel().shouldBeNull()
        job.cancel()
        scope.coroutineContext[Job]?.cancel()
    }
})
