package ca.oculair.baken.data.voice.backend

import ca.oculair.baken.data.voice.backend.manifest.AudioTransport
import ca.oculair.baken.data.voice.backend.manifest.BargeInMode
import ca.oculair.baken.data.voice.backend.manifest.ManifestMode
import ca.oculair.baken.data.voice.backend.manifest.Pipeline
import ca.oculair.baken.data.voice.backend.manifest.SpeechBoundaries
import ca.oculair.baken.data.voice.backend.manifest.TurnTaking
import ca.oculair.baken.data.voice.backend.manifest.PluginManifest
import ca.oculair.baken.data.voice.backend.manifest.ToolsExtension
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventShapes
import ca.oculair.baken.data.voice.backend.timing.Stage
import ca.oculair.baken.data.voice.backend.timing.StageTrace
import ca.oculair.baken.data.voice.backend.timing.ViolationKind
import ca.oculair.baken.data.voice.host.v2.live.ItemPhase
import ca.oculair.baken.data.voice.host.v2.live.LiveItemId
import ca.oculair.baken.data.voice.backend.wire.BackendErrorCode
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.backend.wire.BargeInSource
import ca.oculair.baken.data.voice.backend.wire.OpeningKind
import ca.oculair.baken.data.voice.host.v2.live.ResponseStatus
import ca.oculair.baken.data.voice.backend.wire.EventSender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The executable half of `docs/reference/contracts/voice-backend-plugin-v1/voice-backend-plugin-v1.md`: every fixture frame
 * decodes through the models, re-encodes to an equal JSON value, has exactly the fields its event type allows, comes from the
 * side that may send it, and stays inside the capabilities of the manifest it runs against.
 */
class VoiceBackendFixtureTest {
    private val fixtures = BackendFixtures.all()

    /** Every frame of every fixture except the ones that exist to carry unknown content. */
    private fun knownFrames() = fixtures.filter { it.file != TOLERANCE }.flatMap { fixture -> fixture.frames.map { fixture to it } }

    @Test
    fun theFixtureSetIsTheOneTheSpecListsAndNoneIsMissing() {
        assertEquals(EXPECTED_FIXTURES, BackendFixtures.names.toSet())
        BackendFixtures.names.forEach { assertTrue(BackendFixtures.specText.contains("`$it`"), "spec lists $it") }
        fixtures.forEach { assertEquals(1, it.root.getValue("version").toString().toInt(), it.file) }
    }

    @Test
    fun everyFixtureFrameRoundTripsThroughTheTypedModels() {
        for ((fixture, step) in knownFrames()) {
            val frame = step.frame!!
            val event = BackendFixtures.decode(frame)
            assertNotEquals(BackendEventType.UNKNOWN, event.type, "${fixture.file}: ${step.type}")
            assertEquals(frame, BackendFixtures.encode(event), "${fixture.file}: ${step.type}")
        }
    }

    @Test
    fun everyFrameCarriesExactlyTheFieldsOfItsEventShape() {
        for ((fixture, step) in knownFrames()) {
            val event = BackendFixtures.decode(step.frame!!)
            val shape = checkNotNull(BackendEventShapes.byType[event.type]) { "no shape for ${event.type}" }
            val label = "${fixture.file}: ${step.type}"
            val keys = step.frame.keys - "type"
            assertTrue(shape.required.all { it in keys }, "$label misses ${shape.required - keys}")
            assertTrue((keys - shape.required - shape.optional).isEmpty(), "$label has extra ${keys - shape.required - shape.optional}")
            assertEquals(if (step.fromHost) EventSender.HOST else EventSender.PLUGIN, shape.sender, label)
            if (event.type in BackendEventShapes.audioEvents) {
                assertTrue((event.audio != null) != (event.bytes != null), "$label carries exactly one of audio and bytes")
            }
        }
    }

    @Test
    fun everyEventTypeHasAShapeAndAnEntryInTheSpec() {
        val known = BackendEventType.entries - BackendEventType.UNKNOWN
        assertEquals(known.toSet(), BackendEventShapes.byType.keys)
        known.forEach { assertTrue(BackendFixtures.specText.contains("`${it.wire}`"), "spec documents ${it.wire}") }
    }

    @Test
    fun binaryAudioHeadersAreFollowedByExactlyTheirBytesAndBase64OnesByNothing() {
        for (fixture in fixtures) {
            val manifest = fixture.manifest()
            fixture.steps.forEachIndexed { index, step ->
                val event = step.frame?.let(BackendFixtures::decode) ?: return@forEachIndexed
                if (event.type !in BackendEventShapes.audioEvents) return@forEachIndexed
                val following = fixture.steps.getOrNull(index + 1)
                val label = "${fixture.file}#$index"
                if (event.bytes != null) {
                    assertEquals(event.bytes, following?.binaryBytes, "$label binary frame")
                } else {
                    assertTrue(following?.binaryBytes == null, "$label has no binary frame")
                }
                val declared = if (step.fromHost) manifest.audioIn.transport else manifest.audioOut.transport
                assertEquals(if (event.bytes != null) AudioTransport.BINARY else AudioTransport.BASE64, declared, label)
            }
        }
    }

    @Test
    fun replyAudioIsContiguousPerItemAndTheDoneTotalMatches() {
        for (fixture in fixtures) {
            val ledger = ItemLedger(fixture.file)
            fixture.frames.map { BackendFixtures.decode(it.frame!!) }.forEach(ledger::observe)
        }
    }

    @Test
    fun playbackReportsAndTruncationStayInsideTheAudioDelivered() {
        for (fixture in fixtures) {
            val ledger = ItemLedger(fixture.file)
            fixture.frames.map { BackendFixtures.decode(it.frame!!) }.forEach { event ->
                ledger.observe(event)
                ledger.checkReports(event)
            }
        }
    }

    @Test
    fun hostAudioNeverPrecedesSessionReadyInACall() {
        for (fixture in fixtures.filter { it.scope == "call" || it.scope == "handshake" }) {
            val types = fixture.frames.map { it.type }
            val ready = types.indexOf("session.ready")
            val firstAudio = types.indexOf("audio.in")
            assertTrue(firstAudio == -1 || (ready in 0 until firstAudio), fixture.file)
        }
    }

    @Test
    fun aFatalErrorIsFollowedByEndedAndAFixtureCallEndsWithEnded() {
        for (fixture in fixtures.filter { it.scope == "call" }) {
            val types = fixture.frames.map { it.type }
            assertEquals("ended", types.last(), fixture.file)
            fixture.frames.forEachIndexed { index, step ->
                val event = BackendFixtures.decode(step.frame!!)
                if (event.error?.fatal == true) assertEquals("ended", types[index + 1], fixture.file)
            }
        }
    }

    @Test
    fun everyEventOutsideTheCoreIsGatedByAnExtensionTheManifestOffersAndTheCallNamed() {
        for (fixture in fixtures) {
            val manifest = fixture.manifest()
            val named = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
                .firstOrNull { it.type == BackendEventType.SESSION_OPEN }?.extensions
            named?.forEach { assertTrue(manifest.extensions.offers(it), "${fixture.file}: names $it the manifest does not offer") }
            for (event in fixture.frames.map { BackendFixtures.decode(it.frame!!) }) {
                val extension = BackendEventShapes.byType[event.type]?.extension ?: continue
                assertTrue(manifest.extensions.offers(extension), "${fixture.file}: ${event.type} needs $extension")
                named?.let { assertTrue(extension in it, "${fixture.file}: ${event.type} needs $extension named in session.open") }
            }
            assertGated(fixture.file, manifest, fixture.frames.map { BackendFixtures.decode(it.frame!!) })
        }
    }

    private fun assertGated(file: String, manifest: PluginManifest, events: List<BackendEvent>) {
        events.filter { it.type == BackendEventType.BARGE_IN }.forEach {
            val expected = if (it.source == BargeInSource.HOST) BargeInMode.HOST else BargeInMode.NATIVE
            assertEquals(expected, manifest.bargeIn, "$file: barge_in source matches the manifest")
            if (manifest.extensions.bargeInResume == null) assertTrue(it.resumable != true, "$file: resumable needs barge_in_resume")
        }
        events.filter { it.type == BackendEventType.SESSION_OPEN }.forEach {
            if (it.opening?.kind == OpeningKind.REPLY_TO_USER_TEXT) {
                assertTrue(manifest.extensions.inputControl?.seededOpening == true, "$file: seeded opening")
            }
        }
    }

    @Test
    fun everyPluginEventCarriesTheStageClockExceptHelloAckAndThePreOpenEndings() {
        for ((fixture, step) in knownFrames().filter { !it.second.fromHost }) {
            val event = BackendFixtures.decode(step.frame!!)
            val opened = fixture.frames.any { it.type == "session.open" }
            val exempt = event.type == BackendEventType.HELLO_ACK ||
                (event.type in BackendEventShapes.clockOptional && !opened)
            assertTrue(exempt || event.tMs != null, "${fixture.file}: ${event.type} has no t_ms")
        }
    }

    @Test
    fun everyFixtureTraceKeepsTheStageOrderingInvariants() {
        for (fixture in fixtures) {
            val trace = StageTrace.of(fixture.frames.map { BackendFixtures.decode(it.frame!!) })
            assertEquals(emptyList(), trace.violations, fixture.file)
            if (fixture.scope == "call") assertTrue(trace.end != null, "${fixture.file}: a whole call ends with a stamped ended")
        }
    }

    @Test
    fun theLatencyTraceFixtureHasEveryStageInOrderAndTheDerivedLatenciesAreTheDocumentedOnes() {
        val fixture = BackendFixtures.load("latency-trace.json")
        val trace = StageTrace.of(fixture.frames.map { BackendFixtures.decode(it.frame!!) })
        assertEquals(emptyList(), trace.violations)
        val user = trace.users.getValue(U1)
        val reply = trace.replies.getValue(A1)
        val stages = listOf(
            Stage.SPEECH_START to user.speechStart, Stage.FIRST_PARTIAL to user.firstPartial, Stage.SPEECH_END to user.speechEnd,
            Stage.FINAL_TRANSCRIPT to user.finalTranscript, Stage.REPLY_STARTED to reply.replyStarted,
            Stage.FIRST_AUDIO_OUT to reply.firstAudioOut, Stage.BARGE_IN_RECEIVED to reply.bargeInReceived,
            Stage.AUDIO_STOPPED to reply.audioStopped, Stage.ENDED to trace.end,
        )
        assertTrue(stages.all { it.second != null }, "all nine stages are stamped")
        val times = stages.map { it.second!!.value }
        assertEquals(listOf(3380L, 3900L, 5780L, 5990L, 6120L, 6290L, 9400L, 9410L, 15000L), times)
        assertEquals(times.sorted(), times, "the nine stages are in non-decreasing order")
        assertEquals(510L, trace.responseMs(U1))
        assertEquals(10L, trace.stopMs(A1))
        assertEquals(340L, trace.decisionMs(U1))
        assertEquals(520L, trace.firstPartialMs(U1))
        assertEquals(210L, trace.transcriptMs(U1))
        assertEquals(2400L, trace.utteranceMs(U1))
    }

    @Test
    fun theTimestampTraceSpeechSamplesLandOnTheMicClockTheSpecDefines() {
        val fixture = BackendFixtures.load("latency-trace.json")
        val frames = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
        val ready = frames.single { it.type == BackendEventType.SESSION_READY }.tMs!!
        val started = frames.first { it.type == BackendEventType.USER_SPEECH_STARTED }
        val ended = frames.first { it.type == BackendEventType.USER_SPEECH_ENDED }
        val rate = fixture.manifest().audioIn.formats.single().sampleRateHz
        val startedAudioMs = ready + started.audioStartSample!!.value * 1000 / rate
        val endedAudioMs = ready + ended.audioEndSample!!.value * 1000 / rate
        assertTrue(started.tMs!! >= startedAudioMs, "the plugin decides after the speech began")
        assertTrue(ended.tMs!! >= endedAudioMs, "the plugin decides after the speech ended")
        assertTrue(started.tMs!! - startedAudioMs <= MAX_DECISION_LAG_MS && ended.tMs!! - endedAudioMs <= MAX_DECISION_LAG_MS)
    }

    @Test
    fun theStageTraceCatchesEachOrderingViolationByKind() {
        fun trace(vararg lines: Pair<BackendEventType, Long>) = StageTrace.of(
            lines.map { (type, t) -> BackendEvent(type = type, tMs = t, itemId = "item-u1", delta = "x", responseId = "resp-1") },
        )
        fun kinds(t: StageTrace) = t.violations.map { it.kind }.toSet()
        val started = BackendEventType.USER_SPEECH_STARTED
        val ended = BackendEventType.USER_SPEECH_ENDED
        val final = BackendEventType.USER_TRANSCRIPT_FINAL
        val partial = BackendEventType.USER_TRANSCRIPT_PARTIAL
        assertEquals(setOf(ViolationKind.CLOCK_WENT_BACK, ViolationKind.OUT_OF_ORDER), kinds(trace(started to 100L, ended to 50L)))
        assertEquals(
            Stage.SPEECH_END to Stage.FINAL_TRANSCRIPT,
            trace(started to 10L, ended to 100L, final to 90L).violations.single { it.kind == ViolationKind.OUT_OF_ORDER }
                .let { it.earlier to it.later },
        )
        assertTrue(ViolationKind.OUT_OF_ORDER in kinds(trace(started to 100L, partial to 90L)), "partial before start")
        assertTrue(ViolationKind.TRANSCRIPT_WITHOUT_SPEECH_START in kinds(trace(final to 90L)))
        assertTrue(ViolationKind.CLOCK_WENT_BACK in kinds(trace(started to 100L, BackendEventType.ENDED to 90L)))
        assertTrue(ViolationKind.NEGATIVE_STAMP in kinds(trace(started to -5L)))
        val unstamped = StageTrace.of(listOf(BackendEvent(type = BackendEventType.REPLY_STARTED)))
        assertEquals(listOf(ViolationKind.MISSING_STAMP), unstamped.violations.map { it.kind })
    }

    @Test
    fun aPartialTranscriptAfterTheFinalIsAViolationButTheFirstPartialStaysTheLatencyMark() {
        fun event(type: BackendEventType, t: Long) = BackendEvent(type = type, tMs = t, itemId = "item-u1", delta = "x", text = "x")
        val trace = StageTrace.of(
            listOf(
                event(BackendEventType.USER_SPEECH_STARTED, 10), event(BackendEventType.USER_TRANSCRIPT_PARTIAL, 20),
                event(BackendEventType.USER_TRANSCRIPT_FINAL, 30), event(BackendEventType.USER_TRANSCRIPT_PARTIAL, 30),
            ),
        )
        assertEquals(listOf(ViolationKind.PARTIAL_AFTER_FINAL), trace.violations.map { it.kind })
        assertEquals(10L, trace.firstPartialMs(U1))
    }

    @Test
    fun theCoreOnlyFixtureShowsTheMalformedInputThatCausesItsTypedError() {
        val fixture = BackendFixtures.load("core-only-call.json")
        val frames = fixture.frames
        val errorAt = frames.indexOfFirst { it.type == "error" }
        val cause = frames[errorAt - 1]
        assertEquals("audio.in", cause.type)
        assertTrue(cause.fromHost)
        val audio = (cause.frame!!.getValue("audio") as JsonPrimitive).content
        assertTrue(runCatching { java.util.Base64.getDecoder().decode(audio) }.isFailure, "the audio is not valid base64")
        val error = BackendFixtures.decode(frames[errorAt].frame!!).error!!
        assertEquals(BackendErrorCode.INVALID_EVENT, error.code)
        assertEquals("audio.in", error.detail?.event)
    }

    @Test
    fun anEventOfAnUnknownTypeIsIgnoredWhateverItsFieldsHold() {
        val hostile = buildJsonObject { put("type", "future.event"); put("voice", "alba"); put("arguments", 5); put("manifest", true) }
        assertEquals(BackendEventType.UNKNOWN, BackendFixtures.decode(hostile).type)
        val known = buildJsonObject { put("type", "session.updated"); put("voice_id", "alba"); put("t_ms", 5) }
        assertEquals("alba", BackendFixtures.decode(known).voiceId)
        val malformedKnown = buildJsonObject { put("type", "session.open"); put("voice", "alba") }
        assertTrue(runCatching { BackendFixtures.decode(malformedKnown) }.isFailure, "a known type is still validated in full")
    }

    @Test
    fun aCoreOnlyBackendIsImplementedByTheCoreEventsAndNothingElse() {
        for (name in CORE_ONLY) {
            val fixture = BackendFixtures.load(name)
            assertTrue(fixture.manifest().extensions.coreOnly, "$name offers no extension")
            val used = fixture.frames.map { BackendFixtures.decode(it.frame!!) }.map { it.type }.toSet()
            val outside = used - BackendEventShapes.coreTypes
            assertTrue(outside.isEmpty(), "$name uses only core events: $outside")
        }
        val required = setOf(
            BackendEventType.AUDIO_IN, BackendEventType.USER_TRANSCRIPT_PARTIAL, BackendEventType.USER_TRANSCRIPT_FINAL,
            BackendEventType.REPLY_AUDIO, BackendEventType.REPLY_TEXT, BackendEventType.BARGE_IN, BackendEventType.REPLY_CANCEL,
            BackendEventType.SESSION_OPEN, BackendEventType.END, BackendEventType.ERROR,
        )
        assertTrue(BackendEventShapes.coreTypes.containsAll(required), "the owner's required core is in the core")
    }

    @Test
    fun aCoreOnlyPluginPassesGatingBecauseNoEventItUsesNeedsAnExtension() {
        for (name in CORE_ONLY) {
            val fixture = BackendFixtures.load(name)
            val manifest = fixture.manifest()
            val events = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
            assertTrue(manifest.extensions.coreOnly, "$name: manifest offers nothing")
            assertEquals(emptyList(), events.first { it.type == BackendEventType.SESSION_OPEN }.extensions, "$name: names nothing")
            val gated = events.filter { BackendEventShapes.byType.getValue(it.type).extension != null }
            assertEquals(emptyList(), gated.map { it.type }, "$name: no extension event")
            val open = events.first { it.type == BackendEventType.SESSION_OPEN }
            assertEquals(null, open.tools, "$name: no tools offered")
            assertEquals(null, open.opening, "$name: no seeded opening")
            assertEquals(false, open.voice?.cloneSample != null, "$name: no cloning")
            assertEquals(emptyList(), events.first { it.type == BackendEventType.SESSION_READY }.effective!!.extensions, name)
        }
    }

    @Test
    fun anExtensionEventIsRefusedWhenTheManifestOffersNothing() {
        val manifest = BackendFixtures.load("core-only-call.json").manifest()
        for ((type, shape) in BackendEventShapes.byType) {
            val extension = shape.extension ?: continue
            assertEquals(false, manifest.extensions.offers(extension), "$type would be refused: $extension is not offered")
        }
        assertEquals(false, manifest.extensions.offers("not_an_extension"))
    }

    @Test
    fun aCascadeWithHostVadIsExpressibleWithCoreEventsAndTheHostsCommit() {
        val fixture = BackendFixtures.load("handshake-cascade.json")
        val manifest = fixture.manifest()
        assertEquals(Pipeline.CASCADE, manifest.pipeline)
        assertEquals(ManifestMode.TURN_BASED, manifest.mode)
        assertEquals(TurnTaking.HOST_VAD, manifest.turnTaking)
        assertEquals(SpeechBoundaries.HOST_VAD, manifest.timing.speechBoundaries)
        val types = fixture.frames.map { it.type }
        assertTrue(types.indexOf("input.commit") in 0 until types.indexOf("user.speech_ended"), "commit precedes speech_end")
        assertTrue(BackendEventType.INPUT_COMMIT in BackendEventShapes.coreTypes)
    }

    @Test
    fun theHostReplyExtensionLetsACascadeUseTheHostsAgentAsItsLanguageModel() {
        val fixture = BackendFixtures.load("host-reply.json")
        val events = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
        val say = events.filter { it.type == BackendEventType.REPLY_SAY }
        assertTrue(say.size >= 2 && say.last().done == true && say.dropLast(1).all { it.done == false })
        assertTrue(say.all { it.inReplyTo == "item-u1" })
        assertEquals(
            say.joinToString("") { it.text!! },
            events.filter { it.type == BackendEventType.REPLY_TEXT }.joinToString("") { it.delta!! },
            "the spoken text is the host's text",
        )
    }

    @Test
    fun delegationCallsAreBoundedAnsweredOnceAndNeverCarryFreeTextErrors() {
        for (fixture in fixtures) {
            val answered = mutableSetOf<String>()
            for (event in fixture.frames.map { BackendFixtures.decode(it.frame!!) }) {
                if (event.type == BackendEventType.TOOL_CALL) assertBoundedRequest(fixture.file, event)
                if (event.type == BackendEventType.TOOL_ERROR) assertTrue(answered.add(event.callId!!), "${fixture.file} answers twice")
                if (event.type == BackendEventType.TOOL_RESULT) {
                    assertTrue(event.text!!.length <= MAX_RESULT_CHARS, fixture.file)
                    assertTrue(answered.add(event.callId!!), "${fixture.file} answers twice")
                }
            }
        }
    }

    @Test
    fun aHostOriginatedResultCarriesTheReservedPrefixAndTheUserLineAndNeedsAPluginThatTakesIt() {
        for (fixture in fixtures) {
            val events = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
            val modelCalls = events.filter { it.type == BackendEventType.TOOL_CALL }.mapNotNull { it.callId }.toSet()
            val finals = events.filter { it.type == BackendEventType.USER_TRANSCRIPT_FINAL }.mapNotNull { it.itemId }.toSet()
            modelCalls.forEach { assertTrue(!it.startsWith(HOST_PREFIX), "${fixture.file}: a plugin call id never uses host_") }
            for (progress in events.filter { it.type == BackendEventType.TOOL_PROGRESS }) {
                val hostOriginated = progress.callId!!.startsWith(HOST_PREFIX)
                assertEquals(hostOriginated, progress.inReplyTo != null, "${fixture.file}: in_reply_to rides only on a host_ progress")
                if (hostOriginated) assertTrue(progress.inReplyTo in finals, "${fixture.file}: in_reply_to names a user line with a final")
            }
            for (result in events.filter { it.type == BackendEventType.TOOL_RESULT }) {
                val hostOriginated = result.callId!!.startsWith(HOST_PREFIX)
                assertEquals(hostOriginated, result.inReplyTo != null, "${fixture.file}: in_reply_to rides only on a host_ result")
                if (!hostOriginated) continue
                assertTrue(result.callId !in modelCalls, fixture.file)
                assertTrue(result.inReplyTo in finals, "${fixture.file}: in_reply_to names a user line with a final")
                assertEquals(true, fixture.manifest().extensions.tools?.hostDelegation, "${fixture.file}: needs tools.host_delegation")
            }
        }
        val host = BackendFixtures.load("host-delegation.json").frames.map { BackendFixtures.decode(it.frame!!) }
        assertTrue(host.none { it.type == BackendEventType.TOOL_CALL }, "the host delegated with no model call")
        val result = host.single { it.type == BackendEventType.TOOL_RESULT }
        assertTrue(host.indexOf(result) < host.indexOfLast { it.type == BackendEventType.REPLY_STARTED }, "the model speaks it after")
        // The voice hears that the lookup started before the answer: a host progress for the same id and line, sent first.
        val progress = host.single { it.type == BackendEventType.TOOL_PROGRESS }
        assertTrue(host.indexOf(progress) < host.indexOf(result), "the lookup-started progress comes before the result")
        assertEquals(result.callId, progress.callId)
        assertEquals(result.inReplyTo, progress.inReplyTo)
    }

    @Test
    fun answerChunksNeedTheManifestsAnswerProgressAndStayInsideTheAggregateBound() {
        for (fixture in fixtures) {
            val events = fixture.frames.map { BackendFixtures.decode(it.frame!!) }
            val chunks = events.filter { it.type == BackendEventType.TOOL_PROGRESS && it.phase == ItemPhase.ANSWER }
            if (chunks.isNotEmpty()) {
                assertEquals(true, fixture.manifest().extensions.tools?.streamsAnswers, "${fixture.file}: needs tools.answer_progress")
            }
            for ((id, mine) in chunks.groupBy { it.callId!! }) {
                val terminal = events.filter { it.callId == id && it.type in TERMINAL }
                assertEquals(1, terminal.size, "${fixture.file}: $id is closed exactly once")
                assertTrue(events.indexOf(mine.last()) < events.indexOf(terminal.single()), "${fixture.file}: chunks precede the close")
                val total = mine.sumOf { it.text!!.length } + (terminal.single().text?.length ?: 0)
                assertTrue(total <= MAX_RESULT_CHARS, "${fixture.file}: $id within the aggregate bound")
                mine.forEach { assertEquals(it.inReplyTo, terminal.single().inReplyTo, "${fixture.file}: same in_reply_to") }
            }
        }
    }

    @Test
    fun theAnswerProgressFixtureStreamsSuffixesForBothDirections() {
        val events = BackendFixtures.load("answer-progress.json").frames.map { BackendFixtures.decode(it.frame!!) }
        val lookup = events.filter { it.type == BackendEventType.TOOL_PROGRESS && it.phase == null }
        assertEquals(listOf("host_1", "host_2"), lookup.map { it.callId }, "the lookup-started progress is sent once per host id")
        listOf("host_1", "delegate_7").forEach { assertStreamedSuffixes(events, it) }
        assertEquals(BackendEventType.TOOL_ERROR, events.last { it.callId == "host_2" }.type, "a failed streamed host lookup is closed")
    }

    @Test
    fun aPluginWithoutAnswerProgressGetsTheWholeReplyInOneResult() {
        val legacy = BackendFixtures.load("answer-progress-legacy.json")
        val legacyEvents = legacy.frames.map { BackendFixtures.decode(it.frame!!) }
        assertTrue(legacyEvents.none { it.type == BackendEventType.TOOL_PROGRESS })
        assertEquals("First sentence. Final sentence.", legacyEvents.single { it.type == BackendEventType.TOOL_RESULT }.text)
        assertTrue(legacy.manifest().extensions.tools?.streamsAnswers != true)
    }

    @Test
    fun onlyTheAnswerProgressParameterStreamsAnswers() {
        val amphion = BackendFixtures.load("handshake-amphionlive.json").manifest().extensions.tools!!
        assertTrue(amphion.acceptsProgress && amphion.answerProgress == true && amphion.streamsAnswers)
        assertTrue(!ToolsExtension(acceptsProgress = true).streamsAnswers, "accepts_progress alone never streams")
    }

    /** Call [id] streamed two answer chunks, then a result that is only what was not streamed: no piece repeats or contains another. */
    private fun assertStreamedSuffixes(events: List<BackendEvent>, id: String) {
        val streamed = events.filter { it.callId == id && it.type == BackendEventType.TOOL_PROGRESS && it.phase == ItemPhase.ANSWER }
        val result = events.single { it.callId == id && it.type == BackendEventType.TOOL_RESULT }
        val pieces = streamed.map { it.text!! } + result.text!!
        assertEquals(2, streamed.size, id)
        assertEquals(pieces.size, pieces.toSet().size, id)
        assertTrue(pieces.zipWithNext().none { (a, b) -> b.startsWith(a) || a.contains(b) }, id)
    }

    @Test
    fun aFollowUpAnswersNoUserLineIsSpokenOnceAtAPauseAndIsCutLikeAnyReply() {
        for (fixture in fixtures) {
            assertFollowUpsSpokenOnceAtAPause(fixture.file, fixture.frames.map { BackendFixtures.decode(it.frame!!) })
        }
        val events = BackendFixtures.load("host-followup.json").frames.map { BackendFixtures.decode(it.frame!!) }
        val first = events.first { it.type == BackendEventType.FOLLOWUP_SAY }
        val playing = events.subList(0, events.indexOf(first)).last { it.type == BackendEventType.REPLY_STARTED }
        val playingDone = events.indexOfFirst { it.type == BackendEventType.REPLY_DONE && it.itemId == playing.itemId }
        val spoken = events.first { it.type == BackendEventType.REPLY_STARTED && it.followupId == first.followupId }
        assertTrue(events.indexOf(first) < playingDone && playingDone < events.indexOf(spoken), "held while a reply played")
        val cut = events.last { it.type == BackendEventType.REPLY_STARTED && it.followupId != null }
        val barge = events.single { it.type == BackendEventType.BARGE_IN }
        assertEquals(cut.itemId, barge.replyItemId, "a barge-in cuts a follow-up like any reply")
        val done = events.single { it.type == BackendEventType.REPLY_DONE && it.itemId == cut.itemId }
        assertEquals(ResponseStatus.INCOMPLETE, done.status)
        assertTrue(done.audioStoppedMs != null)
    }

    /** Every `followup.say` in [events] is well formed and sent once; each follow-up is spoken once, after it, at a pause. */
    private fun assertFollowUpsSpokenOnceAtAPause(file: String, events: List<BackendEvent>) {
        val says = events.filter { it.type == BackendEventType.FOLLOWUP_SAY }
        says.forEach { say ->
            assertTrue(ID.matches(say.followupId!!), "$file: followup_id")
            assertTrue(say.text!!.isNotBlank() && say.text.length <= MAX_FOLLOWUP_CHARS, "$file: followup text")
        }
        assertEquals(says.size, says.map { it.followupId }.toSet().size, "$file: each followup_id is sent once")
        val spoken = events.filter { it.type == BackendEventType.REPLY_STARTED && it.followupId != null }
        assertEquals(spoken.size, spoken.map { it.followupId }.toSet().size, "$file: each follow-up is spoken once")
        spoken.forEach { started ->
            assertEquals(null, started.inReplyTo, "$file: a follow-up answers no user item")
            val say = says.single { it.followupId == started.followupId }
            assertTrue(events.indexOf(say) < events.indexOf(started), "$file: spoken after it was handed over")
            assertTrue(atAPause(events, events.indexOf(started)), "$file: a follow-up starts only at a pause")
        }
    }

    /** Whether nothing is being said at [index]: no reply is open and the user is not speaking. */
    private fun atAPause(events: List<BackendEvent>, index: Int): Boolean {
        var replyOpen = false
        var userSpeaking = false
        for (event in events.subList(0, index)) {
            when (event.type) {
                BackendEventType.REPLY_STARTED -> replyOpen = true
                BackendEventType.REPLY_DONE -> replyOpen = false
                BackendEventType.USER_SPEECH_STARTED -> userSpeaking = true
                BackendEventType.USER_SPEECH_ENDED -> userSpeaking = false
                else -> Unit
            }
        }
        return !replyOpen && !userSpeaking
    }

    private fun assertBoundedRequest(file: String, event: BackendEvent) {
        val arguments: JsonObject = event.arguments!!
        val value = arguments.getValue("request") as? JsonPrimitive
        assertTrue(value != null && value.isString, "$file: request is a JSON string")
        val request = value!!.content
        assertTrue(request.isNotBlank() && request.length <= MAX_REQUEST_UNITS, file)
        assertTrue(ID.matches(event.callId!!), file)
    }

    private companion object {
        val U1 = LiveItemId("item-u1")
        val A1 = LiveItemId("item-a1")
        const val TOLERANCE = "unknown-event-tolerance.json"
        val CORE_ONLY = listOf("core-only-call.json", "handshake-cascade.json", "cancel-host-barge-in.json")
        const val MAX_DECISION_LAG_MS = 1_000L
        const val MAX_REQUEST_UNITS = 8_192
        const val MAX_RESULT_CHARS = 16_384
        const val MAX_FOLLOWUP_CHARS = 280
        const val HOST_PREFIX = "host_"
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val TERMINAL = setOf(BackendEventType.TOOL_RESULT, BackendEventType.TOOL_ERROR)
        val EXPECTED_FIXTURES = setOf(
            "handshake-personaplex.json", "handshake-amphionlive.json", "handshake-cascade.json", "host-reply.json",
            "core-only-call.json", "happy-call.json", "latency-trace.json", "barge-in.json", "barge-in-declined.json",
            "barge-in-model-yield.json",
            "cancel-host-barge-in.json", "delegation.json", "delegation-failure.json", "host-delegation.json", "context-too-large.json",
            "answer-progress.json", "answer-progress-legacy.json", "host-followup.json",
            TOLERANCE,
        )
    }
}
