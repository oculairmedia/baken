package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.VoiceText
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class NeuLifetimeTest {
    private class Blocking : NeuPort {
        val entered = CompletableDeferred<Unit>()
        val resumed = CountDownLatch(1)
        val released = CompletableDeferred<Unit>()
        val count = AtomicInteger()
        override fun open(root: ByteArray, nora: Boolean) = 1L
        override fun speak(handle: Long, text: ByteArray, sink: AudioSink): Boolean {
            sink.accept(shortArrayOf(1))
            entered.complete(Unit)
            check(resumed.await(4, TimeUnit.SECONDS))
            check(!sink.accept(shortArrayOf(2)))
            return true
        }
        override fun release(handle: Long) {
            count.incrementAndGet()
            released.complete(Unit)
        }
    }

    @Test fun closeDuringLoad() = runBlocking {
        withTimeout(6000) {
            val port = Blocking()
            val speech = NeuSpeech(this, port) {
                port.entered.complete(Unit)
                check(port.resumed.await(4, TimeUnit.SECONDS))
                1L
            }
            port.entered.await()
            speech.close()
            speech.close()
            port.resumed.countDown()
            port.released.await()
            assertEquals(1, port.count.get())
        }
    }

    @Test fun cancelAfterFirstChunk() = runBlocking {
        withTimeout(6000) {
            val port = Blocking()
            val speech = NeuSpeech(this, port) { 1L }
            val reader = launch { speech.stream(VoiceText("test")).first() }
            port.entered.await()
            reader.join()
            speech.close()
            assertEquals(0, port.count.get())
            port.resumed.countDown()
            port.released.await()
            assertEquals(1, port.count.get())
        }
    }
}
