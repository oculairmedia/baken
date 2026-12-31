package ca.oculair.baken.data.timeline.memory

import ca.oculair.baken.data.hash.Sha256
import ca.oculair.baken.data.timeline.snapshot.StoredImageBodyReference
import ca.oculair.baken.data.timeline.snapshot.TimelineImageBodyWriter
import kotlinx.collections.immutable.persistentMapOf
import kotlin.io.encoding.Base64

/** Only payloads age out. The ledger retains image pointers and their surrounding messages. */
internal class MemoryImages(private val budget: Int) : TimelineImageBodyWriter {
    private var values = persistentMapOf<StoredImageBodyReference, String>().builder()
    private var used = 0L

    fun snapshot() = MemoryImages(budget).also {
        it.values = values.build().builder()
        it.used = used
    }

    override suspend fun resolveImage(reference: StoredImageBodyReference) = values[reference]

    override suspend fun persistImage(base64: String): StoredImageBodyReference {
        val bytes = Base64.decode(base64)
        val reference = StoredImageBodyReference(Sha256.digest(bytes).toHexString(), bytes.size.toLong())
        if (base64.length > budget || reference in values) return reference
        while (used + base64.length > budget) {
            val oldest = values.keys.first()
            used -= values.remove(oldest)!!.length
        }
        values[reference] = base64
        used += base64.length
        return reference
    }
}
