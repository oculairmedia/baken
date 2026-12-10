package com.letta.mobile.data.voice.backend

import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Counts the reply audio each item has delivered in a fixture and checks offsets, totals and the host's reports against it. */
internal class ItemLedger(private val file: String) {
    private val delivered = mutableMapOf<String, Long>()

    private fun lengthOf(item: String): Long = delivered[item] ?: 0L

    /** Checks a `reply.audio` offset and a `reply.done` total against what the item has delivered, then counts the audio. */
    fun observe(event: BackendEvent) {
        val item = event.itemId ?: return
        when (event.type) {
            BackendEventType.REPLY_AUDIO -> {
                assertEquals(lengthOf(item), event.sampleOffset?.value, "$file: $item offset")
                delivered[item] = lengthOf(item) + event.samples!!.value
            }
            BackendEventType.REPLY_DONE -> assertEquals(lengthOf(item), event.audioSamples?.value, "$file: $item total")
            else -> Unit
        }
    }

    /** Checks that a truncation or playback report names no sample beyond the item's delivered audio. */
    fun checkReports(event: BackendEvent) {
        val item = event.itemId ?: return
        val reports = setOf(BackendEventType.ITEM_TRUNCATE, BackendEventType.ITEM_TRUNCATED, BackendEventType.PLAYBACK_PROGRESS)
        if (event.type in reports) assertTrue(event.playedSamples!!.value <= lengthOf(item), "$file: $item played")
        event.dropped.orEmpty().forEach { assertTrue(it.to.value <= lengthOf(item), "$file: $item drop") }
    }
}
