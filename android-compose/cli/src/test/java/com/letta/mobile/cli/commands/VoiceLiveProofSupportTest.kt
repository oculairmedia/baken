package com.letta.mobile.cli.commands

import java.io.File
import kotlin.io.encoding.Base64
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoiceLiveProofSupportTest {
    @Test fun frameParsingKeepsTypesIdsAndAudioButNoText() {
        val delta = """{"type":"response.audio.delta","response_id":"r1","item_id":"a1","sample_offset":480,"delta":"${Base64.encode(byteArrayOf(9, 8))}"}"""
        val parsed = checkNotNull(ProofFrames.parse(delta, 5))
        assertEquals("response.audio.delta", parsed.type)
        assertEquals("a1", parsed.itemId)
        assertEquals(480L, parsed.sampleOffset)
        assertEquals(listOf<Byte>(9, 8), parsed.audio?.toList())
        val item = checkNotNull(ProofFrames.parse("""{"type":"conversation.item.done","item":{"id":"i7","type":"message","transcript":"secret words"}}""", 6))
        assertEquals("i7", item.itemId)
        assertFalse(item.toString().contains("secret"))
        assertNull(ProofFrames.parse("not json", 0))
        assertNull(ProofFrames.parse("""{"no":"type"}""", 0))
    }

    @Test fun structureFoldsRunsOfReplyDeltasAndKeepsOrder() {
        val types = listOf("session.created", "response.created", "response.audio.delta", "response.audio.delta",
            "response.audio_transcript.delta", "response.audio.delta", "response.done")
        assertEquals(listOf("session.created", "response.created", "reply-deltas", "response.done"), types.structure())
        assertEquals(listOf("a", "b×2", "a"), listOf("a", "b", "b", "a").runLengths())
        assertEquals(listOf("session.created", "response.created", "response.audio.delta", "response.done"), types.firstSeenOrder().let {
            it.filterNot { t -> t == "response.audio_transcript.delta" }
        })
    }

    @Test fun medianIsTheMiddleOrMeanOfTheMiddleTwo() {
        assertNull(emptyList<Long>().median())
        assertEquals(5.0, listOf(9L, 1L, 5L).median())
        assertEquals(6.0, listOf(2L, 10L, 4L, 8L).median())
    }

    @Test fun oggPagesAreSplitWhereverTheBytesAreCut() {
        fun page(payload: Int) = ByteArray(27 + 1 + payload).also {
            "OggS".encodeToByteArray().copyInto(it); it[26] = 1; it[27] = payload.toByte()
        }
        val a = page(10)
        val b = page(3)
        val splitter = OggPageSplitter()
        val all = a + b
        val got = (all.indices).flatMap { i -> splitter.feed(byteArrayOf(all[i])) }
        assertEquals(listOf(a.size, b.size), got.map { it.size })
    }

    @Test fun anOggPageSplitterRefusesBytesThatAreNotOgg() {
        val failed = runCatching { OggPageSplitter().feed(ByteArray(40)) }.exceptionOrNull()
        assertTrue(failed is IllegalArgumentException)
    }

    @Test fun uploadsCarryTheTwoHeadersWithTheFirstDataPage() {
        val assembler = UploadAssembler()
        val out = assembler.accept(listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), byteArrayOf(4)))
        assertEquals(listOf(listOf<Byte>(1, 2, 3), listOf<Byte>(4)), out.map { it.toList() })
        assertEquals(listOf(listOf<Byte>(5)), assembler.accept(listOf(byteArrayOf(5))).map { it.toList() })
    }

    @Test fun replyProgressTracksTheNewestReplyAndItsSamples() {
        fun f(type: String, at: Long, offset: Long? = null, item: String? = null) = RecordedFrame(at, type, itemId = item, sampleOffset = offset)
        val frames = listOf(
            f("response.created", 10), f("response.audio.delta", 11, 0, "a1"), f("response.audio.delta", 12, 480, "a1"),
        )
        val progress = checkNotNull(replyProgress(frames, afterNs = 5))
        assertEquals("a1", progress.itemId)
        assertEquals(960L, progress.samplesDelivered)
        assertFalse(progress.responseDone)
        assertTrue(checkNotNull(replyProgress(frames + f("response.done", 13), 5)).responseDone)
        assertNull(replyProgress(frames, afterNs = 99))
    }

    @Test fun thePlanAlternatesBuildsInsideEveryRoundAndClip() {
        val order = CallPlan(listOf("old", "new"), listOf("c1", "c2"), validPerCell = 2, extraAttempts = 1).order()
        assertEquals(listOf("old", "new", "old", "new"), order.take(4).map { it.third })
        assertEquals(listOf("c1", "c1", "c2", "c2"), order.take(4).map { it.second })
        assertEquals(2 * 3 * 2, order.size)
    }

    @Test fun summariesCountOnlyValidCallsAndListEveryDifferenceInStructure() {
        fun call(build: String, sig: List<String>, valid: Boolean = true, created: Long = 400) = CallRecord(
            build = build, clip = "c", seq = 1, valid = valid, failures = if (valid) emptyList() else listOf("x"),
            liveStartToSessionCreatedMs = created, stops = listOf(StopStage("u", 1000)),
            replies = listOf(ReplyStage("r", "a", 10, 1, 1, 1)), eventTypes = sig, signature = sig,
        )
        val records = listOf(call("old", listOf("a", "b")), call("new", listOf("a", "b")), call("old", listOf("a", "b", "c")),
            call("new", listOf("a"), valid = false), call("old", listOf("a", "b"), created = 600))
        val summary = ProofSummaries.of(records, "old", "new")
        val old = summary.perBuild.single { it.build == "old" }
        assertEquals(3, old.validCalls)
        assertEquals(400.0, old.medians.liveStartToSessionCreatedMs)
        val comparison = summary.comparisons.single { it.clip == "c" }
        assertEquals(listOf(listOf("a", "b", "c")), comparison.onlyInBaseline)
        assertEquals(emptyList<List<String>>(), comparison.onlyInCandidate)
        assertEquals(listOf("c"), comparison.typesOnlyInBaseline)
        assertFalse(comparison.identicalSets)
        assertEquals(mapOf("x" to 1), summary.perBuild.single { it.build == "new" }.failureCounts)
    }

    @Test fun contextEvidenceIsReadFromBothLogsByCallId(@TempDir dir: File) = runTest {
        val wrapper = File(dir, "w.log").also {
            it.writeText("[INFO] Telemetry/VoiceLiveRoutes: live.context.sent callId=call-1 revision=r digest=abc tokens=0 named=true summary=false\n")
        }
        val reader = ContextEvidenceReader(wrapper, { "2026 INFO live.context.applied callId=call-1 revision=r digest=abc named=True chat=False promptTokensEst=9\n" })
        val found = reader.read("call-1", expected = "abc", limitMs = 0)
        assertEquals(ContextEvidence("abc", true, "abc", true, "abc"), found)
        assertNull(found.problem())
        val other = reader.read("call-2", expected = "abc", limitMs = 0)
        assertEquals("context_not_sent_by_host", other.problem())
    }

    @Test fun theExpectedDigestIsTheOneTheHostComputesOverNameAndFirstSentence() {
        val reader = ContextEvidenceReader(File("/nonexistent"), { "" })
        val a = reader.expectedDigest("Proof", "First sentence. Second sentence.")
        assertEquals(a, reader.expectedDigest("Proof", "First sentence."))
        assertTrue(a != reader.expectedDigest("Other", "First sentence."))
        assertEquals(64, a.length)
    }

    private class ScriptedEngine(private val answers: List<Boolean?>, private val ready: Boolean = true) : EngineProbe {
        var asked = 0
        override fun busy(): Boolean? = answers[minOf(asked++, answers.lastIndex)]
        override fun upstreamReady(): Boolean = ready
    }

    @Test fun aBusyEngineIsWaitedForAndNeverPreempted() = runTest {
        val engine = ScriptedEngine(listOf(true, true, false))
        val health = AdapterHealth(engine, now = { testScheduler.currentTime * 1_000_000L })
        val waited = health.awaitIdle(limitMs = 60_000, pollMs = 1_000)
        assertEquals(2_000L, waited)
        assertEquals(3, engine.asked)
    }

    @Test fun anEngineThatStaysBusyOrCannotBeAskedIsNeverReportedIdle() = runTest {
        val clock = { testScheduler.currentTime * 1_000_000L }
        assertNull(AdapterHealth(ScriptedEngine(listOf(true)), clock).awaitIdle(limitMs = 5_000, pollMs = 1_000))
        assertNull(AdapterHealth(ScriptedEngine(listOf(null)), clock).awaitIdle(limitMs = 5_000, pollMs = 1_000))
        assertNull(AdapterHealth(ScriptedEngine(listOf(false), ready = false), clock).awaitIdle(limitMs = 5_000, pollMs = 1_000))
    }

    @Test fun clipsAreDecodedToTwentyFourKilohertzWhenFfmpegIsPresent(@TempDir dir: File) {
        assumeTrue(ProofAudio.ffmpegAvailable(), "ffmpeg is not installed")
        val wav = File(dir, "tone.wav")
        val made = ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=0.5", "-ar", "16000", wav.path)
            .start().waitFor()
        assertEquals(0, made)
        val pcm = ProofAudio.loadClip(wav)
        assertTrue(kotlin.math.abs(pcm.size - 12_000) < 200, "samples=${pcm.size}")
        assertTrue(ProofAudio.blocks(pcm).all { it.size == ProofAudio.BLOCK })
        assertEquals(ProofAudio.RATE, ProofAudio.silence(1000).size)
    }

    @Test fun theStreamingEncoderYieldsOggPagesStartingWithTheHeaders(@TempDir dir: File) {
        assumeTrue(ProofAudio.ffmpegAvailable(), "ffmpeg is not installed")
        StreamingOpusEncoder().use { enc ->
            repeat(10) { enc.encode(ShortArray(ProofAudio.BLOCK)) }
            enc.encode(ShortArray(0))
            val deadline = System.nanoTime() + 5_000_000_000L
            val pages = mutableListOf<ByteArray>()
            while (pages.size < 6 && System.nanoTime() < deadline) { pages += enc.drain(); Thread.sleep(20) }
            assertTrue(pages.size >= 3, "pages=${pages.size}")
            assertTrue(pages[0].take(4) == "OggS".encodeToByteArray().toList())
        }
    }

    @Test fun buildArgumentsNeedThreeParts() {
        val ok = BuildArg.parse("old=iroh://abc@127.0.0.1:1=/tmp/x") { error(it) }
        assertEquals(listOf("old", "iroh://abc@127.0.0.1:1", "/tmp/x"), listOf(ok.label, ok.url, ok.directory))
        assertTrue(runCatching { BuildArg.parse("old=only", { error(it) }) }.isFailure)
    }
}
