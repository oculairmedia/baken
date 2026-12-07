package com.letta.mobile.data.transport.http

import dev.nucleusframework.nativeproxy.NativeProxy
import dev.nucleusframework.nativessl.NativeTrustManager
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.CIOEngineConfig
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URISyntaxException

/**
 * Every JVM Ktor client's networking (desktop, the Iroh wrapper, the CLIs): the CIO engine trusting
 * the operating system's certificate store on top of the JVM's own (Nucleus native SSL: enterprise
 * roots, MDM profiles, TLS-inspection proxies), and, for a client bound to one [target] server, the
 * proxy the operating system names for that server (Nucleus native proxy, PAC and WPAD included).
 *
 * CIO takes one proxy per client and speaks HTTP proxies only, so a client without a target, or
 * whose target the operating system sends direct (loopback always is) or through SOCKS only,
 * connects directly. Android never reaches this factory.
 */
object JvmHttpClients {
    /**
     * A CIO client with the operating system's trust and, for [target] (an http, https, ws or wss
     * URL), its proxy; [configure] adds the rest.
     */
    fun create(target: String? = null, configure: HttpClientConfig<CIOEngineConfig>.() -> Unit = {}): HttpClient =
        HttpClient(engineFactory(target), configure)

    /** A target-bound engine factory for APIs that build and own their own HTTP client. */
    fun engineFactory(target: String?): HttpClientEngineFactory<CIOEngineConfig> =
        engineFactory(target) { NativeProxy.javaProxiesFor(it) }

    internal fun engineFactory(
        target: String?,
        resolve: (URI) -> List<Proxy>,
    ): HttpClientEngineFactory<CIOEngineConfig> = object : HttpClientEngineFactory<CIOEngineConfig> {
        override fun create(block: CIOEngineConfig.() -> Unit) = CIO.create {
            https {
                trustManager = try {
                    NativeTrustManager.trustManager
                } catch (_: LinkageError) {
                    null
                }
            }
            target?.let { osProxyFor(it, resolve) }?.let { proxy = it }
            block()
        }
    }

    /**
     * Makes the operating system's proxy the JVM-wide `ProxySelector`, so JDK connections
     * (`java.net.http`, `HttpURLConnection`) follow it, PAC and WPAD included, and keep following
     * its changes; the selector that was default stays the fallback. False where the platform has
     * no backend or its native library cannot be linked (then the JVM default stays).
     */
    fun installOsProxy(): Boolean = try {
        NativeProxy.install()
    } catch (_: LinkageError) {
        false
    }

    /**
     * The HTTP proxy the operating system names for [target], or null for a direct connection: the
     * first of [resolve]'s answers that CIO can use (HTTP or direct), SOCKS ones skipped. A native
     * library that cannot be linked means a direct connection.
     */
    internal fun osProxyFor(target: String, resolve: (URI) -> List<Proxy> = { NativeProxy.javaProxiesFor(it) }): Proxy? {
        val query = proxyQueryFor(target) ?: return null
        val answers = try {
            resolve(query)
        } catch (_: LinkageError) {
            return null
        }
        return answers.firstOrNull { it.type() != Proxy.Type.SOCKS }?.takeIf { it.type() == Proxy.Type.HTTP }
    }

    /** A proxy-bound route cannot use transports that require a directly pinned destination. */
    internal fun hasConfiguredProxy(target: String): Boolean {
        val uri = proxyQueryFor(target) ?: return true
        val native = try {
            NativeProxy.javaProxiesFor(uri)
        } catch (_: LinkageError) {
            emptyList()
        }
        val global = ProxySelector.getDefault()?.select(URI(target)).orEmpty()
        return sequenceOf(native, global).any { routes -> routes.firstOrNull()?.type()?.let { it != Proxy.Type.DIRECT } == true }
    }

    /** [target] as the scheme, host and port a proxy lookup needs (ws as http, wss as https); null when it is not an HTTP URL. */
    private fun proxyQueryFor(target: String): URI? {
        val uri = try {
            URI(target)
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = when (uri.scheme?.lowercase()) {
            "http", "ws" -> "http"
            "https", "wss" -> "https"
            else -> null
        }
        val host = uri.host
        return if (scheme == null || host == null) null else URI(scheme, null, host, uri.port, "/", null, null)
    }
}
