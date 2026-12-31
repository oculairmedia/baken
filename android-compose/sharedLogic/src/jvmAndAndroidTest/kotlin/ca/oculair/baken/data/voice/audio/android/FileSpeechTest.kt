package ca.oculair.baken.data.voice.audio.android

import ca.oculair.baken.data.voice.AudioLevel
import ca.oculair.baken.data.voice.VoiceText
import ca.oculair.baken.data.voice.audio.AudioPlayer
import ca.oculair.baken.data.voice.audio.PcmChunk
import ca.oculair.baken.data.voice.audio.PcmFormat
import ca.oculair.baken.data.voice.audio.pcm.PcmAudio
import ca.oculair.baken.data.voice.audio.pcm.WavCodec
import ca.oculair.baken.data.voice.audio.port.SpeechFailure
import ca.oculair.baken.data.voice.endpoint.EndpointVoiceMouth
import ca.oculair.baken.data.voice.endpoint.MouthOptions
import ca.oculair.baken.data.voice.engine.SpeechSegment
import ca.oculair.baken.data.voice.engine.SpeechSegmentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class FileSpeechTest {
    @Test
    fun initFailure() = exercise {
        initialize(false)
        assertFailsWith<SpeechFailure.EngineMissing> { read() }

    }

    @Test
    fun missingData() = exercise {
        installed = false
        initialize()
        assertFailsWith<SpeechFailure.LanguageMissing> { read() }

    }

    @Test
    fun utteranceError() = exercise {
        initialize()
        val pending = scope.async { runCatching { read() } }
        writes.receive().finish(false)
        assertTrue(pending.await().exceptionOrNull() is SpeechFailure.SynthesisFailed)
    }

    @Test
    fun closeDuringInit() = exercise {
        val pending = scope.async { read() }
        val callback = ready.await()
        speech.close()
        callback(true)
        pending.join()
        assertTrue(pending.isCancelled)
    }

    @Test
    fun closeDuringWrite() = exercise {
        initialize()
        val pending = scope.async { read() }
        val write = writes.receive()
        speech.close()
        pending.join()
        assertTrue(pending.isCancelled)
        assertFalse(write.file.exists())
    }

    @Test
    fun lateCallback() = exercise {
        initialize()
        val first = scope.async { read() }
        val old = writes.receive()
        first.cancelAndJoin()
        assertTrue(stopped)
        assertFalse(old.file.exists())
        val second = scope.async { read() }
        val current = writes.receive()
        old.finish(false)
        current.done(old.file.name, false)
        current.finish()
        assertEquals(1, second.await().samples.single().toInt())
    }

    @Test
    fun threeInOrder() = exercise {
        start()
        writes.receive().finish()
        assertEquals(1, playing.receive())
        writes.receive().finish()
        resume.send(Unit)
        assertEquals(2, playing.receive())
        writes.receive().finish()
        resume.send(Unit)
        assertEquals(3, playing.receive())
    }

    @Test
    fun interruptSecond() = exercise {
        start()
        writes.receive().finish()
        assertEquals(1, playing.receive())
        writes.receive().finish()
        resume.send(Unit)
        assertEquals(2, playing.receive())
        writes.receive().finish()
        mouth.stop()
        assertTrue(playing.tryReceive().isFailure)
    }

    private fun exercise(block: suspend FakeSpeech.() -> Unit) = runBlocking {
        withTimeout(10.seconds) {
            val fake = FakeSpeech(this)
            try {
                fake.block()
            } finally {
                fake.mouth.stop()
                fake.speech.close()
                fake.speech.close()
            }
            fake.released.await()
            assertEquals(1, fake.shutdownCount)
        }
    }
}

private class Write(val file: File, val done: (String, Boolean) -> Unit) {
    suspend fun finish(ok: Boolean = true) = withContext(Dispatchers.Default) { done(file.name, ok) }
}

private class FakeSpeech(val scope: CoroutineScope) : SpeechEngine, AudioPlayer {
    val ready = CompletableDeferred<(Boolean) -> Unit>()
    val released = CompletableDeferred<Unit>()
    val writes = Channel<Write>(Channel.UNLIMITED)
    val playing = Channel<Int>(Channel.UNLIMITED)
    val resume = Channel<Unit>()
    var installed = true
    var stopped = false
    var shutdownCount = 0
    val speech = FileSpeech(scope) {
        ready.complete(it)
        this
    }
    val mouth = EndpointVoiceMouth(speech, this, scope, MouthOptions.SEQUENTIAL)

    suspend fun initialize(ok: Boolean = true) = withContext(Dispatchers.Default) { ready.await()(ok) }
    suspend fun read() = speech.stream(VoiceText("1")).single()
    suspend fun start() {
        initialize()
        for (id in 1L..3L) mouth.speak(SpeechSegment(SpeechSegmentId(id), VoiceText(id.toString())))
    }

    override fun write(text: String, speed: Float, file: File, done: (String, Boolean) -> Unit): Boolean {
        file.writeBytes(WavCodec.encode(PcmAudio(shortArrayOf(text.toShort()), PcmFormat())))
        return writes.trySend(Write(file, done)).isSuccess
    }

    override suspend fun play(chunks: Flow<PcmChunk>, onLevel: (AudioLevel) -> Unit) {
        chunks.collect {
            playing.send(it.samples.single().toInt())
            resume.receive()
        }
    }

    override fun language(locale: Locale) = installed
    override fun voices() = emptyList<SpeechVoice>()
    override fun select(name: String) = Unit
    override fun stop() { stopped = true }
    override fun shutdown() {
        shutdownCount++
        released.complete(Unit)
    }
}
