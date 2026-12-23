package ca.oculair.baken.data.controller.node.iroh.feed.values

import kotlin.jvm.JvmInline

/** A size in bytes. */
@JvmInline
internal value class ByteCount(val value: Long) : Comparable<ByteCount> {
    override fun compareTo(other: ByteCount): Int = value.compareTo(other.value)

    operator fun plus(other: ByteCount) = ByteCount(value + other.value)

    operator fun minus(other: ByteCount) = ByteCount((value - other.value).coerceAtLeast(0))
}

/** No bytes. */
internal val NO_BYTES = ByteCount(0)
