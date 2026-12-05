package com.letta.mobile.data.voice.pipeline

import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.engine.VoiceEar
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.local.FakeLocalRecognizer
import com.letta.mobile.data.voice.local.LocalEarConfig
import com.letta.mobile.data.voice.local.LocalRecognitionEvent
import com.letta.mobile.data.voice.local.LocalVoiceEar
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay

/**
 * An ear under test, with the means to make it hear something and to read what it reports. [say] makes
 * the person speak [words] and finish a turn; the ear is collected in a scope the harness owns.
 */
internal interface TriageEarHarness {
    /** The ear. */
    val ear: VoiceEar

    /** What it has reported so far, in order. */
    val events: List<VoiceEarEvent>

    /** The host the ear's triage goes to, to script its answers and read what it was sent. */
    val host: HostSimulator

    /** Starts collecting the ear (opens its microphone). */
    fun start()

    /** The person says [words] and the turn ends. */
    suspend fun say(words: String)

    /** Waits until [predicate] holds over the events (bounded). */
    suspend fun until(predicate: (List<VoiceEarEvent>) -> Boolean)

    /** Stops collecting. */
    suspend fun stop()
}

/**
 * The real pipeline ear: [ServerTriageEar] over a [LocalVoiceEar] on a fake recogniser, with a
 * [HostSimulator] as the host. Each turn the person speaks is a recognition the fake finishes.
 */
internal class ServerTriageEarHarness : TriageEarHarness {
    override val host = HostSimulator()
    private val recognizer = FakeLocalRecognizer()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val seen = SeenEvents<VoiceEarEvent>()
    private val turns = HostTurns(host, scope)
    private var job: Job? = null
    private var heard = 0
    override val ear: VoiceEar = ServerTriageEar(
        LocalVoiceEar(recognizer, null, LocalEarConfig(pauseDuringOutput = false)),
        turns,
        TriageContext.Primary,
        TurnIds { VoiceTurnRef("voice-${++heard}") },
    )
    override val events: List<VoiceEarEvent> get() = seen.snapshot()

    override fun start() {
        job = scope.launch { ear.listen().collect { seen.add(it) } }
    }

    override suspend fun say(words: String) {
        withTimeout(WAIT_MS) { while (recognizer.recognitions.isEmpty()) delay(POLL_MS) }
        val before = recognizer.recognitions.size
        recognizer.current.send(LocalRecognitionEvent.Ready)
        until { it.any { event -> event == VoiceEarEvent.ListeningStarted } }
        recognizer.current.send(
            LocalRecognitionEvent.Partial(VoiceText(words)),
            LocalRecognitionEvent.EndOfSpeech,
            LocalRecognitionEvent.Final(VoiceText(words)),
        )
        withTimeout(WAIT_MS) { while (recognizer.recognitions.size == before) delay(POLL_MS) }
    }

    override suspend fun until(predicate: (List<VoiceEarEvent>) -> Boolean) {
        withTimeout(WAIT_MS) { while (!predicate(events)) delay(POLL_MS) }
    }

    override suspend fun stop() {
        job?.cancelAndJoin()
        scope.coroutineContext[Job]?.cancel()
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val POLL_MS = 5L
    }
}

internal fun triageEarSubject(name: String, build: () -> TriageEarHarness): ContractSubject<TriageEarHarness> =
    ContractSubject(name, { build().also { it.start() } }, { it.stop() })

/**
 * The laws of the hands-free pipeline's ear: whatever it listens with, a turn's words go to the host
 * as TEXT, the host's typed triage decides the utterance (respond, quick action, escalate, ignore),
 * the ear keeps reporting while a turn waits on the host, and a host that cannot decide never ends the ear.
 */
internal abstract class TriageEarContractSpec(
    subject: ContractSubject<TriageEarHarness>,
) : ContractSpec<TriageEarHarness>(subject, { triageEarLaws() })

private val List<VoiceEarEvent>.utterances: List<VoiceUtterance> get() = filterIsInstance<VoiceEarEvent.EndOfTurn>().map { it.utterance }

private fun ContractScope<TriageEarHarness>.triageEarLaws() {
    law("a turn's words reach the host as text, once, with no audio") {
        say("what is the weather")
        until { it.utterances.isNotEmpty() }
        host.requests.size shouldBe 1
        host.requests.single().text shouldBe VoiceText("what is the weather")
        host.requests.single().audio.shouldBeNull()
    }
    law("an answered turn is a plain respond carrying the host turn") {
        host.script = { HostScript.Answer(sentences = listOf(SaidSentence("It is sunny."))) }
        say("what is the weather")
        until { it.utterances.isNotEmpty() }
        val utterance = events.utterances.single()
        utterance.decision shouldBe VoiceDecision.Respond
        utterance.text shouldBe VoiceText("what is the weather")
        utterance.turn.shouldNotBeNull()
        utterance.turn shouldBe host.requests.single().turn
    }
    law("a quick action is an act decision with the typed action") {
        host.script = { HostScript.Quick(quickTimer, "Five minutes.") }
        say("set a timer for five minutes")
        until { it.utterances.isNotEmpty() }
        events.utterances.single().decision shouldBe VoiceDecision.Act(quickTimer)
    }
    law("an escalation is an escalate-to-call decision with the host's acknowledgement as the immediate reply") {
        host.script = { HostScript.Escalate("Let me call you.", seedAudio = true) }
        say("let's talk about my week")
        until { it.utterances.isNotEmpty() }
        val utterance = events.utterances.single()
        utterance.decision shouldBe VoiceDecision.EscalateToCall(wantsSeedAudio = true)
        utterance.immediateReply shouldBe VoiceText("Let me call you.")
        utterance.isEmpty shouldBe false
    }
    law("an ignored turn is an empty utterance, so the loop listens on and nothing is said") {
        host.script = { HostScript.Ignore }
        say("mm hmm")
        until { it.utterances.isNotEmpty() }
        events.utterances.single().isEmpty shouldBe true
    }
    remainingTriageEarLaws()
}

private fun ContractScope<TriageEarHarness>.remainingTriageEarLaws() {
    law("a host that cannot decide leaves a plain utterance without a host turn, and the ear goes on") {
        host.script = { HostScript.Fail(VoiceErrorCode.UNREACHABLE) }
        say("hello there")
        until { it.utterances.isNotEmpty() }
        val utterance = events.utterances.single()
        utterance.turn.shouldBeNull()
        utterance.decision shouldBe VoiceDecision.Respond
        utterance.text shouldBe VoiceText("hello there")
        events.filterIsInstance<VoiceEarEvent.Failed>().shouldBeEmpty()
    }
    law("turns reach the loop in the order they ended") {
        say("first")
        until { it.utterances.size == 1 }
        say("second")
        until { it.utterances.size == 2 }
        events.utterances.map { it.text.value } shouldContainExactly listOf("first", "second")
    }
    law("each turn has its own host turn id") {
        say("first")
        until { it.utterances.size == 1 }
        say("second")
        until { it.utterances.size == 2 }
        events.utterances.map { it.turn }.toSet().size shouldBe 2
    }
    law("the ear reports its microphone before any turn, and never an early offer") {
        say("hello")
        until { it.utterances.isNotEmpty() }
        events shouldContain VoiceEarEvent.ListeningStarted
        events.filterIsInstance<VoiceEarEvent.TentativeEndOfTurn>().shouldBeEmpty()
    }
    law("end of turn is the last event of its turn, after the speech events") {
        say("hello")
        until { it.utterances.isNotEmpty() }
        val end = events.indexOfFirst { it is VoiceEarEvent.EndOfTurn }
        events.take(end).none { it is VoiceEarEvent.EndOfTurn } shouldBe true
        events.drop(end + 1).filterIsInstance<VoiceEarEvent.SpeechStarted>().shouldBeEmpty()
        events[end].shouldBeInstanceOf<VoiceEarEvent.EndOfTurn>()
    }
}

/** The pipeline ear over a fake recogniser and a fake host. */
internal class ServerTriageEarContractTest : TriageEarContractSpec(triageEarSubject("ServerTriageEar") { ServerTriageEarHarness() })
