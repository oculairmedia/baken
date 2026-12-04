package com.letta.mobile.data.transport.http

import dev.nucleusframework.nativessl.NativeTrustManager
import io.ktor.client.engine.cio.CIOEngineConfig
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The shared JVM client factory: the operating system's trust on every client, its proxy for a known target. */
class JvmHttpClientsTest {
    private val corporate = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.corp", 3128))
    private val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("socks.corp", 1080))

    @Test
    fun everyClientTrustsTheOperatingSystemStore() {
        JvmHttpClients.create().use { client ->
            val config = client.engine.config as CIOEngineConfig
            assertSame(NativeTrustManager.trustManager, config.https.trustManager)
            assertNull(config.proxy, "a client without a target connects directly")
        }
    }

    @Test
    fun webSocketTargetsResolveAsTheirHttpScheme() {
        val asked = mutableListOf<URI>()
        val resolve = { uri: URI -> listOf(corporate).also { asked += uri } }

        assertEquals(corporate, JvmHttpClients.osProxyFor("wss://server.example:8443/ws?token=secret", resolve))
        assertEquals(corporate, JvmHttpClients.osProxyFor("ws://server.example/ws", resolve))

        assertEquals(
            listOf(URI("https://server.example:8443/"), URI("http://server.example/")),
            asked, "no path or query reaches the resolver",
        )
    }

    @Test
    fun aDirectAnswerOrOnlySocksMeansNoProxy() {
        assertNull(JvmHttpClients.osProxyFor("https://intranet.example", { listOf(Proxy.NO_PROXY, corporate) }))
        assertNull(JvmHttpClients.osProxyFor("https://intranet.example", { listOf(socks) }))
        assertEquals(corporate, JvmHttpClients.osProxyFor("https://intranet.example", { listOf(socks, corporate) }))
    }

    @Test
    fun aTargetThatIsNotAnHttpUrlGetsNoProxy() {
        val never = { _: URI -> error("not resolved") }
        assertNull(JvmHttpClients.osProxyFor("iroh://node-id", never))
        assertNull(JvmHttpClients.osProxyFor("not a url", never))
        assertNull(JvmHttpClients.osProxyFor("https:///no-host", never))
    }

    @Test
    fun aClientForATargetUsesTheProxyTheOperatingSystemNames() {
        // Loopback always bypasses the OS proxy.
        JvmHttpClients.create("http://127.0.0.1:8283").use { client ->
            assertNull((client.engine.config as CIOEngineConfig).proxy)
        }
    }
}
