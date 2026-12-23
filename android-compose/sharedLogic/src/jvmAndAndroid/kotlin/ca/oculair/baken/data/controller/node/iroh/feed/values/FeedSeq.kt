package ca.oculair.baken.data.controller.node.iroh.feed.values

import kotlin.jvm.JvmInline

/** A position in one conversation's journal; only grows, and a superseded snapshot leaves a hole. */
@JvmInline
internal value class FeedSeq(val value: Long) : Comparable<FeedSeq> {
    override fun compareTo(other: FeedSeq): Int = value.compareTo(other.value)

    fun next(): FeedSeq = FeedSeq(value + 1)
}

/** The position before the first entry. */
internal val NO_SEQ = FeedSeq(0)
