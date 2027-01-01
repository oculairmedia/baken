package ca.oculair.baken.data.voice.plugin.capture

import ca.oculair.baken.data.voice.plugin.ListenerFactoryTest
import ca.oculair.baken.data.voice.plugin.LostSpeechTest

import ca.oculair.baken.data.voice.SpeechEndpointUrl
import ca.oculair.baken.data.voice.audio.AudioFrame
import ca.oculair.baken.data.voice.consent.EndpointOrigin
import ca.oculair.baken.data.voice.consent.VoiceEndpointGrant
import ca.oculair.baken.data.voice.consent.VoiceEndpointPayload
import ca.oculair.baken.data.voice.engine.VoiceEarEvent
import ca.oculair.baken.data.voice.local.LocalRecognitionRequest
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.plugin.ListenerFactoryTest.Fixture
import ca.oculair.baken.data.voice.session.listening.ServerFirstRecognizer
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FactoryCaptureTest {
    private class Trace(offset: Int) {
        val line = LostSpeechTest.Timeline(offset, false, false)
        val input = Channel<AudioFrame>()
        val ready = CompletableDeferred<Unit>()
        val decoded = CompletableDeferred<Unit>()
        val ids = mutableListOf<Int>()
        var starts = 0

        fun record(samples: ShortArray) {
            for (i in samples.indices step 512) ids.add(samples[i].toInt() and 511)
            decoded.complete(Unit)
        }

        fun server(body: ByteArray) {
            val start = body.toString(Charsets.ISO_8859_1).indexOf("RIFF")
            check(start >= 0)
            val pcm = java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val count = pcm.getInt(start + 40) / 2
            record(ShortArray(count) { pcm.getShort(start + 44 + it * 2) })
        }

        suspend fun feed(f: Fixture) {
            f.loading.await()
            assertEquals(0, starts)
            // Frame starts are 0, 32, ... 1696. Release four ms into that last frame.
            repeat(54) { i ->
                input.send(line.frame(i + 1, i * 32L))
                if (i == 0) ready.await()
            }
            yield()
            f.resume.countDown()
            for (i in 54 until 145) input.send(line.frame(i + 1, i * 32L))
            decoded.await()
            assertEquals(1, starts)
            assertEquals(1, f.mic.opens)
            assertEquals(0, (line.spoken - ids.toSet()).size * 32)
            assertEquals(0, (ids.count { it in line.spoken } - line.spoken.size) * 32)
        }
    }

    private fun Fixture.configure(trace: Trace, failure: Boolean) {
        delayLoad = true
        fail = failure
        setup.setLivePartials(false)
        original = ServerFirstRecognizer(platform)
        mic.scripted = trace.input.receiveAsFlow()
        val origin = checkNotNull(EndpointOrigin.of(SpeechEndpointUrl("http://127.0.0.1:8880")))
        grants = grants.with(VoiceEndpointGrant(origin, VoiceEndpointPayload.AUDIO_FOR_TRANSCRIPTION))
        onSamples = { check(!failure); trace.record(it) }
        network = {
            MockEngine { request ->
                check(failure)
                trace.server(request.body.toByteArray())
                respond("""{"text":"hello there"}""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
    }

    private fun exercise(offset: Int, failure: Boolean = false, local: Boolean = false) = runBlocking {
        for (host in listOf(false, true)) withTimeout(6000) {
            Fixture().use { f ->
                val trace = Trace(offset)
                f.configure(trace, failure)
                if (local) f.original = f.platform
                val set = with(ListenerFactoryTest()) { f.build(this@withTimeout, host, false) }
                if (!local) assertTrue(!set.bargeInByVoice)
                val listen = launch {
                    set.engines.ear.listen().collect {
                        if (it == VoiceEarEvent.ListeningStarted) {
                            trace.starts++
                            trace.ready.complete(Unit)
                        }
                    }
                }
                try { trace.feed(f) } finally { listen.cancelAndJoin(); set.release() }
            }
        }
    }

    @Test fun deviceTap() = exercise(-1, local = true)
    @Test fun deviceLoading() = exercise(-800, local = true)
    @Test fun tap() = exercise(-1)
    @Test fun loading() = exercise(-800)
    @Test fun serverTakesOver() = exercise(-1, failure = true)

    @Test fun releasesBeforeFirstPlatformOpen() = runBlocking {
        withTimeout(6000) {
            Fixture().use { f ->
                f.fail = true
                var released = false
                f.mic.scripted = flow { try { awaitCancellation() } finally { released = true } }
                f.original = object : LocalSpeechRecognizer by f.platform {
                    override fun open(request: LocalRecognitionRequest): ca.oculair.baken.data.voice.local.LocalRecognizerSession {
                        assertTrue(released)
                        return f.platform.open(request)
                    }
                }
                val set = with(ListenerFactoryTest()) { f.build(this@withTimeout, false, false) }
                val listen = launch { set.engines.ear.listen().collect {} }
                try { while (f.platform.requests.isEmpty()) yield() } finally { listen.cancelAndJoin(); set.release() }
            }
        }
    }
}
