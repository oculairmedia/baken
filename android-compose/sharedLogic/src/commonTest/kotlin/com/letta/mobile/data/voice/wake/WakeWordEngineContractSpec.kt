package com.letta.mobile.data.voice.wake

import com.letta.mobile.data.voice.WakePhrase
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.wake.assets.ReadyWakeWordAssets
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll

/**
 * What an engine adapter supplies so the laws can drive it: the engine, the verified assets it opens
 * on, phrases it accepts (at least `maxPhrases + 1`, distinct, so the over-capacity law has one to
 * spare) and one it must reject.
 */
internal class WakeWordEngineUnderTest(
    /** A fresh engine. */
    val engine: WakeWordEngine,
    /** Verified assets the engine opens on. */
    val assets: ReadyWakeWordAssets = ReadyWakeWordAssets(),
    /** Phrases the engine accepts, at least `descriptor.maxPhrases + 1`. */
    val acceptable: List<WakePhrase>,
    /** A phrase the engine must reject. */
    val unusable: WakePhrase,
)

/** An open session with the engine that produced it, the unit each law runs against. */
internal class OpenWakeWordSession(
    /** The engine under test. */
    val under: WakeWordEngineUnderTest,
    /** Its freshly opened session. */
    val session: WakeWordSession,
) {
    /** The engine's descriptor. */
    val descriptor: WakeWordEngineDescriptor get() = under.engine.descriptor

    /** A silent frame of the engine's exact format at [index]. */
    fun frame(index: Int): AudioFrame = AudioFrame(
        ShortArray(descriptor.format.samplesPerFrame),
        SamplePosition(index.toLong() * descriptor.format.frameSamples),
    )
}

/** The subject of [WakeWordEngineContractSpec]: an engine adapter under test. */
internal fun wakeWordEngineSubject(name: String, build: () -> WakeWordEngineUnderTest): ContractSubject<OpenWakeWordSession> =
    ContractSubject(
        name = name,
        create = {
            val under = build()
            val opened = under.engine.open(under.assets).shouldBeInstanceOf<WakeWordSessionResult.Opened>()
            OpenWakeWordSession(under, opened.session)
        },
        dispose = { it.session.close() },
    )

/**
 * The laws every [WakeWordEngine] and [WakeWordSession] satisfies, as a reusable Kotest spec. A new
 * engine adapter inherits all of them with one subclass (see [ContractSpec] for the recipe); the fake
 * is the first subject, in [FakeWakeWordEngineContractSpec].
 *
 * This complements the `kotlin.test` [WakeWordEngineContract], which scripts utterances to check that
 * hits follow phrase changes; these laws need only silence, so they hold for any engine.
 */
internal abstract class WakeWordEngineContractSpec(
    subject: ContractSubject<OpenWakeWordSession>,
) : ContractSpec<OpenWakeWordSession>(subject, { wakeWordEngineLaws() })

private fun ContractScope<OpenWakeWordSession>.wakeWordEngineLaws() {
    descriptorLaws()
    phraseLaws()
    processLaws()
    lifecycleLaws()
}

private fun ContractScope<OpenWakeWordSession>.descriptorLaws() {
    law("descriptor describes a usable engine") {
        descriptor.id.value.shouldNotBeBlank()
        descriptor.phraseKinds.shouldNotBeEmpty()
        descriptor.languages.shouldNotBeEmpty()
        descriptor.maxPhrases shouldBeGreaterThan 0
        descriptor.format.samplesPerFrame shouldBeGreaterThan 0
        descriptor.format.sampleRateHz shouldBeGreaterThan 0
        descriptor.requiredAssets.map { it.id }.distinct().size shouldBe descriptor.requiredAssets.size
    }
    law("descriptor is stable and shared by the engine and its sessions") {
        under.engine.descriptor shouldBe descriptor
        under.acceptable.size shouldBeGreaterThan descriptor.maxPhrases
    }
    law("calibration support in the descriptor matches the session's type") {
        (session is CalibratingWakeWordSession) shouldBe descriptor.supportsCalibration
    }
    law("assets that cover the requirements are what the engine opens on") {
        under.assets.covers(descriptor.requiredAssets) shouldBe true
    }
}

private fun ContractScope<OpenWakeWordSession>.phraseLaws() {
    law("setPhrases answers once per phrase, in order") {
        val phrases = under.acceptable.take(descriptor.maxPhrases)
        session.setPhrases(phrases).map { it.phrase }.shouldContainExactly(phrases)
        session.setPhrases(emptyList()).shouldContainExactly(emptyList())
    }
    law("phrases within capacity are accepted") {
        val phrases = under.acceptable.take(descriptor.maxPhrases)
        session.setPhrases(phrases).forEach { it.shouldBeInstanceOf<PhraseOutcome.Accepted>() }
    }
    law("a phrase beyond capacity is rejected as too many and the rest still count") {
        val phrases = under.acceptable.take(descriptor.maxPhrases + 1)
        val outcomes = session.setPhrases(phrases)
        outcomes.take(descriptor.maxPhrases).forEach { it.shouldBeInstanceOf<PhraseOutcome.Accepted>() }
        outcomes.last().shouldBeInstanceOf<PhraseOutcome.Rejected>().reason shouldBe PhraseRejection.TOO_MANY
    }
    law("an unusable phrase is rejected without poisoning the others") {
        val good = under.acceptable.first()
        val outcomes = session.setPhrases(listOf(good, under.unusable))
        outcomes.map { it.phrase }.shouldContainExactly(listOf(good, under.unusable))
        outcomes[0].shouldBeInstanceOf<PhraseOutcome.Accepted>()
        outcomes[1].shouldBeInstanceOf<PhraseOutcome.Rejected>()
    }
    law("setPhrases can be repeated on one session") {
        val phrases = under.acceptable.take(descriptor.maxPhrases)
        repeat(3) { session.setPhrases(phrases).size shouldBe phrases.size }
    }
}

private fun ContractScope<OpenWakeWordSession>.processLaws() {
    law("process returns null before any phrases are set") {
        checkAll(PROPERTY_ITERATIONS, Arb.int(0..FRAME_INDEX_MAX)) { index ->
            session.process(frame(index)).shouldBeNull()
        }
    }
    law("process returns null after phrases are cleared") {
        session.setPhrases(under.acceptable.take(1))
        session.setPhrases(emptyList())
        checkAll(PROPERTY_ITERATIONS, Arb.int(0..FRAME_INDEX_MAX)) { index ->
            session.process(frame(index)).shouldBeNull()
        }
    }
    law("a frame of the wrong size is refused") {
        session.setPhrases(under.acceptable.take(1))
        val wrong = AudioFrame(ShortArray(descriptor.format.samplesPerFrame + 1), SamplePosition(0))
        session.process(wrong).shouldBeNull()
    }
    law("reset is safe before and after phrases are set") {
        session.reset()
        session.setPhrases(under.acceptable.take(1))
        session.reset()
        session.process(frame(0)).shouldBeNull()
    }
}

private fun ContractScope<OpenWakeWordSession>.lifecycleLaws() {
    law("close is idempotent") {
        session.close()
        session.close()
    }
    law("process after close returns null") {
        session.setPhrases(under.acceptable.take(1))
        session.close()
        session.process(frame(0)).shouldBeNull()
    }
    law("an engine opens more than one session") {
        val second = under.engine.open(under.assets).shouldBeInstanceOf<WakeWordSessionResult.Opened>().session
        second.close()
        session.process(frame(0)).shouldBeNull()
    }
}

private const val PROPERTY_ITERATIONS = 50
private const val FRAME_INDEX_MAX = 10_000

/** The Kotest contract run against the fake engine: the first subject of [WakeWordEngineContractSpec]. */
internal class FakeWakeWordEngineContractSpec : WakeWordEngineContractSpec(
    wakeWordEngineSubject("FakeWakeWordEngine") {
        WakeWordEngineUnderTest(
            engine = FakeWakeWordEngine(),
            acceptable = listOf(WakePhrase("hey letta"), WakePhrase("okay computer"), WakePhrase("hello there")),
            unusable = WakePhrase("xq zv kt"),
        )
    },
)
