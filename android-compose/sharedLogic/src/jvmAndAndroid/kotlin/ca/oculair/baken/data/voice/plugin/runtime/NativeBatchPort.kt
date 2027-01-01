package ca.oculair.baken.data.voice.plugin.runtime

import java.io.File

/** All batch engines share worker lifetime, cancellation, wiping and release. */
internal interface NativeBatchPort {
    fun open(directory: File): Long
    fun decode(handle: Long, samples: ShortArray): String?
    fun release(handle: Long)
}
