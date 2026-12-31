package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.controller.node.iroh.feed.notice.HolderHistoryText
import ca.oculair.baken.data.node.carrier.turn.HolderRecord
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import java.nio.file.Path
import java.nio.file.Files
import java.security.MessageDigest

internal class RejectedHistory(private val file: Path, private val limit: Long = 32L * 1024 * 1024) {
    private val prefix = "${file.fileName}.rejected-"
    private val deferred = mutableListOf<ByteArray>()

    fun retain(line: ByteArray): String {
        damaged(line)?.let { return it }
        deferred.add(line)
        return digest(line)
    }

    fun flushDamage(): Boolean {
        val rows = deferred.iterator()
        while (rows.hasNext()) {
            if (damaged(rows.next()) == null) return false
            rows.remove()
        }
        return true
    }

    fun withDeferredDamage(records: ByteArray): ByteArray {
        if (flushDamage()) return records
        // A NUL-prefixed Base64 line cannot be decoded as a live JSON record.
        return java.io.ByteArrayOutputStream().apply {
            for (line in deferred) {
                write(0)
                write(java.util.Base64.getEncoder().encode(line))
                write(10)
            }
            write(records)
        }.toByteArray()
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    var blocked: String? = null
        private set

    fun list(): List<Path> = Files.newDirectoryStream(file.toAbsolutePath().parent) {
        it.fileName.toString().startsWith(prefix)
    }.use { it.toList().sorted() }

    fun read(path: Path): List<HolderRecordRow> {
        require(path in list())
        return Files.readAllLines(path).map { kotlinx.serialization.json.Json.decodeFromString<HolderRecordRow>(it) }
    }

    fun save(key: HolderRecordKey, rows: List<HolderRecord>): String? {
        val text = rows.joinToString("") { it.row(key).line().decodeToString() }
        return store(text, rows.size)
    }

    fun damaged(bytes: ByteArray): String? = try {
        store(java.util.Base64.getEncoder().encodeToString(bytes), 1, ".base64")
    } catch (_: java.io.IOException) {
        ca.oculair.baken.util.Telemetry.event("HolderRecords", "archive.deferred", level = ca.oculair.baken.util.Telemetry.Level.WARN)
        blocked = HolderHistoryText().text("retry")
        null
    }

    private fun store(text: String, count: Int, suffix: String = ""): String? {
        val bytes = text.encodeToByteArray()
        val id = digest(bytes)
        val path = file.resolveSibling(prefix + id + suffix)
        if (Files.notExists(path)) {
            if (list().sumOf { Files.size(it) } + bytes.size > limit) {
                blocked = HolderHistoryText().text(
                    "space", count.toString(), bytes.size.toString(), file.toAbsolutePath().parent.toString(),
                )
                return null
            }
            AtomicJsonFile.write(path, text, requireAtomic = true)
        } else if (Files.readString(path) != text) {
            throw java.io.IOException("Archive content mismatch")
        }
        blocked = null
        return id
    }
}
