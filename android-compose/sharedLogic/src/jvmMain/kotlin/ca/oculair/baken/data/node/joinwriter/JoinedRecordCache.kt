package ca.oculair.baken.data.node.joinwriter

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal class JoinedRecordCache(private val load: (Path) -> String) {
    private data class Stamp(val time: FileTime, val size: Long)
    private data class Entry(val stamp: Stamp, val record: JsonObject)
    private val records = mutableMapOf<Path, Entry>()
    private val seen = mutableSetOf<Path>()

    fun begin() = seen.clear()

    fun read(path: Path): JsonObject? {
        val attributes = runCatching { Files.readAttributes(path, BasicFileAttributes::class.java) }.getOrNull()
            ?: return null
        seen.add(path)
        val stamp = Stamp(attributes.lastModifiedTime(), attributes.size())
        val cached = records[path]
        if (cached?.stamp == stamp) return cached.record
        // A failed read can be a file that is locked or half written: never remember it.
        val record = runCatching { Json.parseToJsonElement(load(path)) as? JsonObject }.getOrNull()
        if (record == null) records.remove(path) else records[path] = Entry(stamp, record)
        return record
    }

    fun prune() {
        records.keys.retainAll(seen)
    }
}

internal class JoinedScanSchedule {
    private val requested = AtomicBoolean()
    private var lastScan: Long? = null

    fun request() = requested.set(true)

    fun take(now: Long): Boolean {
        val elapsed = lastScan?.let { now - it } ?: Long.MAX_VALUE
        if (elapsed < TimeUnit.SECONDS.toNanos(1)) return false
        if (!requested.getAndSet(false) && elapsed < TimeUnit.SECONDS.toNanos(5)) return false
        lastScan = now
        return true
    }
}
