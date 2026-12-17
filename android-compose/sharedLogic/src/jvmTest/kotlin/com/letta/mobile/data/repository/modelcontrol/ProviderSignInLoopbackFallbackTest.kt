package com.letta.mobile.data.repository.modelcontrol

import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * When the loopback return cannot bind (another app holds the registered port), Claude sign-in falls
 * back to pasting the code instead of failing with only Retry, which would bind the same port again.
 */
class ProviderSignInLoopbackFallbackTest {
    @Test
    fun aBusyCallbackPortFallsBackToPastingTheCode() = runBlocking {
        val port = java.net.URI(CLAUDE_CALLBACK).port
        val held = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val invoker = RecordingInvoker { method, _ ->
                when (method) {
                    "provider.list" -> ProviderSignInFixtures.providerList
                    "model.list" -> ProviderControlFixtures.modelList
                    else -> null
                }
            }
            val providers = ProviderConnectionRepository(invoker)
            val http = checkNotNull(defaultProviderOAuthHttp()) { "the JVM has a default sign-in client" }
            val controller = ProviderSignInController(scope, http, providers, ModelCatalogRepository(invoker), { 0L })
            controller.start(providers.refresh().single { it.id == "anthropic-oauth" })
            val state = withTimeout(10_000) {
                controller.state.first { it is ProviderSignInState.AwaitingCode || it is ProviderSignInState.Failed }
            }
            val awaiting = assertIs<ProviderSignInState.AwaitingCode>(state, "a busy port keeps the paste path")
            assertTrue(awaiting.authorizeUrl.startsWith("https://claude.ai/"), awaiting.authorizeUrl)
        } finally {
            scope.cancel()
            held.close()
        }
    }
}
