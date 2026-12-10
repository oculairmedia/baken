package com.letta.mobile.cli.commands

import java.util.concurrent.TimeUnit

/** The times at which the proof's script began each user turn, on the same clock as [RecordedFrame.atNs]. */
internal class TurnMark(val turn: Int, val startedNs: Long)

/** The one truncation the script sent: which item, at which sample, and when. */
internal class TruncateAttempt(val itemId: String, val atSample: Long, val sentNs: Long)

/** How the call was ended and what the host and the adapter said about it afterwards. */
internal class EndOutcome(
    /** When the client's end had been answered (`voice.ended` seen, or the wait for it gave up). */
    val finishedNs: Long,
    val endedFrame: Boolean,
    val liveEndAnswered: Boolean,
    val stateNone: Boolean,
    val adapterIdle: Boolean,
)

/** Everything a call produced that the judge needs. [liveStartNs] is the moment `live.start` was first sent. */
internal class CallTranscript(
    val frames: List<RecordedFrame>,
    val liveStartNs: Long,
    val turns: List<TurnMark>,
    val truncate: TruncateAttempt?,
    val end: EndOutcome,
    val scriptNotes: List<String> = emptyList(),
)

/** The verdict on one call: the failed checks (empty when valid) and the measurements. */
internal class JudgedCall(
    val failures: List<String>,
    val liveStartToSessionCreatedMs: Long?,
    val stops: List<StopStage>,
    val replies: List<ReplyStage>,
    val truncate: TruncateRecord?,
)

/**
 * Checks one recorded call against the five wire-level requirements and measures its stages. It decides nothing it cannot
 * state as a number: every failure names the observed value.
 */
internal object ProofJudge {
    /** `session.created` must follow `live.start` within this. */
    const val SESSION_CREATED_LIMIT_MS = 10_000L
    private val NS_PER_MS = TimeUnit.MILLISECONDS.toNanos(1)

    fun judge(call: CallTranscript, decode: (ByteArray) -> Long): JudgedCall {
        val failures = call.scriptNotes.toMutableList()
        val frames = call.frames
        val created = frames.firstOrNull { it.type == ProofFrames.SESSION_CREATED }
        val createdMs = created?.let { (it.atNs - call.liveStartNs) / NS_PER_MS }
        when {
            createdMs == null -> failures += "session_created_missing"
            createdMs > SESSION_CREATED_LIMIT_MS -> failures += "session_created_slow:${createdMs}ms"
        }
        frames.filter { it.type == ProofFrames.ERROR }.forEach { failures += "error_frame:${it.errorCode ?: "none"}" }
        val stops = stopStages(frames)
        val replies = replyStages(frames, decode)
        failures += replyFailures(call, frames)
        failures += decodeFailures(frames, decode)
        val truncate = call.truncate?.let { truncateRecord(it, frames, failures) }
        if (call.truncate == null && failures.none { it.startsWith("truncate_") }) failures += "truncate_not_attempted"
        endFailures(call.end, frames, failures)
        return JudgedCall(failures.distinct(), createdMs, stops, replies, truncate)
    }

    /** Each `speech_stopped` and the first `response.created` after it (before the next stop). */
    private fun stopStages(frames: List<RecordedFrame>): List<StopStage> {
        val stops = frames.filter { it.type == ProofFrames.SPEECH_STOPPED }
        return stops.mapIndexed { index, stop ->
            val until = stops.getOrNull(index + 1)?.atNs ?: Long.MAX_VALUE
            val response = frames.firstOrNull { it.type == ProofFrames.RESPONSE_CREATED && it.atNs > stop.atNs && it.atNs < until }
            StopStage(stop.itemId, response?.let { (it.atNs - stop.atNs) / NS_PER_MS })
        }
    }

    /** Each `response.created`: its first audio delta, and its item's announced and decoded sample counts. */
    private fun replyStages(frames: List<RecordedFrame>, decode: (ByteArray) -> Long): List<ReplyStage> =
        frames.filter { it.type == ProofFrames.RESPONSE_CREATED }.map { created ->
            val delta = frames.firstOrNull { it.type == ProofFrames.DELTA && it.atNs >= created.atNs && it.responseId == created.responseId }
            val item = delta?.itemId
            ReplyStage(
                response = created.responseId,
                item = item,
                responseCreatedToFirstDeltaMs = delta?.let { (it.atNs - created.atNs) / NS_PER_MS },
                announcedSamples = item?.let { id -> frames.firstOrNull { it.type == ProofFrames.AUDIO_DONE && it.itemId == id }?.audioSamples },
                decodedSamples = item?.let { runCatching { decodedFor(frames, it, decode) }.getOrNull() },
                deltas = item?.let { id -> frames.count { it.type == ProofFrames.DELTA && it.itemId == id } } ?: 0,
            )
        }

    private fun decodedFor(frames: List<RecordedFrame>, item: String, decode: (ByteArray) -> Long): Long? =
        audioOf(frames, item).takeIf { it.isNotEmpty() }?.let(decode)?.takeIf { it >= 0 }

    private fun audioOf(frames: List<RecordedFrame>, item: String): ByteArray =
        frames.filter { it.type == ProofFrames.DELTA && it.itemId == item }.mapNotNull { it.audio }
            .fold(ByteArray(0)) { acc, part -> acc + part }

    /**
     * Requirement 2 and 4: a reply arrived after the first user turn began, and another began after the second user turn did and
     * the truncation (the reply to turn 2 is the one that follows the truncation, so the truncate acknowledgement precedes it).
     */
    private fun replyFailures(call: CallTranscript, frames: List<RecordedFrame>): List<String> {
        val out = mutableListOf<String>()
        val first = call.turns.firstOrNull() ?: return listOf("turn1_not_played")
        val firstReply = frames.firstOrNull { it.type == ProofFrames.RESPONSE_CREATED && it.atNs > first.startedNs }
        if (firstReply == null) {
            out += "turn1_no_reply"
        } else if (frames.none { it.type == ProofFrames.DELTA && it.responseId == firstReply.responseId }) {
            out += "turn1_reply_without_audio"
        }
        val second = call.turns.getOrNull(1)
        if (second == null) return out + "turn2_not_played"
        val after = frames.filter { it.atNs > second.startedNs }
        val secondReply = after.firstOrNull { it.type == ProofFrames.RESPONSE_CREATED }
        if (secondReply == null) {
            out += "turn2_no_reply"
        } else if (after.none { it.type == ProofFrames.DELTA && it.responseId == secondReply.responseId }) {
            out += "turn2_reply_without_audio"
        }
        return out
    }

    /** Every reply item the host finished: its audio decodes and its sample count is the one the host announced. */
    private fun decodeFailures(frames: List<RecordedFrame>, decode: (ByteArray) -> Long): List<String> {
        val done = frames.filter { it.type == ProofFrames.AUDIO_DONE && it.itemId != null }
        val out = mutableListOf<String>()
        if (done.isEmpty()) out += "no_reply_audio_done"
        for (finished in done) {
            val item = checkNotNull(finished.itemId)
            val decoded = runCatching { decodedFor(frames, item, decode) }.getOrNull()
            val announced = finished.audioSamples
            when {
                decoded == null -> out += "audio_not_decodable:$item"
                announced == null -> out += "audio_samples_not_announced:$item"
                decoded != announced -> out += "decode_mismatch:$item announced=$announced decoded=$decoded"
            }
        }
        return out
    }

    private fun truncateRecord(attempt: TruncateAttempt, frames: List<RecordedFrame>, failures: MutableList<String>): TruncateRecord {
        val itemDeltas = frames.filter { it.type == ProofFrames.DELTA && it.itemId == attempt.itemId }
        val ack = frames.firstOrNull { it.type == ProofFrames.TRUNCATED && it.itemId == attempt.itemId && it.atNs >= attempt.sentNs }
        val done = frames.firstOrNull { it.type == ProofFrames.RESPONSE_DONE && it.atNs >= attempt.sentNs }
        val boundary = listOfNotNull(ack?.atNs, done?.atNs).minOrNull()
        val before = itemDeltas.count { it.atNs < attempt.sentNs }
        val afterSend = itemDeltas.count { it.atNs >= attempt.sentNs && (boundary == null || it.atNs <= boundary) }
        val afterAck = if (boundary == null) 0 else itemDeltas.count { it.atNs > boundary }
        if (ack == null) failures += "truncate_no_ack:${attempt.itemId}"
        if (ack != null && ack.audioEndSample != attempt.atSample) failures += "truncate_ack_sample:${ack.audioEndSample}!=${attempt.atSample}"
        if (afterAck > 0) failures += "truncate_late_deltas:$afterAck"
        return TruncateRecord(
            atSample = attempt.atSample,
            deltasBeforeTruncate = before,
            ackedAtSample = ack?.audioEndSample,
            deltasAfterSend = afterSend,
            deltasAfterAck = afterAck,
            responseDoneAfterMs = done?.let { (it.atNs - attempt.sentNs) / NS_PER_MS },
        )
    }

    private fun endFailures(end: EndOutcome, frames: List<RecordedFrame>, failures: MutableList<String>) {
        if (!end.endedFrame) failures += "end_no_voice_ended"
        if (!end.liveEndAnswered) failures += "end_live_end_not_ok"
        if (!end.stateNone) failures += "end_state_not_none"
        if (!end.adapterIdle) failures += "end_adapter_still_busy"
        val ended = frames.firstOrNull { it.type == ProofFrames.ENDED }
        if (ended != null && ended.reason != null && ended.reason != "client_end") failures += "end_reason:${ended.reason}"
    }
}

/** Where the reply that is being spoken stands, for deciding when the script may truncate it. */
internal class ReplyProgress(val itemId: String, val responseDone: Boolean, val samplesDelivered: Long)

/** The newest reply item that began after [afterNs]: its samples so far (last offset plus one 20 ms packet) and whether it ended. */
internal fun replyProgress(frames: List<RecordedFrame>, afterNs: Long): ReplyProgress? {
    val created = frames.lastOrNull { it.type == ProofFrames.RESPONSE_CREATED && it.atNs > afterNs } ?: return null
    val deltas = frames.filter { it.type == ProofFrames.DELTA && it.atNs > created.atNs }
    val item = deltas.firstOrNull()?.itemId ?: return null
    val last = deltas.last { it.itemId == item }
    val done = frames.any { it.type == ProofFrames.RESPONSE_DONE && it.atNs > created.atNs }
    return ReplyProgress(item, done, (last.sampleOffset ?: 0L) + PACKET_SAMPLES)
}

/** Samples in one 20 ms reply packet at 24 kHz. */
internal const val PACKET_SAMPLES = 480L

/**
 * Turns the encoder's pages into upload messages the way the app's encoder does: the two stream headers travel with the first
 * data page, every later page alone.
 */
internal class UploadAssembler {
    private val held = mutableListOf<ByteArray>()
    private var pagesSeen = 0

    /** The upload messages [pages] complete, in order. */
    fun accept(pages: List<ByteArray>): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        for (page in pages) {
            pagesSeen++
            if (pagesSeen <= HEADER_PAGES) {
                held += page
                continue
            }
            out += if (held.isEmpty()) page else (held.fold(ByteArray(0)) { a, b -> a + b } + page).also { held.clear() }
        }
        return out
    }

    private companion object {
        const val HEADER_PAGES = 2
    }
}
