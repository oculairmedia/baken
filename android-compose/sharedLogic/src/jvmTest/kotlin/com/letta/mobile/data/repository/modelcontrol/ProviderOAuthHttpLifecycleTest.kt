package com.letta.mobile.data.repository.modelcontrol

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ProviderOAuthHttpLifecycleTest {
    @Test
    fun cancellationDuringOffThreadClientAcquisitionClosesTheClientWithoutPosting(): Unit = runBlocking {
        val caller = Thread.currentThread()
        val acquiring = CompletableDeferred<Thread>()
        val releaseAcquisition = CountDownLatch(1)
        val url = "https://provider.example/token"
        val client = HttpClient(MockEngine) {
            engine { addHandler { error("A cancelled sign-in must not post its token request") } }
        }

        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val oauth = platformProviderOAuthHttp(dispatcher) { target, _ ->
                assertEquals(url, target)
                acquiring.complete(Thread.currentThread())
                check(releaseAcquisition.await(5, TimeUnit.SECONDS)) { "Client acquisition was never released" }
                client
            }
            val posting = launch { oauth.post(url, OAuthRequestBody.Form(emptyMap())) }
            try {
                withTimeout(5.seconds) {
                    assertNotSame(caller, acquiring.await())
                    posting.cancel()
                    releaseAcquisition.countDown()
                    posting.cancelAndJoin()
                    client.coroutineContext.job.join()
                }
            } finally {
                releaseAcquisition.countDown()
                client.close()
            }
        }
    }
}
