package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/** Audio and execution clocks advance together, without sleeping or native inference. */
class BatchWordsTest {
    private class Probe(enabled: Boolean = true) : BatchDecoder {
        val clock = TestTimeSource()
        val turn = BatchTurn(this, 900.milliseconds, enabled, clock)
        val requests = mutableListOf<CompletableDeferred<VoiceText?>>()
        private var end = 0L
        override fun submit(samples: ShortArray): CompletableDeferred<VoiceText?> {
            check(requests.none { it.isActive })
            return CompletableDeferred<VoiceText?>().also { requests.add(it) }
        }
        fun tick(ms: Int, quiet: Int = 0): String? {
            clock += ms.milliseconds
            turn.push(ShortArray(ms * 16))
            if (quiet == 0) end += ms
            turn.observe(end, quiet.milliseconds, true)
            return turn.partial()?.value
        }
        fun complete(text: String) { requests.last().complete(VoiceText(text)) }
        override fun close() = Unit
    }

    @Test fun quietEndingNeedsTail() = runBlocking {
        val p = Probe()
        p.tick(600)
        p.complete("red")
        assertEquals("red", p.tick(20))
        p.tick(580)
        p.complete("read this")
        assertEquals("read this", p.tick(20, 20))
        p.tick(330, 350)
        assertEquals(3, p.requests.size)
        p.complete("read this twice")
        p.tick(550, 900)
        assertEquals("read this twice", p.turn.awaitText()?.value)
        assertEquals(3, p.requests.size)
    }

    @Test fun slowAndDisabled() = runBlocking {
        for (enabled in listOf(true, false)) {
            val p = Probe(enabled)
            p.tick(600)
            p.tick(580)
            if (enabled) p.complete("hello")
            p.tick(20)
            p.tick(1800)
            p.tick(300, 300)
            assertEquals(if (enabled) 1 else 0, p.requests.size)
            val stop = p.clock.markNow()
            p.tick(50, 350)
            assertTrue(p.requests.last().isActive)
            p.tick(550, 900)
            p.complete("hello world")
            assertEquals("hello world", p.turn.awaitText()?.value)
            // Both paths start at 350 ms. Allow one 32 ms capture frame of scheduling jitter.
            assertTrue(stop.elapsedNow() <= 632.milliseconds)
            assertEquals(if (enabled) 2 else 1, p.requests.size)
        }
    }

    @Test fun pauseResume() = runBlocking {
        val p = Probe()
        p.tick(400)
        p.tick(350, 350)
        p.complete("first")
        p.tick(200)
        assertEquals(2, p.requests.size)
        p.complete("first and")
        assertEquals("first and", p.tick(20))
        p.tick(350, 350)
        assertEquals(3, p.requests.size)
        p.complete("first and second")
        assertEquals("first and second", p.turn.awaitText()?.value)
    }

    @Test fun noiseAndCancel() {
        for (text in listOf("Um", "uh, hmm", "thank you")) {
            val p = Probe()
            p.tick(600)
            p.complete(text)
            assertNull(p.tick(20))
            p.tick(580)
            p.turn.close()
            assertTrue(p.requests.last().isCancelled)
            assertNull(p.turn.partial())
        }
    }
}
