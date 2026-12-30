package ca.oculair.baken.data.context.estimate
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal class TranscriptCheckpointCache(
    private val maxInlineChars: Int,
    private val maxEntries: Int,
    private val byteBudget: Long = checkpointBudget(Runtime.getRuntime().maxMemory()),
    private val beforeScan: (File) -> Unit = {},
) {
    internal data class Read(
        val context: LocalTranscriptContext,
        val mode: String,
        val reason: String,
        val hashed: Long = 0,
        val parsed: Long = 0,
        val hashMs: Long = 0,
        val parseMs: Long = 0,
        val rejectedWeight: Long = 0,
    )

    private data class Checkpoint(
        val stamp: BasicFileAttributes,
        val offset: Long,
        val prefix: ByteArray,
        val fold: LocalTranscriptContext.Builder,
        val context: LocalTranscriptContext?,
    ) {
        val weight: Long = 1024 + fold.retainedBytes
    }

    private val entries = LinkedHashMap<String, Checkpoint>(16, 0.75f, true)

    private val locks = TranscriptLocks()

    /** A second request for the same file waits, then looks at the file itself: it never gets an older answer. */
    fun read(file: File, maxBytes: Long): Read? = locks.withLock(file.absolutePath) { readCheckpoint(file, maxBytes) }

    private fun readCheckpoint(file: File, maxBytes: Long): Read? {
        val before = attributes(file)
        if (before == null) {
            forget(file.path)
            return Read(LocalTranscriptContext.read(emptySequence()), "full", "missing")
        }
        if (before.size() > maxBytes) return null
        val old = synchronized(entries) { entries[file.path] }
        if (old != null && before.matches(old.stamp)) {
            old.context?.let { return Read(it, "hit", "none") }
        }
        beforeScan(file)
        val result = tryScan(file, before, old)
        return result ?: readUnstable(file, maxBytes)
    }

    private fun tryScan(file: File, before: BasicFileAttributes, old: Checkpoint?): Read? = try {
        RandomAccessFile(file, "r").use { input -> scan(input, file, before, old) }
    } catch (_: java.io.EOFException) {
        null
    } catch (_: java.io.FileNotFoundException) {
        null
    }

    private fun readUnstable(file: File, maxBytes: Long): Read? {
        forget(file.path)
        val size = file.length()
        if (size > maxBytes) return null
        val start = System.nanoTime()
        val fold = LocalTranscriptContext.Builder()
        if (file.isFile) file.bufferedReader().use { reader ->
            TranscriptLineScanner.scan(reader, maxInlineChars) { line, _ -> fold.acceptLine(line) }
        }
        val context = fold.build()
        return Read(context, "full", "unstable", parsed = size, parseMs = elapsed(start))
    }

    private fun scan(
        input: RandomAccessFile,
        file: File,
        before: BasicFileAttributes,
        old: Checkpoint?,
    ): Read? {
        val end = completeEnd(input, before.size())
        val validation = validate(input, before, old)
        val resume = old?.takeIf { validation.reason == "none" }
        val startOffset = resume?.offset ?: 0L
        val fold = resume?.fold?.copy() ?: LocalTranscriptContext.Builder()
        val digest = validation.digest
        val start = System.nanoTime()
        scanRange(input, ByteRange(startOffset, end), digest, fold)
        val prefix = digest.digest()
        // The original full reader accepts a valid row at EOF. Project it without checkpointing it.
        val context = if (end == before.size()) fold.build() else fold.copy().also {
            scanRange(input, ByteRange(end, before.size()), null, it)
        }.build()
        // Rows appended while reading belong to the next call; the stored digest covers exactly what was read.
        if (!attributes(file).stillHolds(before)) return null
        val checkpoint = Checkpoint(before, end, prefix, fold, context.takeIf { end == before.size() })
        retain(file.path, checkpoint)
        return Read(
            context, if (resume != null) "extended" else "full", validation.reason,
            validation.bytes + end - startOffset, before.size() - startOffset, validation.ms, elapsed(start),
            rejectedWeight = checkpoint.weight.takeIf { it > byteBudget } ?: 0,
        )
    }

    private data class Validation(val reason: String, val digest: MessageDigest, val bytes: Long = 0, val ms: Long = 0)

    private fun validate(input: RandomAccessFile, before: BasicFileAttributes, old: Checkpoint?): Validation {
        val digest = MessageDigest.getInstance("SHA-256")
        val reason = when {
            old == null -> "cold"
            !before.sameIdentity(old.stamp) -> "replaced"
            before.size() < old.stamp.size() -> "shrank"
            before.size() == old.stamp.size() -> "same_size_edit"
            else -> null
        }
        if (reason != null || old == null) return Validation(reason ?: "cold", digest)
        val start = System.nanoTime()
        input.seek(0)
        val scratch = ByteArray(64 * 1024)
        var left = old.offset
        while (left > 0) {
            val amount = minOf(left, scratch.size.toLong()).toInt()
            input.readFully(scratch, 0, amount)
            digest.update(scratch, 0, amount)
            left -= amount
        }
        val check = runCatching { (digest.clone() as MessageDigest).digest() }.getOrNull()
        return if (check?.contentEquals(old.prefix) == true) Validation("none", digest, old.offset, elapsed(start))
        else Validation("prefix_changed", MessageDigest.getInstance("SHA-256"), old.offset, elapsed(start))
    }

    private fun forget(path: String) {
        synchronized(entries) { entries.remove(path) }
    }

    private fun retain(path: String, checkpoint: Checkpoint) = synchronized(entries) {
        entries.remove(path)
        if (checkpoint.weight <= byteBudget) entries[path] = checkpoint
        while (entries.size > maxEntries || entries.values.sumOf { it.weight } > byteBudget) {
            entries.remove(entries.keys.first())
        }
    }

    private data class ByteRange(val start: Long, val end: Long)

    private fun scanRange(
        input: RandomAccessFile,
        range: ByteRange,
        digest: MessageDigest?,
        fold: LocalTranscriptContext.Builder,
    ) {
        input.seek(range.start)
        val stream = object : InputStream() {
            private var left = range.end - range.start
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (left == 0L) return -1
                val amount = minOf(left, len.toLong()).toInt()
                input.readFully(b, off, amount)
                digest?.update(b, off, amount)
                left -= amount
                return amount
            }
        }
        TranscriptLineScanner.scan(stream.reader(Charsets.UTF_8), maxInlineChars) { line, _ -> fold.acceptLine(line) }
    }

    private fun completeEnd(input: RandomAccessFile, size: Long): Long {
        if (size == 0L) return 0L
        val scratch = ByteArray(4096)
        var end = size
        while (end > 0) {
            val length = minOf(end, scratch.size.toLong()).toInt()
            val start = end - length
            input.seek(start)
            input.readFully(scratch, 0, length)
            for (i in length - 1 downTo 0) if (scratch[i] == 10.toByte()) return start + i + 1
            end = start
        }
        return 0
    }

    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).takeIf { it.isRegularFile }
    } catch (_: java.nio.file.NoSuchFileException) {
        null
    }

    private fun elapsed(start: Long): Long = (System.nanoTime() - start) / 1_000_000
}

private fun BasicFileAttributes.matches(other: BasicFileAttributes): Boolean =
    sameIdentity(other) && size() == other.size() && lastModifiedTime() == other.lastModifiedTime()

private fun BasicFileAttributes.sameIdentity(other: BasicFileAttributes): Boolean =
    fileKey() == other.fileKey() && creationTime() == other.creationTime()

/** True when the file is unchanged since [read], or the same file with something appended. */
private fun BasicFileAttributes?.stillHolds(read: BasicFileAttributes): Boolean = when {
    this == null || !sameIdentity(read) -> false
    size() == read.size() -> lastModifiedTime() == read.lastModifiedTime()
    else -> size() > read.size()
}

private const val MAX_CHECKPOINT_BYTES = 512L * 1024 * 1024

/** A quarter of this process's heap, at most 512 MiB. The charge counts two bytes per character, so real use is lower. */
internal fun checkpointBudget(maxHeapBytes: Long): Long = minOf(maxHeapBytes / 4, MAX_CHECKPOINT_BYTES)
