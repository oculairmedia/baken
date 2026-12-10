package com.letta.mobile.cli.commands

import com.letta.mobile.data.serialization.LettaJson
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

/** Which calls to place: [builds] are interleaved in this order inside every round, for every clip. */
internal class CallPlan(val builds: List<String>, val clips: List<String>, val validPerCell: Int, val extraAttempts: Int) {
    /** The (round, clip, build) order calls are attempted in: build varies fastest, so the builds alternate. */
    fun order(): List<Triple<Int, String, String>> =
        (0 until validPerCell + extraAttempts).flatMap { round -> clips.flatMap { clip -> builds.map { Triple(round, clip, it) } } }
}

/** The recorded clips of a run: the first-turn clip of each call, and the one second turn every call plays. */
internal class ProofClips(private val directory: File, private val secondName: String) {
    private val cache = mutableMapOf<String, ShortArray>()

    /** The clip called [name], decoded to 24 kHz mono. */
    fun first(name: String): ShortArray = cache.getOrPut(name) { ProofAudio.loadClip(File(directory, "$name.wav")) }

    /** The second-turn clip. */
    fun second(): ShortArray = first(secondName)
}

/** Runs a plan: for each planned call, waits for the engine to be free, places the call, judges it and appends its record. */
internal class ProofRun(
    private val dir: File,
    private val session: ProofSession,
    private val scope: CoroutineScope,
    private val clips: ProofClips,
    private val adapter: AdapterHealth,
    private val idleWaitMs: Long,
    journal: () -> String,
) {
    private val results = File(dir, "calls.jsonl")
    private val seq = java.util.concurrent.atomic.AtomicInteger(results.takeIf(File::isFile)?.readLines()?.size ?: 0)
    private val journalOf = journal

    suspend fun execute(plan: CallPlan, builds: Map<String, BuildUnderTest>, peers: Map<String, ProofPeer>, maxCalls: Int) {
        val valid = mutableMapOf<Pair<String, String>, Int>()
        var placed = 0
        for ((_, clip, label) in plan.order()) {
            val cell = label to clip
            if (valid.getOrDefault(cell, 0) >= plan.validPerCell) continue
            if (maxCalls > 0 && placed >= maxCalls) return
            val record = placeCall(checkNotNull(builds[label]), checkNotNull(peers[label]), clip)
            placed++
            if (record.valid) valid.merge(cell, 1, Int::plus)
            echo(record)
        }
    }

    private fun echo(r: CallRecord) =
        println("call ${r.seq} build=${r.build} clip=${r.clip} valid=${r.valid} failures=${r.failures} createdMs=${r.liveStartToSessionCreatedMs}")

    private suspend fun placeCall(build: BuildUnderTest, peer: ProofPeer, clip: String): CallRecord {
        val number = seq.incrementAndGet()
        val waited = adapter.awaitIdle(idleWaitMs)
            ?: return invalid(build, clip, number, "engine_busy_for_${idleWaitMs}ms")
        val liveStartNs = System.nanoTime()
        val started = try {
            peer.start(session.agentId)
        } catch (failure: StartFailure) {
            return invalid(build, clip, number, failure.reason, waited)
        }
        val script = CallScript(clips.first(clip), clips.second())
        val runner = CallRunner(scope)
        val transcript = runner.run(peer, started, script, liveStartNs, adapter)
        val elapsedMs = (transcript.end.finishedNs - liveStartNs) / NS_PER_MS
        val judged = ProofJudge.judge(transcript, ProofAudio::decodedSamples)
        val evidence = ContextEvidenceReader(build.log, journalOf).read(started.id.value, session.expectedDigest)
        val failures = judged.failures + listOfNotNull(evidence.problem()) +
            listOfNotNull("call_over_40s:${elapsedMs}ms".takeIf { elapsedMs > CALL_LIMIT_MS })
        val types = transcript.frames.map { it.type }
        return CallRecord(
            build = build.label, clip = clip, seq = number, valid = failures.isEmpty(), failures = failures,
            callId = started.id.value, liveStartToSessionCreatedMs = judged.liveStartToSessionCreatedMs, stops = judged.stops, replies = judged.replies,
            truncate = judged.truncate, context = evidence, eventTypes = types, signature = types.structure(),
            timeline = timelineOf(transcript), callMs = elapsedMs, waitedForIdleMs = waited,
        ).also(::append)
    }

    private fun timelineOf(call: CallTranscript): List<String> =
        call.frames.filter { it.type != ProofFrames.DELTA && !it.type.endsWith(".delta") }.map { frame ->
            "${frame.type}@${(frame.atNs - call.liveStartNs) / NS_PER_MS}" + (frame.itemId?.let { "#$it" } ?: "")
        } + call.turns.map { "script.turn${it.turn}.begins@${(it.startedNs - call.liveStartNs) / NS_PER_MS}" } +
            listOfNotNull(call.truncate?.let { "script.truncate.sent@${(it.sentNs - call.liveStartNs) / NS_PER_MS}#${it.itemId}" })

    private fun invalid(build: BuildUnderTest, clip: String, number: Int, reason: String, waited: Long = 0): CallRecord =
        CallRecord(build.label, clip, number, valid = false, failures = listOf(reason), waitedForIdleMs = waited).also(::append)

    private fun append(record: CallRecord) {
        results.appendText(LettaJson.wire.encodeToString(CallRecord.serializer(), record) + "\n")
    }

    private companion object {
        val NS_PER_MS = TimeUnit.MILLISECONDS.toNanos(1)
        const val CALL_LIMIT_MS = 40_000L
    }
}
