package com.letta.mobile.data.local

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// SQL must slice CAST(text AS BLOB), not text: SQLite text offsets count code points.
// Decode only after joining bytes so UTF-8 characters split across slices survive.
internal suspend fun readPayloadBytes(slice: suspend (Int) -> ByteArray?): ByteArray? {
    val output = ByteArrayOutputStream()
    var offset = 1
    while (true) {
        currentCoroutineContext().ensureActive()
        val bytes = slice(offset) ?: return null
        if (bytes.isEmpty()) return output.toByteArray()
        output.write(bytes)
        offset = Math.addExact(offset, bytes.size)
    }
}
