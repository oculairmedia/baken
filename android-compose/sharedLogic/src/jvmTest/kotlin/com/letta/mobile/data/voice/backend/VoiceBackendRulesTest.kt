package com.letta.mobile.data.voice.backend

import com.letta.mobile.data.voice.backend.manifest.AudioCodec
import com.letta.mobile.data.voice.backend.manifest.BargeInMode
import com.letta.mobile.data.voice.backend.manifest.ManifestMode
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.manifest.SpeechBoundaries
import com.letta.mobile.data.voice.backend.manifest.TurnTaking
import com.letta.mobile.data.voice.backend.manifest.Pipeline
import com.letta.mobile.data.voice.backend.manifest.UserAsr
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.OpeningKind
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The rules of the voice backend plugin contract that a fixture can prove: the context budget (host assembles to the manifest,
 * a plugin refuses what does not fit), the persona and identity rules, the manifest of each reference plugin, and tolerance of
 * everything a v1 reader does not know.
 */
class VoiceBackendRulesTest {
    private val json = BackendFixtures.json

    private fun opens(fixture: BackendFixture): List<BackendEvent> =
        fixture.frames.map { BackendFixtures.decode(it.frame!!) }.filter { it.type == BackendEventType.SESSION_OPEN }

    private fun textChars(open: BackendEvent): Int = open.persona!!.text.length + open.persona!!.closing.orEmpty().length +
        open.context?.summary.orEmpty().length +
        open.context?.recentTurns.orEmpty().sumOf { it.text.length }

    private fun manifestOf(name: String): PluginManifest = BackendFixtures.load(name).manifest()

    @Test
    fun theHostBudgetsContextWithTheManifestTokenizerHintAndFitsEveryAcceptedCall() {
        for (fixture in BackendFixtures.all().filter { it.file != "context-too-large.json" }) {
            val manifest = fixture.manifest()
            for (open in opens(fixture)) {
                val estimate = manifest.context.tokenizer.estimateTokens(textChars(open))
                assertEquals(estimate, open.context?.tokenEstimate, "${fixture.file}: the host's estimate is the documented formula")
                assertTrue(estimate <= manifest.context.maxTokens, "${fixture.file}: $estimate fits ${manifest.context.maxTokens}")
                manifest.context.maxChars?.let { assertTrue(textChars(open) <= it, "${fixture.file}: chars fit") }
                assertEquals(manifest.revision, open.manifestRevision, "${fixture.file}: budgeted against this manifest")
            }
        }
    }

    @Test
    fun aContextOverTheBudgetIsRejectedWithATypedErrorBeforeReadyAndNeverTruncated() {
        val fixture = BackendFixtures.load("context-too-large.json")
        val manifest = fixture.manifest()
        val frames = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
        val open = frames.single { it.type == BackendEventType.SESSION_OPEN }
        assertTrue(manifest.context.tokenizer.estimateTokens(textChars(open)) > manifest.context.maxTokens)
        assertNotEquals(manifest.revision, open.manifestRevision, "the host used a stale manifest")
        val error = frames.single { it.type == BackendEventType.ERROR }.error!!
        assertEquals(BackendErrorCode.CONTEXT_TOO_LARGE, error.code)
        assertTrue(error.fatal && !error.retryable)
        assertEquals(manifest.context.maxTokens, error.detail?.maxTokens)
        assertTrue(error.detail!!.measuredTokens!! > error.detail!!.maxTokens!!)
        assertTrue(frames.none { it.type == BackendEventType.SESSION_READY }, "never ready for a context it could not hold")
        assertEquals(BackendEndReason.SETUP_FAILED, frames.last { it.type == BackendEventType.ENDED }.reason)
        assertEquals(open.context!!.recentTurns.size, 6, "the rejected frame is sent whole: the host never shortens in place")
    }

    @Test
    fun personaNeverNamesTheAgentOrAHardCodedIdentityAndAsksForNoUnpromptedIntroduction() {
        for (fixture in BackendFixtures.all()) {
            for (open in opens(fixture)) {
                val persona = open.persona!!
                assertTrue(persona.text.isNotBlank(), "${fixture.file}: persona is required")
                assertFalse(persona.introduceByName, "${fixture.file}: introduce_by_name is false in v1")
                assertTrue(persona.text.contains("Do not introduce yourself by name"), fixture.file)
                open.agent!!.name?.let {
                    assertFalse(persona.text.contains(it, ignoreCase = true), "${fixture.file}: persona names the agent")
                }
                assertFalse(persona.text.contains("alba", ignoreCase = true), "${fixture.file}: no hard-coded identity")
                assertClosingIsHostIdentity(fixture.file, open)
                assertEquals(open.binding!!.agentId, open.agent!!.id)
            }
        }
    }

    /** A fixture's `persona.closing`, when it has one, is identity text like the persona: never blank, never a name. */
    private fun assertClosingIsHostIdentity(file: String, open: BackendEvent) {
        val closing = open.persona!!.closing ?: return
        assertTrue(closing.isNotBlank(), "$file: a closing is identity text, never blank")
        open.agent!!.name?.let { assertFalse(closing.contains(it, ignoreCase = true), "$file: closing names the agent") }
        assertFalse(closing.contains("alba", ignoreCase = true), "$file: no hard-coded identity in the closing")
    }

    @Test
    fun theAmphionLiveFixtureClosesItsInstructionsWithTheHostsIdentityAndTheSpecSaysWhere() {
        val open = opens(BackendFixtures.load("handshake-amphionlive.json")).single()
        assertTrue(open.persona!!.closing.orEmpty().startsWith("You are the user's own assistant"), "${open.persona}")
        assertTrue(opens(BackendFixtures.load("handshake-personaplex.json")).single().persona!!.closing == null, "optional")
        val spec = BackendFixtures.specText
        assertTrue(spec.contains("`persona.closing` is optional"))
        assertTrue(spec.contains("as the final part of the model's instructions"))
    }

    @Test
    fun theSpecForbidsTheHardCodedIdentityAndTheUnpromptedIntroduction() {
        val spec = BackendFixtures.specText
        assertTrue(spec.contains("must not substitute a default"))
        assertTrue(spec.contains("does not introduce itself by name"))
        assertTrue(spec.contains("Alba"))
    }

    @Test
    fun theSessionOpenAudioAndTurnChoicesAreOnesTheManifestOffers() {
        for (fixture in BackendFixtures.all()) {
            val manifest = fixture.manifest()
            for (open in opens(fixture)) {
                assertTrue(manifest.audioIn.formats.any { it.sameStream(open.audioIn!!) }, "${fixture.file}: audio_in")
                assertTrue(manifest.audioOut.formats.any { it.sameStream(open.audioOut!!) }, "${fixture.file}: audio_out")
                assertEquals(manifest.turnTaking, open.turnTaking, fixture.file)
                assertEquals(manifest.bargeIn, open.bargeIn, fixture.file)
                open.voice?.id?.let { id -> assertTrue(manifest.voices.presets.any { it.id == id }, "${fixture.file}: voice $id") }
                assertTrue(open.locale in manifest.locales, fixture.file)
            }
        }
    }

    @Test
    fun sessionReadyEchoesExactlyWhatWasAskedFor() {
        for (fixture in BackendFixtures.all()) {
            val frames = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
            val open = frames.firstOrNull { it.type == BackendEventType.SESSION_OPEN }
            val ready = frames.firstOrNull { it.type == BackendEventType.SESSION_READY }
            if (open == null || ready == null) continue
            val effective = ready.effective!!
            assertEquals(open.audioIn, effective.audioIn, fixture.file)
            assertEquals(open.audioOut, effective.audioOut, fixture.file)
            assertEquals(open.voice?.id, effective.voiceId, fixture.file)
            assertEquals(open.locale, effective.locale, fixture.file)
            assertEquals(open.tools.orEmpty().map { it.name }, effective.tools, fixture.file)
            assertEquals(open.extensions, effective.extensions, fixture.file)
            assertEquals(open.turnTaking, effective.turnTaking, "${fixture.file}: effective turn_taking")
            assertEquals(open.bargeIn, effective.bargeIn, "${fixture.file}: effective barge_in")
        }
    }

    @Test
    fun theReferenceManifestsDeclareWhatTheirBackendsReallyDoAndBothPipelinesFitTheSameCore() {
        val personaplex = manifestOf("handshake-personaplex.json")
        assertEquals(Pipeline.DUPLEX, personaplex.pipeline)
        assertEquals(ManifestMode.FULL_DUPLEX, personaplex.mode)
        assertEquals(375, personaplex.context.maxTokens, "512 pinned frames less 125 voice and 12 silence")
        assertEquals(listOf(AudioCodec.OPUS_OGG), personaplex.audioIn.formats.map { it.codec })
        assertEquals(24_000, personaplex.audioOut.formats.single().sampleRateHz)
        assertEquals(BargeInMode.NATIVE, personaplex.bargeIn)
        assertEquals(1500L, personaplex.extensions.bargeInResume?.holdMs)
        assertEquals(null, personaplex.extensions.voiceCloning)
        assertEquals(false, personaplex.extensions.inputControl?.textInput)
        assertEquals(false, personaplex.extensions.tools?.acceptsProgress)

        val amphion = manifestOf("handshake-amphionlive.json")
        assertEquals(TurnTaking.NATIVE, amphion.turnTaking)
        assertTrue(amphion.audioIn.formats.any { it.native == true && it.sampleRateHz == 16_000 })
        assertTrue(amphion.audioOut.formats.any { it.native == true && it.sampleRateHz == 48_000 })
        assertTrue(amphion.audioIn.formats.all { it.codec == AudioCodec.PCM16 })
        assertNotNull(amphion.extensions.voiceCloning)
        assertEquals(true, amphion.extensions.inputControl?.textInput)
        assertEquals(true, amphion.extensions.tools?.acceptsProgress)
        assertEquals(null, amphion.extensions.endProposals)

        val cascade = manifestOf("handshake-cascade.json")
        assertEquals(Pipeline.CASCADE, cascade.pipeline)
        assertEquals(ManifestMode.TURN_BASED, cascade.mode)
        assertEquals(TurnTaking.HOST_VAD, cascade.turnTaking)
        assertEquals(UserAsr.FINAL, cascade.userAsr, "a batch recogniser has no partials")
        assertTrue(cascade.extensions.coreOnly)
    }

    @Test
    fun everyManifestStatesItsClockAndWhatDecidesSpeechBoundaries() {
        for (name in listOf("handshake-personaplex.json", "handshake-amphionlive.json", "handshake-cascade.json")) {
            val timing = manifestOf(name).timing
            assertEquals("session_open_monotonic_ms", timing.clock, name)
            assertNotEquals(SpeechBoundaries.UNKNOWN, timing.speechBoundaries, name)
        }
    }

    @Test
    fun theSpecDefinesEveryMandatoryStageAndTheOrderingRules() {
        val spec = BackendFixtures.specText
        listOf(
            "speech_start", "speech_end", "first_partial", "final_transcript", "reply_started", "first_audio_out",
            "barge_in_received", "audio_stopped_after_barge_in",
        ).forEach { assertTrue(spec.contains("`$it`"), "spec defines $it") }
        assertTrue(spec.contains("session_open_monotonic_ms"))
        assertTrue(spec.contains("a new model needs only the core"))
        assertTrue(spec.contains("Minimal adapter checklist"))
    }

    @Test
    fun theToleranceFixtureIsReadWithUnknownsFallingBackAndNothingThrown() {
        val fixture = BackendFixtures.load("unknown-event-tolerance.json")
        val events = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
        val byType = events.associateBy { it.type }
        assertEquals(2, events.count { it.type == BackendEventType.UNKNOWN }, "reply.sparkle and future.event are both unknown")
        val future = fixture.frames.single { it.type == "future.event" }.frame!!
        val reused = setOf("voice", "arguments", "manifest", "item")
        assertEquals(reused, future.keys.intersect(reused), "the unknown event reuses keys of known events")
        val text = byType.getValue(BackendEventType.REPLY_TEXT)
        assertEquals("Hello", text.delta)
        assertEquals(ResponseStatus.UNKNOWN, byType.getValue(BackendEventType.REPLY_DONE).status)
        val error = byType.getValue(BackendEventType.ERROR).error!!
        assertEquals(BackendErrorCode.UNKNOWN, error.code)
        assertFalse(error.fatal, "an unknown code is acted on by its fatal flag")
        assertEquals(BackendEndReason.UNKNOWN, byType.getValue(BackendEventType.ENDED).reason)
        val textFrame = fixture.frames.single { it.type == "reply.text" }.frame!!
        assertEquals(setOf("x_vendor_field"), textFrame.keys - setOf("type", "t_ms", "response_id", "item_id", "delta"))
        assertFalse(BackendFixtures.encode(text).toString().contains("x_vendor_field"), "unknown fields are dropped, not kept")
    }

    @Test
    fun anUnknownEnumValueInTheManifestReadsAsUnknownAndAnUnknownFieldIsIgnored() {
        val frame = BackendFixtures.load("handshake-personaplex.json").frames.first { it.type == "hello.ack" }.frame!!
        val manifest = frame.getValue("manifest") as JsonObject
        val altered = JsonObject(manifest + mapOf(
            "mode" to JsonPrimitive("quantum_duplex"), "future_capability" to JsonPrimitive(true),
        ))
        val read = json.decodeFromJsonElement(PluginManifest.serializer(), altered)
        assertEquals(ManifestMode.UNKNOWN, read.mode)
        assertEquals(TurnTaking.NATIVE, read.turnTaking)
    }

    @Test
    fun aFrameWithoutATypeIsNotAnEventAndAFrameWithAnUnrecognisedTypeIsIgnored() {
        val unrecognised = buildJsonObject { put("type", "totally.new"); put("delta", "x") }
        assertEquals(BackendEventType.UNKNOWN, BackendFixtures.decode(unrecognised).type)
        val untyped = buildJsonObject { put("delta", "x") }
        val failure = runCatching { BackendFixtures.decode(untyped) }
        assertTrue(failure.isFailure, "a frame with no type is malformed: the reader drops it, as invalid_event")
    }

    @Test
    fun theOpeningKindsAreExactlyTheTwoTheSpecNames() {
        val kinds = OpeningKind.entries.map { it.wire }.toSet() - "unknown"
        assertEquals(setOf("reply_to_user_text"), kinds)
        val seeded = opens(BackendFixtures.load("handshake-amphionlive.json")).single().opening!!
        assertEquals(OpeningKind.REPLY_TO_USER_TEXT, seeded.kind)
        assertTrue(!seeded.text.isNullOrBlank())
        val silent = opens(BackendFixtures.load("handshake-personaplex.json")).single().opening
        assertEquals(null, silent, "no opening means the agent waits for the user")
    }
}
