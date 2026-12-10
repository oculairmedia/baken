package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.port.ClientAudio
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.live.LiveItemId
import com.letta.mobile.data.voice.host.v2.live.LiveResponseId
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import kotlin.io.encoding.Base64

/** One reply the adapter is voicing: the contract needs its ids, the sample count and the text the adapter reports at its end. */
private class ActiveReply(val response: LiveResponseId, val item: LiveItemId) {
    var granule = 0L
    var samples = 0L
    var audioDone: Long? = null
    var text: String? = null
    var lastAudioAt = 0L
}

/**
 * The reply half of the legacy translation: the adapter's `response.created`, assistant item, audio and transcript deltas,
 * `response.audio.done` and `response.done` become `reply.started`, `reply.text`, `reply.audio` and `reply.done`, with the
 * contract's counts: a chunk's samples come from the Ogg granules it carries, and a reply that did not complete reports when its
 * audio stopped. Atomic enough for one caller at a time; [LegacyToContract] serialises it.
 */
internal class LegacyReplies(private val stamp: () -> Long) {
    private var active: ActiveReply? = null
    private var pending: LiveResponseId? = null
    private var answering: LiveItemId? = null

    /** The item the reply being voiced is on, if any. */
    val voicing: LiveItemId? get() = active?.item

    /** The user item the next reply answers (the last whose speech ended), cleared once a reply starts. */
    fun answers(user: LiveItemId) {
        answering = user
    }

    fun created(response: LiveResponseId) {
        pending = response
    }

    /** An assistant item appeared: the reply it belongs to starts. */
    fun item(item: LiveItemId): List<BackendEvent> = start(pending, item)

    fun text(response: LiveResponseId, item: LiveItemId, delta: String): List<BackendEvent> =
        started(response, item) + BackendEvent(
            type = BackendEventType.REPLY_TEXT, tMs = stamp(), responseId = response.value, itemId = item.value, delta = delta,
        )

    fun audio(response: LiveResponseId, item: LiveItemId, offset: Long, chunk: String): List<BackendEvent> {
        val head = started(response, item)
        val reply = checkNotNull(active)
        val bytes = runCatching { Base64.decode(chunk) }.getOrNull()
        val granule = bytes?.let(OggGranules::last)
        val count = granule?.let { (it - reply.granule).coerceAtLeast(0) / SAMPLE_DIVISOR } ?: 0L
        if (granule != null) reply.granule = maxOf(reply.granule, granule)
        reply.samples = maxOf(reply.samples, offset + count)
        reply.lastAudioAt = stamp()
        return head + BackendEvent(
            type = BackendEventType.REPLY_AUDIO, tMs = reply.lastAudioAt, responseId = response.value, itemId = item.value,
            sampleOffset = CallSample(offset), samples = CallSample(count), audio = chunk,
        )
    }

    fun audioDone(item: LiveItemId, samples: Long?) {
        active?.takeIf { it.item == item }?.audioDone = samples
    }

    /** The reply's whole text, from `response.audio_transcript.done` or the completed item. */
    fun transcript(item: LiveItemId, text: String) {
        active?.takeIf { it.item == item }?.text = text
    }

    /** `response.done`: the reply ends with [status]; a reply that was cut says when its audio stopped. */
    fun done(response: LiveResponseId, status: ResponseStatus): List<BackendEvent> {
        val reply = active?.takeIf { it.response == response } ?: return emptyList()
        active = null
        val now = stamp()
        val cut = status == ResponseStatus.INCOMPLETE || status == ResponseStatus.CANCELLED
        return listOf(
            BackendEvent(
                type = BackendEventType.REPLY_DONE, tMs = now, responseId = response.value, itemId = reply.item.value, status = status,
                audioSamples = CallSample(reply.audioDone ?: reply.samples), text = reply.text,
                audioStoppedMs = if (cut) maxOf(now, reply.lastAudioAt) else null,
            ),
        )
    }

    private fun started(response: LiveResponseId, item: LiveItemId): List<BackendEvent> =
        if (active?.item == item) emptyList() else start(response, item)

    private fun start(response: LiveResponseId?, item: LiveItemId): List<BackendEvent> {
        val id = response ?: return emptyList()
        if (active?.item == item) return emptyList()
        active = ActiveReply(id, item)
        pending = null
        val user = answering
        answering = null
        return listOf(
            BackendEvent(
                type = BackendEventType.REPLY_STARTED, tMs = stamp(), responseId = id.value, itemId = item.value,
                inReplyTo = user?.value,
            ),
        )
    }

    private companion object {
        /** Ogg Opus granules count 48 kHz samples; the contract counts at the negotiated rate. */
        val SAMPLE_DIVISOR = 48_000L / ClientAudio.format.sampleRateHz
    }
}
