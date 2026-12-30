package ca.oculair.baken.data.node.carrier

internal const val HOLDER_RECORD_FRAME_BYTES = 65_536
private const val CHUNK_CHARS = 16_384
private const val MAX_PAYLOAD_CHARS = 2_097_152

internal suspend fun writeHolderPayload(payload: String, write: suspend (String) -> Unit) {
    require(payload.length in 1..MAX_PAYLOAD_CHARS)
    write(payload.length.toString())
    var start = 0
    while (start < payload.length) {
        var end = minOf(start + CHUNK_CHARS, payload.length)
        if (end < payload.length && payload[end - 1].isHighSurrogate()) end--
        write(payload.substring(start, end))
        start = end
    }
}

internal suspend fun readHolderPayload(read: suspend () -> String?): String? {
    val header = read() ?: return null
    val length = header.toIntOrNull()?.takeIf { it in 1..MAX_PAYLOAD_CHARS } ?: malformedRecords()
    val payload = StringBuilder(length)
    while (payload.length < length) {
        val part = read()?.takeIf { it.length in 1..CHUNK_CHARS } ?: malformedRecords()
        if (part.length > length - payload.length) malformedRecords()
        payload.append(part)
    }
    return payload.toString()
}

internal fun malformedRecords(): Nothing = throw DeviceJoinWireFailure(malformed = true)
