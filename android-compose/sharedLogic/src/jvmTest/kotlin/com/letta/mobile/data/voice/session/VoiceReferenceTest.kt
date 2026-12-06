package com.letta.mobile.data.voice.session

import com.letta.mobile.data.voice.audio.port.VoiceAudio
import com.letta.mobile.data.voice.VoiceDecision
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceTurnRef
import com.letta.mobile.data.voice.VoiceUtterance
import com.letta.mobile.data.voice.audio.AudioFrame
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.audio.opus.OggOpusReader
import com.letta.mobile.data.voice.audio.opus.OpusCodec
import com.letta.mobile.data.voice.audio.opus.OpusDecoder
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.live.FakeOpusCodec
import com.letta.mobile.data.voice.live.FakeTrackingPlayer
import com.letta.mobile.data.voice.live.call.HostLiveVoiceCalls
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val HZ = 24_000
private const val ORIGIN = 2_000L
private const val SEED = "reference-opening-turn"

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceReferenceTest {
    @Test
    fun manualOpening() = runTest { assertReached(Replay(this, "a1_call8443").runManual(), CALL_BOUNDARIES) }

    @Test
    fun decideToLiveOpening() = runTest { assertReached(Replay(this, "b1_handsfree8444").runEscalation(), HANDOFF_BOUNDARIES) }

    @Test
    fun interruptedOpening() = runTest { assertReached(Replay(this, "c3_interrupt_call8443").runInterrupt(), CALL_BOUNDARIES) }

    /** The client reached every boundary this path passes through; a manual call has no triage, so no transcript, route or seed. */
    private fun assertReached(result: ReplayResult, expected: List<String>) {
        assertEquals(emptyList(), expected.filter { it in result.missing }, "boundaries the client never reached in ${result.run}")
    }

    private companion object {
        val CALL_BOUNDARIES = listOf("last_voiced_input", "first_reply_audio", "first_rendered")
        val HANDOFF_BOUNDARIES = CALL_BOUNDARIES + listOf("final_transcript", "route_decision", "seed_received")
    }
}

/** When an item's audio arrives and when the speaker has rendered it, in reference milliseconds. */
private class PlayTiming(val audioMs: Long, val renderedMs: Long)

/** Whether an item counts as the reply the reference timed, and the words it carries. */
private class PlayedReply(val counted: Boolean = true, val text: String = "")

/** What one replay reached: the reference run's name and the reference boundaries the client never reached. */
private class ReplayResult(val run: String, val missing: List<String>)

private class Reference(private val run: String) {
    private val relative = "docs/reference/contracts/fixtures/voice-live-reference"
    private val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, relative) }.first { it.isDirectory }
    private val manifest = objectFrom(File(root, "manifest.json"))
    private val entry = manifest.obj("runs").obj(run)
    val trace = objectFrom(File(root, "traces/$run/trace.json"))
    val times = entry.obj("timeline_ms")
    val question = trace.obj("timeline").obj("final_transcript").text("text")
    val answer = trace.text("model_text_after_turn")
    private val capture = Json.parseToJsonElement(recording("capture.json").decodeToString()).jsonObject
    private val pcm = recording("decoded.s16")
    private val rate = capture.text("renderedSr").toInt()
    private val origin = trace.obj("timeline").obj("last_voiced_input").text("t_wall").toDouble()

    private fun recording(name: String): ByteArray {
        val path = "runs/$run/$name"
        return asset(path, entry.obj("store").text(path))
    }

    val mic = ffmpeg(asset("inputs/tea_coffee_q_24k.wav", manifest.obj("inputs").obj("tea_coffee_q_24k.wav").text("sha256")),
        "-ac", "1", "-ar", "$HZ", "-f", "s16le").shorts()

    fun at(key: String) = times.text(key).toLong()

    fun clip(offsetMs: Long, durationMs: Long): ByteArray {
        var byteOffset = 0
        val clip = java.io.ByteArrayOutputStream()
        for (frame in capture.getValue("decodedMeta").jsonArray) {
            val timestamp = frame.jsonObject.text("t").toDouble() - origin
            val length = frame.jsonObject.text("n").toInt() * 2
            if (timestamp >= offsetMs - 1 && timestamp < offsetMs + durationMs) clip.write(pcm, byteOffset, length)
            byteOffset += length
        }
        check(clip.size() > 0) { "No reference PCM for $run at $offsetMs ms" }
        return ffmpeg(clip.toByteArray(), "-f", "s16le", "-ac", "1", "-ar", "$rate", "-i", "pipe:0",
            "-ar", "$HZ", "-c:a", "libopus", "-f", "ogg")
    }

    private fun asset(path: String, sha: String): ByteArray {
        val file = File(System.getenv("VOICE_REFERENCE_ROOT") ?: "/opt/meridian/voice-reference", path)
        assumeTrue("Voice reference replay skipped: provision $path (SHA-256 $sha) at $file", file.isFile)
        return file.readBytes().also { bytes ->
            val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(sha, actual, "Reference asset integrity: $file")
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class Replay(private val scope: TestScope, private val run: String) {
    private val ref = Reference(run)
    private val observed = mutableMapOf<String, Long>()
    private val host = RecordingLiveTransport()
    private val speaker = FakeTrackingPlayer()
    private val renderedItems = mutableListOf<String>()
    private val codec = object : OpusCodec by FakeOpusCodec() {
        override fun newDecoder(sampleRateHz: Int): OpusDecoder = ReferenceDecoder(sampleRateHz)
    }
    private val calls = HostLiveVoiceCalls(host, object : VoiceAudio {
        override fun microphone(format: AudioFrameFormat) = object : AudioFrameSource {
            override val format = format
            override fun frames() = flow {
                if (run == "b1_handsfree8444") awaitCancellation()
                val frame = format.frameSamples
                for (start in ref.mic.indices step frame) {
                    val samples = ref.mic.copyOfRange(start, minOf(start + frame, ref.mic.size)).copyOf(frame)
                    emit(AudioFrame(samples, SamplePosition(start.toLong())))
                }
                awaitCancellation()
            }
        }
        override fun deviceChanges() = emptyFlow<Unit>()
        override fun speaker() = speaker
    }, codec)
    private val h = EscalationHarness(scope, transportCall = calls)

    suspend fun runManual() = report {
        beginManual()
        val offset = ref.at("first_reply_audio")
        play("greeting", PlayTiming(-1_000, -900), ref.clip(-20_000, 2_000), PlayedReply(counted = false))
        event("input_audio_buffer.speech_started")
        at(0); mark("last_voiced_input")
        event("input_audio_buffer.speech_stopped")
        // The capture has one answered response, including its audible lookup filler.
        play("opening", PlayTiming(offset, ref.at("first_rendered")), ref.clip(offset, 8_500), PlayedReply(text = ref.answer))
        assertEquals(listOf("opening"), renderedItems, "post-greeting rendered reply items")
        assertTrue(host.sent.any { "input_audio_buffer.append" in it }, "opening microphone turn reached the wire")
    }

    suspend fun runEscalation() = report {
        scope.runCurrent()
        h.controller.press()
        scope.runCurrent()
        at(0); mark("last_voiced_input")
        at(ref.at("final_transcript")); mark("final_transcript")
        h.ear.hear(VoiceEarEvent.EndOfTurn(VoiceUtterance(
            VoiceText(ref.question), decision = VoiceDecision.EscalateToCall(wantsSeedAudio = false), turn = VoiceTurnRef(SEED),
        )))
        scope.runCurrent()
        if (host.starts.isNotEmpty()) mark("route_decision")
        assertEquals(SEED, host.starts.singleOrNull()?.get("turn_id")?.jsonPrimitive?.content,
            "live.start must carry the Decide opening turn; the replay host will not answer a cold start")
        at(ref.at("seed_received")); mark("seed_received")
        event("session.created")
        val audio = ref.at("first_reply_audio")
        play("seeded-opening", PlayTiming(audio, ref.at("first_rendered")), ref.clip(audio, 16_000), PlayedReply(text = ref.answer))
        assertEquals(listOf("seeded-opening"), renderedItems, "the seeded opening question is answered once")
    }

    suspend fun runInterrupt() = report {
        beginManual()
        at(0); mark("last_voiced_input")
        val cutoff = ref.trace.obj("interrupt").obj("firedAt").text("n24").toLong()
        val firstAudio = ref.at("first_reply_audio")
        val firstRendered = ref.at("first_rendered")
        val oldAudio = ref.clip(firstAudio, 5_500)
        val tail = oldAudio.indices.last { index ->
            index + 4 <= oldAudio.size && oldAudio.copyOfRange(index, index + 4).decodeToString() == "OggS"
        }
        at(firstAudio)
        submit("interrupted", oldAudio.copyOfRange(0, tail))
        until("first reply reached speaker") { speaker.submitted > cutoff }
        mark("first_reply_audio")
        at(firstRendered)
        speaker.render(1); mark("first_rendered")
        at(firstRendered + cutoff * 1_000 / HZ)
        speaker.render(cutoff)
        scope.runCurrent()
        event("input_audio_buffer.speech_started")
        val opens = speaker.opens
        val truncate = host.sent.map { Json.parseToJsonElement(it).jsonObject }
            .single { it.text("type") == "conversation.item.truncate" }
        assertEquals("interrupted", truncate.text("item_id"))
        assertEquals(cutoff, truncate.text("audio_end_sample").toLong(), "24 kHz item-relative truncate")
        assertTrue(!speaker.playing, "interrupted speaker queue flushed")
        submit("interrupted", oldAudio.copyOfRange(tail, oldAudio.size))
        // The late page belongs to the same stream and must not reach the speaker.
        done("interrupted")
        until("cancelled response drained") { h.state == VoiceModeState.Hearing || h.state == VoiceModeState.Listening }
        assertEquals(opens, speaker.opens, "no stale output reopened the speaker")
        event("input_audio_buffer.speech_stopped")
        val next = ref.trace.obj("reply_items").obj("38.1").text("first_t").toLong()
        play("38.1", PlayTiming(next, next + 223), ref.clip(next, 5_500))
        assertEquals(listOf("38.1"), renderedItems, "a new item renders after the flush")
    }

    private fun beginManual() {
        scope.runCurrent()
        h.controller.escalate()
        scope.runCurrent()
        assertEquals(1, host.starts.size, "manual live.start")
        event("session.created")
    }

    private fun play(id: String, timing: PlayTiming, opus: ByteArray, reply: PlayedReply = PlayedReply()) {
        at(timing.audioMs)
        val before = speaker.submitted
        val previousStream = speaker.opens
        submit(id, opus)
        until("decoded samples for $id") { speaker.submitted > if (speaker.opens == previousStream) before else 0 }
        if (reply.counted) mark("first_reply_audio")
        if (reply.text.isNotEmpty()) event("response.audio_transcript.delta", id, reply.text)
        at(timing.renderedMs)
        speaker.render(speaker.submitted)
        assertTrue(speaker.rendered > if (speaker.opens == previousStream) before else 0, "sample render boundary for $id")
        if (reply.counted) {
            renderedItems += id
            mark("first_rendered")
        }
        done(id)
        until("completed response $id") { h.state == VoiceModeState.Listening }
    }

    private fun submit(id: String, opus: ByteArray) = event("response.audio.delta", id, Base64.getEncoder().encodeToString(opus))
    private fun done(id: String) {
        event("response.audio.done", id)
        event("response.done")
    }
    private fun event(type: String, id: String? = null, delta: String? = null) {
        host.receive(buildJsonObject {
            put("type", type)
            id?.let { put("item_id", it) }
            delta?.let { put("delta", it) }
        }.toString())
        scope.runCurrent()
    }
    private fun at(ms: Long) {
        scope.advanceTimeBy(ORIGIN + ms - scope.currentTime)
        scope.runCurrent()
    }
    private fun mark(key: String) { observed.putIfAbsent(key, scope.currentTime - ORIGIN) }
    private fun until(boundary: String, condition: () -> Boolean) {
        // HostLiveVoiceCalls uses Dispatchers.Default for codec work; do not advance the replay clock while it decodes.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(5)
            scope.runCurrent()
        }
        assertTrue(condition(), "$boundary within 5 seconds (mode=${h.state})")
    }
    private inline fun report(block: () -> Unit): ReplayResult {
        try {
            block()
            return ReplayResult(run, ref.times.keys.filter { it !in observed })
        } finally {
            h.controller.stop()
            scope.runCurrent()
            println("VoiceReference $run field | reference_ms | baken_ms")
            for ((key, value) in ref.times) {
                println("$key | ${value.jsonPrimitive.content} | ${observed[key] ?: "MISSING"}")
            }
        }
    }
}

private class ReferenceDecoder(private val rate: Int) : OpusDecoder {
    private val reader = OggOpusReader()
    private var stream = ByteArray(0)
    private var decoded = 0
    override fun decode(bytes: ByteArray): ShortArray {
        if (reader.append(bytes).isEmpty()) return ShortArray(0)
        stream += bytes
        val samples = ffmpeg(stream, "-i", "pipe:0", "-ar", "$rate", "-ac", "1", "-f", "s16le").shorts()
        return samples.copyOfRange(decoded, samples.size).also { decoded = samples.size }
    }
    override fun finish() = ShortArray(0)
    override fun close() = Unit
}

private fun ByteArray.shorts(): ShortArray = ShortArray(size / 2).also {
    ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
}

private fun objectFrom(file: File) = Json.parseToJsonElement(file.readText()).jsonObject
private fun JsonObject.obj(key: String) = getValue(key).jsonObject
private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

private fun ffmpeg(input: ByteArray, vararg output: String): ByteArray {
    val directory = Files.createTempDirectory("voice-reference-").toFile()
    try {
        val source = File(directory, "input").apply { writeBytes(input) }
        val target = File(directory, "output")
        val log = File(directory, "stderr")
        val args = if ("pipe:0" in output) output.map { if (it == "pipe:0") source.path else it }
            else listOf("-i", source.path) + output
        val process = ProcessBuilder(listOf("ffmpeg", "-nostdin", "-v", "error") + args + target.path)
            .redirectError(log).start()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("ffmpeg timed out")
        }
        check(process.exitValue() == 0) { "ffmpeg: ${log.readText()}" }
        return target.readBytes()
    } finally {
        directory.deleteRecursively()
    }
}
