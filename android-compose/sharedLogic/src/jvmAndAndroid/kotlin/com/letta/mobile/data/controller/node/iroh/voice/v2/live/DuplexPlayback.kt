package com.letta.mobile.data.controller.node.iroh.voice.v2.live

import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.live.LiveDrop
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One playback acknowledgment for the duplex server, in output-stream samples; seconds are made only in [toJson]. */
internal class DuplexAck(
    /** Samples consumed (played plus dropped) since the call started. */
    val position: Long,
    /** Samples actually played. */
    val played: Long,
    /** Dropped ranges since the previous ack, `[from, to)` in stream samples. */
    val dropped: List<LongRange>,
) {
    /** The server's JSON ack for [epoch]: seconds at the call's sample rate. */
    fun toJson(epoch: Long): JsonObject {
        val rate = HostVoiceV2Wire.LIVE_SAMPLE_RATE_HZ.toDouble()
        return buildJsonObject {
            put("epoch", epoch)
            put("pos", position / rate)
            put("played", played / rate)
            put(
                "drops",
                buildJsonArray {
                    dropped.forEach { range ->
                        add(buildJsonArray { add(JsonPrimitive(range.first / rate)); add(JsonPrimitive((range.last + 1) / rate)) })
                    }
                },
            )
            put("buf", 0.0)
        }
    }
}

/**
 * The host's count of one call's reply audio against the client's playback reports. Reply items are numbered per response;
 * every item starts at a known sample of the output stream, so the client's per-item positions (`played_sample`, dropped
 * ranges, a truncation's `audio_end_sample`) become the stream positions the duplex server's acks speak. Acks are held until the
 * server's `playback` event has named the epoch they carry. All methods are atomic.
 */
internal class DuplexPlayback {
    private var epochValue: Long? = null
    private var emitted = 0L
    private var position = 0L
    private var played = 0L
    private val playedByItem = mutableMapOf<String, Long>()
    private val itemStart = mutableMapOf<String, Long>()
    private val itemLength = mutableMapOf<String, Long>()
    private var unreported = mutableListOf<LongRange>()
    private var dirty = false

    /** The server's playback epoch, once named. */
    val epoch: Long? @Synchronized get() = epochValue

    /** The server named its playback epoch; returns the ack owed for reports made before it. */
    @Synchronized fun epoch(value: Long?): DuplexAck? {
        epochValue = value
        return take(false)
    }

    /** [samples] of reply audio for [item] go out; returns the item's sample offset of the first of them. */
    @Synchronized fun deliver(item: String, samples: Int): Long {
        val start = itemStart.getOrPut(item) { emitted }
        val offset = itemLength[item] ?: 0L
        itemLength[item] = offset + samples
        emitted += samples
        check(start + offset + samples == emitted) { "A reply item's audio must be contiguous." }
        return offset
    }

    /** The samples [item] has delivered so far. */
    @Synchronized fun lengthOf(item: String): Long = itemLength[item] ?: 0L

    /** The client played [playedSample] samples of [item] in all and dropped [drops] of it. */
    @Synchronized fun progress(item: String, playedSample: Long, drops: List<LiveDrop>): DuplexAck? {
        val start = itemStart[item] ?: return null
        notePlayed(item, start, playedSample)
        drops.forEach { drop -> noteDropped(start + drop.from.value, start + drop.to.value) }
        return take(true)
    }

    /** Barge-in: [item] was heard up to [endSample]; the rest of it is dropped. */
    @Synchronized fun truncate(item: String, endSample: Long): DuplexAck? {
        val start = itemStart[item] ?: return null
        val heard = minOf(endSample, itemLength[item] ?: 0L)
        notePlayed(item, start, heard)
        noteDropped(start + heard, start + (itemLength[item] ?: 0L))
        return take(true)
    }

    /** The current response is cancelled: everything delivered and not yet consumed is dropped. */
    @Synchronized fun cancel(): DuplexAck? {
        noteDropped(position, emitted)
        return take(true)
    }

    private fun notePlayed(item: String, start: Long, cumulative: Long) {
        val bounded = cumulative.coerceIn(0L, itemLength[item] ?: 0L)
        val before = playedByItem[item] ?: 0L
        if (bounded > before) {
            played += bounded - before
            playedByItem[item] = bounded
        }
        position = maxOf(position, start + bounded)
    }

    private fun noteDropped(from: Long, to: Long) {
        if (to <= from) return
        unreported += from until to
        position = maxOf(position, to)
    }

    private fun take(changed: Boolean): DuplexAck? {
        if (changed) dirty = true
        if (!dirty || epochValue == null) return null
        val ack = DuplexAck(position, played, unreported.toList())
        unreported = mutableListOf()
        dirty = false
        return ack
    }
}
