package com.letta.mobile.data.voice.backend.legacy

/** Reads the granule position of Ogg pages without decoding them: how the shim learns how many samples a reply chunk holds. */
internal object OggGranules {
    private const val HEADER = 27
    private const val SEGMENT_COUNT_AT = 26
    private const val GRANULE_AT = 6
    private const val BYTE = 255
    private const val CAPTURE = "OggS"

    /** The granule (48 kHz units) of the last page in [bytes] that carries one; null when no complete page does. */
    fun last(bytes: ByteArray): Long? {
        var offset = 0
        var granule: Long? = null
        while (offset + HEADER <= bytes.size && bytes.isCapture(offset)) {
            val segments = bytes[offset + SEGMENT_COUNT_AT].toInt() and BYTE
            if (offset + HEADER + segments > bytes.size) break
            var payload = 0
            repeat(segments) { payload += bytes[offset + HEADER + it].toInt() and BYTE }
            val position = bytes.readLong(offset + GRANULE_AT)
            if (position >= 0) granule = position
            offset += HEADER + segments + payload
        }
        return granule
    }

    private fun ByteArray.isCapture(at: Int): Boolean = CAPTURE.indices.all { this[at + it] == CAPTURE[it].code.toByte() }

    private fun ByteArray.readLong(at: Int): Long {
        var value = 0L
        for (i in Long.SIZE_BYTES - 1 downTo 0) value = (value shl Byte.SIZE_BITS) or (this[at + i].toLong() and BYTE.toLong())
        return value
    }
}
