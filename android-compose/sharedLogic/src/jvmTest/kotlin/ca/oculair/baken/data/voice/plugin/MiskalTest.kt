package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.local.LocalRecognitionEvent
import ca.oculair.baken.data.voice.local.discardReason
import ca.oculair.baken.data.voice.vad.ear.EarTurnReport
import ca.oculair.baken.data.voice.vad.ear.TranscriptPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking

class MiskalTest {
    @Test
    fun measured() {
        fun dropped(value: String, ms: Int): Boolean {
            val event = LocalRecognitionEvent.Final(VoiceText(value))
            event.report = EarTurnReport(ms.milliseconds, -12.0, -55.0)
            return event.discardReason(TranscriptPolicy()) != null
        }
        assertTrue(dropped("um", 2736))
        assertTrue(dropped("uh, hmm oh", 3000))
        assertTrue(dropped("thank you", 500))
        assertTrue(!dropped("yes", 500))
        assertTrue(!dropped("thank you", 2000))
    }

    @Test
    fun speculate() = runBlocking {
        for (resume in listOf(false, true)) {
            val sizes = mutableListOf<Int>()
            val decoder = object : BatchDecoder {
                override fun submit(samples: ShortArray): CompletableDeferred<VoiceText?> {
                    sizes.add(samples.size)
                    return CompletableDeferred(VoiceText("words ${samples.size}"))
                }
                override fun close() = Unit
            }
            BatchTurn(decoder, 900.milliseconds).use { turn ->
                turn.push(shortArrayOf(1))
                turn.observe(1, 349.milliseconds, true)
                assertTrue(sizes.isEmpty())
                turn.observe(1, 352.milliseconds, true)
                assertEquals(listOf(1), sizes)
                turn.push(shortArrayOf(2))
                turn.observe(if (resume) 2 else 1, 912.milliseconds, false)
                assertEquals(if (resume) "words 2" else "words 1", turn.awaitText()?.value)
            }
        }
    }

    @Test
    fun cancelledThenNext() = runBlocking {
        val port = Probe()
        val root = createTempDirectory().toFile()
        try {
            root.resolve("miskal-en.fry").createNewFile()
            root.resolve("spm-en-1024-v1.model").createNewFile()
            val decoder = NativeBatchDecoder(root, port)
            decoder.use {
                val first = decoder.submit(shortArrayOf(1))
                assertTrue(port.started.await(3, TimeUnit.SECONDS))
                first.cancel()
                val second = decoder.submit(shortArrayOf(2))
                assertTrue(first.isCancelled && !second.isCompleted)
                port.resume.countDown()
                assertEquals("2", second.await()?.value)
            }
            decoder.close()
            assertTrue(port.freed.await(3, TimeUnit.SECONDS))
            assertEquals(1, port.loads)
            assertEquals(1, port.releases)
        } finally {
            port.resume.countDown()
            root.deleteRecursively()
        }
    }

    @Test
    fun missingFilesAndLibrary() = runBlocking {
        val root = createTempDirectory().toFile()
        try {
            val port = Probe()
            NativeBatchDecoder(root, port).use { decoder ->
                assertFailsWith<IllegalStateException> { decoder.submit(shortArrayOf(1)).await() }
                assertEquals(0, port.loads)
                root.resolve("miskal-en.fry").createNewFile()
                root.resolve("spm-en-1024-v1.model").createNewFile()
                port.missing = true
                assertFailsWith<IllegalStateException> { decoder.submit(shortArrayOf(2)).await() }
                assertEquals(1, port.loads)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private class Probe : MiskalPort {
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val freed = CountDownLatch(1)
        var missing = false
        var loads = 0
        var releases = 0
        override fun load(weights: String, vocab: String): Long {
            loads++
            if (missing) throw UnsatisfiedLinkError()
            return 1L
        }
        override fun decode(handle: Long, samples: ShortArray): String {
            started.countDown()
            check(resume.await(3, TimeUnit.SECONDS))
            return samples.first().toString()
        }
        override fun release(handle: Long) {
            releases++
            freed.countDown()
        }
    }
}
