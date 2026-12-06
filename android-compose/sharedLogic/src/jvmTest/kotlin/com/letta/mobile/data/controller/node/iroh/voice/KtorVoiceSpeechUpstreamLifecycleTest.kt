package com.letta.mobile.data.controller.node.iroh.voice

import com.letta.mobile.data.controller.node.iroh.voice.upstream.KtorVoiceSpeechUpstream
import com.letta.mobile.data.controller.node.iroh.voice.upstream.VoiceUpstreamTarget
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class KtorVoiceSpeechUpstreamLifecycleTest {
    private val target = VoiceUpstreamTarget("https://speech.example", null)

    @Test
    fun shutdownCancelsTheInFlightRequestAndRejectsLaterRequests(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        var opened = 0
        val upstream = KtorVoiceSpeechUpstream(openClient = { url, _ ->
            assertEquals(target.baseUrl, url)
            opened++
            client
        })
        try {
            withTimeout(5.seconds) {
                val pending = async { upstream.models(target) }
                entered.await()
                upstream.close()
                assertFailsWith<CancellationException> { pending.await() }
                assertFailsWith<CancellationException> { upstream.models(target) }
                assertEquals(1, opened)
                client.coroutineContext.job.join()
            }
        } finally {
            upstream.close()
            client.close()
        }
    }

    @Test
    fun shutdownDuringClientCreationClosesTheClientWithoutSending(): Unit = runBlocking {
        val client = HttpClient(MockEngine) { engine { addHandler { error("Request sent after shutdown") } } }
        lateinit var upstream: KtorVoiceSpeechUpstream
        upstream = KtorVoiceSpeechUpstream(openClient = { _, _ ->
            upstream.close()
            client
        })
        try {
            assertFailsWith<CancellationException> { upstream.models(target) }
            withTimeout(5.seconds) { client.coroutineContext.job.join() }
        } finally {
            upstream.close()
            client.close()
        }
    }

    @Test
    fun completedRequestsReleaseTheirClientsBeforeShutdown(): Unit = runBlocking {
        val client = HttpClient(MockEngine) { engine { addHandler { respond("""{"data":[{"id":"model"}]}""") } } }
        val upstream = KtorVoiceSpeechUpstream(openClient = { _, _ -> client })
        try {
            assertEquals(listOf("model"), upstream.models(target))
            withTimeout(5.seconds) { client.coroutineContext.job.join() }
            upstream.close()
            assertFailsWith<CancellationException> { upstream.models(target) }
        } finally {
            upstream.close()
            client.close()
        }
    }
}
