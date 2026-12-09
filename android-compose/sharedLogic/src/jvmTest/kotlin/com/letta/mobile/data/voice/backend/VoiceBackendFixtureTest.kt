package com.letta.mobile.data.voice.backend

import com.letta.mobile.data.voice.backend.manifest.AudioTransport
import com.letta.mobile.data.voice.backend.manifest.BargeInMode
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.manifest.ToolSupport
import com.letta.mobile.data.voice.backend.manifest.UserTurnEvents
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventShapes
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.EventSender
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject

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
            val delivered = mutableMapOf<String, Long>()
            for (event in fixture.frames.map { BackendFixtures.decode(it.frame!!) }) {
                val item = event.itemId ?: continue
                if (event.type == BackendEventType.REPLY_AUDIO) {
                    assertEquals(delivered[item] ?: 0L, event.sampleOffset?.value, "${fixture.file}: $item offset")
                    delivered[item] = (delivered[item] ?: 0L) + event.samples!!.value
                }
                if (event.type == BackendEventType.REPLY_DONE) {
                    assertEquals(delivered[item] ?: 0L, event.audioSamples?.value, "${fixture.file}: $item total")
                }
            }
        }
    }

    @Test
    fun playbackReportsAndTruncationStayInsideTheAudioDelivered() {
        for (fixture in fixtures) {
            val length = mutableMapOf<String, Long>()
            for (event in fixture.frames.map { BackendFixtures.decode(it.frame!!) }) {
                val item = event.itemId ?: continue
                when (event.type) {
                    BackendEventType.REPLY_AUDIO -> length[item] = (length[item] ?: 0L) + event.samples!!.value
                    BackendEventType.ITEM_TRUNCATE, BackendEventType.ITEM_TRUNCATED, BackendEventType.PLAYBACK_PROGRESS ->
                        assertTrue(event.playedSamples!!.value <= (length[item] ?: 0L), "${fixture.file}: $item played")
                    else -> Unit
                }
                event.dropped.orEmpty().forEach {
                    assertTrue(it.to.value <= (length[item] ?: 0L), "${fixture.file}: $item drop")
                }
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
    fun everyEventStaysInsideWhatTheManifestOffers() {
        for (fixture in fixtures) {
            val manifest = fixture.manifest()
            for (event in fixture.frames.map { BackendFixtures.decode(it.frame!!) }) {
                assertGated(fixture.file, manifest, event)
            }
        }
    }

    private fun assertGated(file: String, manifest: PluginManifest, event: BackendEvent) {
        val label = "$file: ${event.type}"
        when (event.type) {
            BackendEventType.INPUT_TEXT -> assertTrue(manifest.textInput, label)
            BackendEventType.TOOL_PROGRESS -> assertTrue(manifest.tools.acceptsProgress, label)
            BackendEventType.TOOL_CALL -> assertEquals(ToolSupport.NATIVE, manifest.tools.support, label)
            BackendEventType.BARGE_IN -> assertEquals(BargeInMode.NATIVE, manifest.bargeIn, label)
            BackendEventType.END_PROPOSED -> assertTrue(manifest.endProposals, label)
            BackendEventType.USER_TURN_STARTED, BackendEventType.USER_TURN_ENDED ->
                assertNotEquals(UserTurnEvents.NONE, manifest.userTurnEvents, label)
            else -> Unit
        }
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

    private fun assertBoundedRequest(file: String, event: BackendEvent) {
        val arguments: JsonObject = event.arguments!!
        val request = arguments.getValue("request").toString().trim('"')
        assertTrue(request.isNotBlank() && request.length <= MAX_REQUEST_UNITS, file)
        assertTrue(ID.matches(event.callId!!), file)
    }

    private companion object {
        const val TOLERANCE = "unknown-event-tolerance.json"
        const val MAX_REQUEST_UNITS = 8_192
        const val MAX_RESULT_CHARS = 16_384
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val EXPECTED_FIXTURES = setOf(
            "handshake-personaplex.json", "handshake-amphionlive.json", "happy-call.json", "barge-in.json",
            "barge-in-declined.json", "barge-in-model-yield.json", "delegation.json", "delegation-failure.json",
            "context-too-large.json", TOLERANCE,
        )
    }
}
