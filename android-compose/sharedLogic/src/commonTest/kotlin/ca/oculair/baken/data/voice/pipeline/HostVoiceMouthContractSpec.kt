package ca.oculair.baken.data.voice.pipeline

import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.VoiceTurnRef
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import ca.oculair.baken.data.voice.engine.VoiceMouth
import ca.oculair.baken.data.voice.engine.VoiceMouthEvent
import ca.oculair.baken.data.voice.host.client.turn.HostTurnRequest
import ca.oculair.baken.testing.contract.ContractScope
import ca.oculair.baken.testing.contract.ContractSpec
import ca.oculair.baken.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * A mouth under test: [speakAll] hands it the sentences of a host turn (one segment each, ids from 1)
 * and [events] is what it reported. The audio it plays goes through the harness's speaker.
 */
internal interface MouthHarness {
    /** The mouth. */
    val mouth: VoiceMouth

    /** What the mouth reported so far, in order. */
    val events: List<VoiceMouthEvent>

    /** The samples each stream the speaker played held, in order. */
    val played: List<Int>

    /** The turn of the host answers that the mouth should find audio for; its sentences are [sentences]. */
    suspend fun host(sentences: List<SaidSentence>)

    /** Queues one segment per sentence of the host turn, flushing after them. */
    fun speakAll(sentences: List<String>)

    /** Queues a segment of no host turn. */
    fun speakStray(words: String)

    /** Waits until [predicate] holds over the events (bounded). */
    suspend fun until(predicate: (List<VoiceMouthEvent>) -> Boolean)

    /** Releases the harness. */
    fun close()
}

/** The real mouth: [VoiceHostMouth] over a [HostTurns] whose host streams the scripted sentences and audio. */
internal class VoiceHostMouthHarness(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    collectorDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
) : MouthHarness {
    private val simulator = HostSimulator()
    private val scope = CoroutineScope(dispatcher)
    private val turns = HostTurns(simulator, scope)
    private val speaker = RecordingSpeaker()
    private val seen = SeenEvents<VoiceMouthEvent>()
    private val turn = VoiceTurnRef("voice-m1")
    private val collecting: Job
    override val mouth: VoiceMouth = VoiceHostMouth(turns, speaker, scope)
    override val events: List<VoiceMouthEvent> get() = seen.snapshot()
    override val played: List<Int> get() = speaker.streams.toList()

    init {
        collecting = scope.launch(collectorDispatcher, start = CoroutineStart.UNDISPATCHED) {
            mouth.events.collect { seen.add(it) }
        }
    }

    override suspend fun host(sentences: List<SaidSentence>) {
        simulator.script = { HostScript.Answer(sentences = sentences) }
        turns.open(HostTurnRequest(turn, VoiceText("hi")))
        // The loop speaks a sentence only after the host said it; here every sentence is said before the mouth is asked.
        withTimeout(WAIT_MS) { while (simulator.open > 0) delay(POLL_MS) }
    }

    private var next = 1L

    override fun speakAll(sentences: List<String>) {
        sentences.forEach { mouth.speak(SpeechSegment(SpeechSegmentId(next++), VoiceText(it), turn = turn)) }
        mouth.flush()
    }

    override fun speakStray(words: String) {
        mouth.speak(SpeechSegment(SpeechSegmentId(next++), VoiceText(words)))
    }

    override suspend fun until(predicate: (List<VoiceMouthEvent>) -> Boolean) {
        withTimeout(WAIT_MS) { while (!predicate(events)) delay(POLL_MS) }
    }

    override fun close() {
        collecting.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val POLL_MS = 5L
    }
}

private const val SETTLE_MS = 50L

internal fun mouthSubject(name: String, build: () -> MouthHarness): ContractSubject<MouthHarness> =
    ContractSubject(name, { build() }, { it.mouth.stop(); it.close() })

/**
 * The laws of the voice-host mouth: every segment it plays reports started then finished, in the order
 * given; the audio it plays is the audio the host sent for exactly that sentence; a segment that has no
 * audio (no host turn) fails for that segment alone, naming it; and a stop returns with nothing playing.
 */
internal abstract class HostVoiceMouthContractSpec(
    subject: ContractSubject<MouthHarness>,
) : ContractSpec<MouthHarness>(subject, { hostMouthLaws() })

private val List<VoiceMouthEvent>.started get() = filterIsInstance<VoiceMouthEvent.Started>().map { it.id.value }
private val List<VoiceMouthEvent>.finished get() = filterIsInstance<VoiceMouthEvent.Finished>().map { it.id.value }

private fun ContractScope<MouthHarness>.hostMouthLaws() {
    law("every segment started then finished, in the order given") {
        host(listOf(SaidSentence("One.", 100), SaidSentence("Two.", 200), SaidSentence("Three.", 300)))
        speakAll(listOf("One.", "Two.", "Three."))
        until { it.finished.size == 3 }
        events.started shouldContainExactly listOf(1L, 2L, 3L)
        events.finished shouldContainExactly listOf(1L, 2L, 3L)
    }
    law("the audio played for a sentence is what the host sent for that sentence") {
        host(listOf(SaidSentence("Short.", 120), SaidSentence("A longer one.", 360)))
        speakAll(listOf("Short.", "A longer one."))
        until { it.finished.size == 2 }
        played shouldContainExactly listOf(120, 360)
    }
    law("a segment finishes only after its audio was played out") {
        host(listOf(SaidSentence("Only.", 240)))
        speakAll(listOf("Only."))
        until { it.finished.isNotEmpty() }
        played shouldContainExactly listOf(240)
    }
    law("a segment of no host turn fails for itself, with a synthesis failure, and plays nothing") {
        speakStray("Nobody sent audio for this.")
        until { it.any { event -> event is VoiceMouthEvent.Failed } }
        val failure = events.filterIsInstance<VoiceMouthEvent.Failed>().single()
        failure.error.code shouldBe VoiceErrorCode.SYNTHESIS_FAILED
        failure.id.value shouldBe 1L
        played.shouldBeEmpty()
        events.finished.shouldBeEmpty()
    }
    law("a stop returns, reports no failure, and nothing more is reported after it") {
        host(listOf(SaidSentence("One.", 100), SaidSentence("Two.", 100)))
        speakAll(listOf("One.", "Two."))
        mouth.stop()
        val reported = events.size
        delay(SETTLE_MS)
        events.filterIsInstance<VoiceMouthEvent.Failed>().shouldBeEmpty()
        events.size shouldBe reported
    }
    law("a mouth whose stop was called can speak again") {
        mouth.stop()
        host(listOf(SaidSentence("Again.", 50)))
        speakAll(listOf("Again."))
        until { it.finished.isNotEmpty() }
        events.started.size shouldBe 1
        events.firstOrNull { it is VoiceMouthEvent.Started }.shouldBeInstanceOf<VoiceMouthEvent.Started>()
    }
}

/** The voice-host mouth over a fake host. */
internal class VoiceHostMouthContractTest : HostVoiceMouthContractSpec(mouthSubject("VoiceHostMouth") { VoiceHostMouthHarness() })
