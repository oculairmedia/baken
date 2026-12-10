package com.letta.mobile.cli.commands

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.live.LiveClientEvents
import com.letta.mobile.data.voice.host.v2.live.LiveEvent
import com.letta.mobile.data.voice.host.v2.live.LiveEventType
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What one call plays: the clip that opens each user turn, and the truncation the first reply gets. */
internal class CallScript(
    val firstClip: ShortArray,
    val secondClip: ShortArray,
    /** The sample the first reply is truncated at: it is only truncated once it has delivered [truncateNeedsSamples]. */
    val truncateAt: Long = 9_600L,
    val truncateNeedsSamples: Long = 14_400L,
    val replyWaitMs: Long = 16_000L,
    val secondReplyWaitMs: Long = 14_000L,
)

/**
 * Runs one scripted call on an already started live stream, as the app's driver does: nothing is sent before
 * `session.created`, then a bare `session.update`, then the microphone (silence, or a recorded clip) in 80 ms Opus pages
 * at real time. Records every frame the host sends, with the time it arrived.
 */
internal class CallRunner(private val scope: CoroutineScope, private val nowNs: () -> Long = System::nanoTime) {
    private val frames = CopyOnWriteArrayList<RecordedFrame>()

    /** The frames recorded so far. */
    fun frames(): List<RecordedFrame> = frames.toList()

    /** Plays [script] on [started]; ends the call from the client; returns what happened. [liveStartNs] is when `live.start` was sent. */
    suspend fun run(peer: ProofPeer, started: StartedCall, script: CallScript, liveStartNs: Long, adapter: AdapterHealth): CallTranscript {
        val notes = mutableListOf<String>()
        var end: EndOutcome? = null
        val receiver = scope.launch { collectFrames(started) }
        val turns = mutableListOf<TurnMark>()
        var truncate: TruncateAttempt? = null
        try {
            val finished = withTimeoutOrNull(SCRIPT_LIMIT_MS.milliseconds) { play(started, script, turns, notes) { truncate = it } }
            if (finished == null) notes += "call_over_${SCRIPT_LIMIT_MS}ms"
        } finally {
            end = endCall(peer, started, adapter)
        }
        receiver.cancel()
        return CallTranscript(frames(), liveStartNs, turns, truncate, checkNotNull(end), notes)
    }

    private suspend fun play(
        started: StartedCall,
        script: CallScript,
        turns: MutableList<TurnMark>,
        notes: MutableList<String>,
        onTruncate: (TruncateAttempt?) -> Unit,
    ) {
        run {
            if (!awaitType(ProofFrames.SESSION_CREATED, SETUP_WAIT_MS)) {
                notes += "session_created_missing"
            } else {
                started.stream.send(LettaJson.wire.encodeToString(LiveEvent.serializer(), LiveEvent(LiveEventType.SESSION_UPDATE)))
                val mic = MicrophoneFeed(scope, started, nowNs)
                try {
                    mic.silence(LEAD_IN_MS)
                    turns += mic.speak(1, script.firstClip)
                    onTruncate(truncateFirstReply(started, script, turns.last(), notes))
                    awaitQuiet(QUIET_WAIT_MS)
                    mic.silence(GAP_MS)
                    turns += mic.speak(2, script.secondClip)
                    awaitSecondReply(turns.last(), script.secondReplyWaitMs)
                } finally {
                    mic.stop()
                }
            }
        }
    }

    private suspend fun endCall(peer: ProofPeer, started: StartedCall, adapter: AdapterHealth): EndOutcome {
        runCatching {
            started.stream.send(LettaJson.wire.encodeToString(LiveEvent.serializer(), LiveEvent(LiveEventType.END, reason = "user")))
        }
        val endedFrame = awaitType(ProofFrames.ENDED, END_WAIT_MS)
        val finishedNs = nowNs()
        runCatching { started.stream.close() }
        val liveEnd = runCatching { peer.end(started.id) }.getOrDefault(false)
        val none = runCatching { peer.stateIsNone() }.getOrDefault(false)
        val idle = adapter.awaitIdle(IDLE_AFTER_END_MS, IDLE_POLL_MS) != null
        return EndOutcome(finishedNs, endedFrame, liveEnd, none, idle)
    }

    private suspend fun collectFrames(started: StartedCall) {
        try {
            started.stream.frames.collect { raw -> ProofFrames.parse(raw, nowNs())?.let(frames::add) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: java.io.IOException) {
            // the stream closed under us: the call's end is judged from the frames that arrived
        }
    }

    private suspend fun truncateFirstReply(started: StartedCall, script: CallScript, turn: TurnMark, notes: MutableList<String>): TruncateAttempt? {
        // A reply that is still being voiced (no response.done yet) with enough audio delivered to cut inside it.
        val ready = pollFor(script.replyWaitMs) {
            replyProgress(frames(), turn.startedNs)?.takeIf { !it.responseDone && it.samplesDelivered >= script.truncateNeedsSamples }
        }
        if (ready == null) {
            notes += "truncate_no_live_reply:${replyProgress(frames(), turn.startedNs)?.samplesDelivered}"
            return null
        }
        val attempt = TruncateAttempt(ready.itemId, script.truncateAt, nowNs())
        started.stream.send(
            LettaJson.wire.encodeToString(LiveEvent.serializer(), LiveClientEvents.truncate(LiveItemId(ready.itemId), CallSample(script.truncateAt))),
        )
        pollFor(TRUNCATE_ACK_WAIT_MS) { frames().firstOrNull { it.type == ProofFrames.TRUNCATED && it.itemId == ready.itemId } }
        pollFor(TRUNCATE_ACK_WAIT_MS) { frames().firstOrNull { it.type == ProofFrames.RESPONSE_DONE && it.atNs >= attempt.sentNs } }
        delay(TRUNCATE_SETTLE_MS.milliseconds)
        return attempt
    }

    private suspend fun awaitQuiet(limitMs: Long) {
        pollFor(limitMs) { frames().takeIf { replyIdle(it) } }
    }

    private fun replyIdle(all: List<RecordedFrame>): Boolean {
        val lastCreated = all.indexOfLast { it.type == ProofFrames.RESPONSE_CREATED }
        return lastCreated < 0 || all.drop(lastCreated).any { it.type == ProofFrames.RESPONSE_DONE }
    }

    private suspend fun awaitSecondReply(turn: TurnMark, limitMs: Long) {
        pollFor(limitMs) {
            frames().takeIf { all -> all.any { it.type == ProofFrames.RESPONSE_CREATED && it.atNs > turn.startedNs } && replyIdle(all) }
        }
        delay(TRUNCATE_SETTLE_MS.milliseconds)
    }

    private suspend fun awaitType(type: String, limitMs: Long): Boolean = pollFor(limitMs) { frames().firstOrNull { it.type == type } } != null

    private suspend fun <T : Any> pollFor(limitMs: Long, probe: () -> T?): T? =
        withTimeoutOrNull(limitMs.milliseconds) {
            var found = probe()
            while (found == null) {
                delay(POLL_MS.milliseconds)
                found = probe()
            }
            found
        }

    private companion object {
        const val SCRIPT_LIMIT_MS = 35_000L
        const val SETUP_WAIT_MS = 12_000L
        const val LEAD_IN_MS = 400L
        const val GAP_MS = 1_500L
        const val QUIET_WAIT_MS = 3_000L
        const val END_WAIT_MS = 5_000L
        const val IDLE_AFTER_END_MS = 8_000L
        const val IDLE_POLL_MS = 250L
        const val TRUNCATE_ACK_WAIT_MS = 3_000L
        const val TRUNCATE_SETTLE_MS = 700L
        const val POLL_MS = 10L
    }
}

/**
 * The microphone of a call: 80 ms blocks encoded by one libopus stream and sent as `input_audio_buffer.append`, silence
 * between clips, in real time. A turn is a clip followed by silence until the next one.
 */
internal class MicrophoneFeed(private val scope: CoroutineScope, private val started: StartedCall, private val nowNs: () -> Long) {
    private val encoder = StreamingOpusEncoder()
    private val assembler = UploadAssembler()
    private val pump: Job = scope.launch { pumpUploads() }
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<ShortArray>()

    @Volatile private var drained = true

    /** Plays [clip] as the user's turn [number]; returns when the clip has been fed (the speech reaches the host as it goes). */
    suspend fun speak(number: Int, clip: ShortArray): TurnMark {
        val mark = TurnMark(number, nowNs())
        feed(ProofAudio.blocks(clip))
        feed(ProofAudio.blocks(ProofAudio.silence(TAIL_SILENCE_MS)))
        return mark
    }

    /** [ms] of silence. */
    suspend fun silence(ms: Long) = feed(ProofAudio.blocks(ProofAudio.silence(ms)))

    private suspend fun feed(blocks: List<ShortArray>) {
        drained = false
        blocks.forEach(queue::add)
        while (queue.isNotEmpty() && pump.isActive) delay(BLOCK_MS.milliseconds)
        drained = true
    }

    private suspend fun pumpUploads() {
        val start = nowNs()
        var index = 0L
        while (scope.isActive) {
            val block = queue.poll() ?: ShortArray(ProofAudio.BLOCK)
            encoder.encode(block)
            assembler.accept(encoder.drain()).forEach { page -> send(page) }
            index++
            val due = start + index * BLOCK_MS * NS_PER_MS
            val wait = (due - nowNs()) / NS_PER_MS
            if (wait > 0) delay(wait.milliseconds)
        }
    }

    private suspend fun send(page: ByteArray) {
        val event = LiveClientEvents.append(Base64.encode(page))
        started.stream.send(LettaJson.wire.encodeToString(LiveEvent.serializer(), event))
    }

    /** Stops feeding and releases the encoder. */
    suspend fun stop() {
        pump.cancel()
        encoder.close()
    }

    private companion object {
        const val BLOCK_MS = 80L
        const val NS_PER_MS = 1_000_000L
        const val TAIL_SILENCE_MS = 1_000L
    }
}
