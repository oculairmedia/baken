package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec.DEFAULT_MAX_REASSEMBLED_BYTES
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec.FrameTooLargeException
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec.ProtocolException

private const val GZIP_THRESHOLD = 8192

/** Keep small and incompressible frames plain. The original logical size limit always applies. */
internal fun IrohFrameCodec.pack(frame: String, gzip: Boolean, method: String = "unknown"): ByteArray {
    val raw = frame.encodeToByteArray()
    if (raw.size > DEFAULT_MAX_REASSEMBLED_BYTES) throw FrameTooLargeException("Logical frame exceeds 32 MiB")
    if (!gzip || raw.size <= GZIP_THRESHOLD) return raw
    val output = ByteArrayOutputStream()
    GZIPOutputStream(output).use { it.write(raw) }
    val packed = if (output.size() < raw.size) output.toByteArray() else raw
    Telemetry.event(
        "IrohTransport", "frame.gzip", "method" attr method,
        "rawBytes" attr raw.size, "packedBytes" attr packed.size,
    )
    return packed
}

private fun ByteArray.hasGzipMagic(): Boolean =
    size >= 2 && this[0] == 0x1f.toByte() && this[1] == 0x8b.toByte()

/** Decode once, after reassembly, using the lane's current admission and size bounds. */
internal fun unpackFrame(bytes: ByteArray, allowed: () -> Boolean, bound: () -> Int): String {
    if (!bytes.hasGzipMagic()) return bytes.decodeToString()
    if (!allowed()) throw ProtocolException("Unnegotiated gzip frame")
    val limit = minOf(DEFAULT_MAX_REASSEMBLED_BYTES, bound())
    try {
        return GZIPInputStream(bytes.inputStream()).use { it.inflateBounded(limit) }
    } catch (_: IOException) {
        throw ProtocolException("Invalid or truncated gzip frame")
    }
}

private fun GZIPInputStream.inflateBounded(limit: Int): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val remaining = limit - output.size()
        val count = read(buffer, 0, minOf(buffer.size, remaining + 1))
        if (count < 0) return output.toString("UTF-8")
        if (count > remaining) throw FrameTooLargeException("Unpacked frame exceeds $limit bytes")
        output.write(buffer, 0, count)
    }
}
