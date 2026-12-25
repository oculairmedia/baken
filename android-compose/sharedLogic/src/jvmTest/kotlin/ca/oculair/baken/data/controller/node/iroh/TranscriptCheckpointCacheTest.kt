package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.context.estimate.TranscriptCheckpointCache
import ca.oculair.baken.data.context.estimate.checkpointBudget
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TranscriptCheckpointCacheTest {
    @Test
    fun budgetFollowsTheHeap() {
        assertEquals(512L * 1024 * 1024, checkpointBudget(HOST_HEAP_BYTES))
        assertEquals(64L * 1024 * 1024, checkpointBudget(256L * 1024 * 1024))
        assertEquals(512L * 1024 * 1024, checkpointBudget(16L * 1024 * 1024 * 1024))
    }

    @Test
    fun largeLiveHistoryExtendsAfterAppend() = withFile { file ->
        file.bufferedWriter().use { out ->
            out.write(compaction(0))
            val text = "text ".repeat(100)
            val output = "result ".repeat(14_000)
            val tool = """[],"parts":[{"type":"toolCall","name":"read","arguments":{"path":"synthetic"}}]"""
            repeat(1_000) { index ->
                out.write(row(index * 3, text))
                out.write(row(index * 3 + 1, role = "assistant", extra = ",\"synthetic\":" + tool))
                out.write(row(index * 3 + 2, output, role = "toolResult"))
            }
        }
        val cache = TranscriptCheckpointCache(
            BoundedTranscriptReader.DEFAULT_MAX_INLINE_VALUE_CHARS, MAX_CACHED_AGENT_CONTEXTS, checkpointBudget(HOST_HEAP_BYTES),
        )
        assertEquals("full", cache.read(file).mode)
        file.appendText(row(3_001))
        val read = cache.read(file)
        assertEquals("extended", read.mode)
        assertEquals(BoundedTranscriptReader.readTranscriptContext(file), read.context)
    }

    @Test
    fun appendParsesOnlyTheNewRow() = withFile { file ->
        val cache = cache()
        val prefix = row(1, "x".repeat(8192))
        file.writeText(prefix)
        cache.read(file)
        val added = row(2)
        file.appendText(added)
        val read = cache.read(file)
        assertEquals("extended", read.mode)
        assertEquals(added.length.toLong(), read.parsed)
        assertEquals(file.length(), read.hashed)
        assertFull(file, read)
    }

    @Test
    fun compactionRetainsEntryIdsAndIncompleteLineIsRevisited() = withFile { file ->
        val cache = cache()
        file.writeText(row(1) + row(2))
        cache.read(file)
        file.appendText(compaction(2) + row(3).dropLast(4))
        assertFull(file, cache.read(file))
        file.appendText(row(3).takeLast(4))
        assertFull(file, cache.read(file))
        assertEquals(2, cache.read(file).context.messages.size)
    }

    @Test
    fun shrinkAndSameSizeReplacementReadFully() = withFile { file ->
        val cache = cache()
        file.writeText(row(1) + row(2))
        cache.read(file)
        file.writeText(row(3))
        assertEquals("shrank", cache.read(file).reason)
        val replacement = File(file.parentFile, "replacement")
        replacement.writeText(row(4))
        replacement.setLastModified(file.lastModified())
        Files.move(replacement.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val read = cache.read(file)
        assertEquals("full", read.mode)
        assertTrue(read.reason in setOf("replaced", "same_size_edit"))
        assertFull(file, read)
    }

    @Test
    fun middleRewriteCannotMasqueradeAsAppend() = withFile { file ->
        val cache = cache()
        val pad = "x".repeat(5000)
        val header = """{"type":"session","version":3}""" + "\n"
        val original = header + row(1, pad) + row(2, "old") + row(3, pad)
        val edited = header + row(1, pad) + row(2, "new") + row(3, pad)
        assertEquals(original.length, edited.length)
        assertEquals(original.take(4096), edited.take(4096))
        assertEquals(original.takeLast(4096), edited.takeLast(4096))
        file.writeText(original)
        cache.read(file)
        file.writeText(edited + row(4))
        val read = cache.read(file)
        assertEquals("prefix_changed", read.reason)
        assertFull(file, read)
    }

    @Test
    fun simultaneousRequestsShareOneRead() = withFile { file ->
        file.writeText(row(1))
        val cache = cache()
        val gate = CountDownLatch(1)
        val modes = arrayOfNulls<String>(2)
        val workers = modes.indices.map { i -> thread { gate.await(); modes[i] = cache.read(file).mode } }
        gate.countDown()
        workers.forEach { it.join() }
        assertEquals(listOf("full", "hit"), modes.sortedBy { it })
    }

    @Test
    fun blockedFileDoesNotDelayAnotherFile() = withFile { file ->
        val other = File(file.parentFile, "other.jsonl")
        file.writeText(row(1))
        other.writeText(row(2))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(3)
        val cache = TranscriptCheckpointCache(32_768, MAX_CACHED_AGENT_CONTEXTS) { reading ->
            if (reading == file) {
                entered.countDown()
                release.await()
            }
        }
        try {
            val first = executor.submit<TranscriptCheckpointCache.Read> { cache.read(file) }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val second = executor.submit<TranscriptCheckpointCache.Read> { cache.read(file) }
            val independent = executor.submit<TranscriptCheckpointCache.Read> { cache.read(other) }
            assertFull(other, independent.get(5, java.util.concurrent.TimeUnit.SECONDS))
            release.countDown()
            assertFull(file, first.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("hit", second.get(5, java.util.concurrent.TimeUnit.SECONDS).mode)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun rowsAppendedDuringTheReadBelongToTheNextOne() = withFile { file ->
        file.writeText(row(1))
        val appended = ArrayDeque(listOf(row(2), row(3)))
        val cache = TranscriptCheckpointCache(32_768, MAX_CACHED_AGENT_CONTEXTS) { it.appendText(appended.removeFirstOrNull().orEmpty()) }
        assertEquals(1, cache.read(file).context.messages.size)
        val second = cache.read(file)
        assertEquals("extended", second.mode)
        assertEquals(2, second.context.messages.size)
        val third = cache.read(file)
        assertEquals("extended", third.mode)
        assertFull(file, third)
    }

    @Test
    fun retentionHasCountAndByteBounds() = withFile { file ->
        val second = File(file.parentFile, "second")
        file.writeText(row(1))
        second.writeText(row(2))
        val cache = TranscriptCheckpointCache(32_768, maxEntries = 1)
        cache.read(file)
        cache.read(second)
        assertEquals("full", cache.read(file).mode)
        val tiny = TranscriptCheckpointCache(32_768, MAX_CACHED_AGENT_CONTEXTS, byteBudget = 1024)
        tiny.read(file)
        assertEquals("full", tiny.read(file).mode)
    }

    @Test
    fun randomizedAppendsMatchFreshFold() = withFile { file ->
        val random = Random(3101)
        val cache = cache()
        repeat(150) { i ->
            val next = when (random.nextInt(5)) {
                0 -> compaction(random.nextInt(i + 1))
                1 -> row(i, role = "toolResult")
                2 -> row(i, extra = ""","parts":[{"type":"image","data":"ZGF0YQ=="}]""")
                3 -> row(i, role = "assistant", extra = ""","usage":{"input":100,"output":20}""")
                else -> row(i, "emoji \uD83D\uDE80")
            }
            file.appendText(next)
            assertFull(file, cache.read(file))
        }
    }

    private fun assertFull(file: File, read: TranscriptCheckpointCache.Read) {
        assertEquals(BoundedTranscriptReader.readTranscriptContext(file, 32_768), read.context)
    }

    private companion object {
        /** The live host runs with -Xmx2g. */
        const val HOST_HEAP_BYTES = 2L * 1024 * 1024 * 1024
    }

    private fun cache() = TranscriptCheckpointCache(32_768, MAX_CACHED_AGENT_CONTEXTS)
    private fun TranscriptCheckpointCache.read(file: File) = assertNotNull(read(file, Long.MAX_VALUE))

    private fun row(id: Int, text: String = "text", role: String = "user", extra: String = "") =
        """{"type":"message","id":"$id","message":{"role":"$role","content":"$text"$extra}}""" + "\n"

    private fun compaction(keep: Int) =
        """{"type":"compaction","firstKeptEntryId":"$keep","message":{"role":"user","content":"summary"}}""" + "\n"

    private fun withFile(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("transcript-checkpoint").toFile()
        try {
            block(File(dir, "messages.jsonl"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
