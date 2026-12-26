package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.controller.node.iroh.errors.AdminRpcClientError
import ca.oculair.baken.data.transport.http.platformCioHttpClient
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.readUtf8AtMost
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal data class AdminProxyResponse(
    val statusCode: Int,
    val body: JsonElement,
)

internal data class AdminProxyTransportResponse(
    val statusCode: Int,
    val bodyText: String,
)

internal fun interface AdminProxyTransport {
    fun execute(method: String, url: String, body: String?): AdminProxyTransportResponse
}

internal class AdminProxyRequest private constructor(
    private val segments: List<String>,
    private val queryParams: List<Pair<String, String>>,
) {
    fun url(baseUrl: String): String {
        val path = segments.joinToString(separator = "/", prefix = "/") { encode(it) }
        val query = queryParams.joinToString(separator = "&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }
        return baseUrl.trimEnd('/') + path + query.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
    }

    class Builder {
        private val segments = mutableListOf<String>()
        private val queryParams = mutableListOf<Pair<String, String>>()

        fun segment(value: String) = apply { segments += value }
        fun segments(vararg values: String) = apply { segments += values }
        fun query(key: String, value: String?) = apply {
            if (value != null) queryParams += key to value
        }
        fun build(): AdminProxyRequest = AdminProxyRequest(segments.toList(), queryParams.toList())
    }

    companion object {
        fun path(vararg segments: String): AdminProxyRequest = Builder().segments(*segments).build()

        private fun encode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
    }
}

internal class AdminProxyClient(
    adminBaseUrl: String,
    private val transport: AdminProxyTransport = defaultTransportFactory(),
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {
    private val baseUrl = adminBaseUrl.trimEnd('/')

    companion object {
        internal var defaultTransportFactory: () -> AdminProxyTransport = { HttpUrlConnectionAdminProxyTransport() }
    }

    fun get(request: AdminProxyRequest): JsonElement = execute("GET", request)
    fun post(request: AdminProxyRequest, body: String = "{}"): JsonElement = execute("POST", request, body)
    fun put(request: AdminProxyRequest, body: String): JsonElement = execute("PUT", request, body)
    fun patch(request: AdminProxyRequest, body: String): JsonElement = execute("PATCH", request, body)
    fun delete(request: AdminProxyRequest): JsonElement = execute("DELETE", request)

    fun execute(method: String, request: AdminProxyRequest, body: String? = null): JsonElement =
        response(method, request, body).body

    fun response(method: String, request: AdminProxyRequest, body: String? = null): AdminProxyResponse {
        val url = request.url(baseUrl)
        val startMs = System.currentTimeMillis()
        return try {
            val response = transport.execute(method, url, body)
            Telemetry.event(
                "AdminRpc",
                "proxy.$method",
                "url" attr url,
                "code" attr response.statusCode,
                "ms" attr (System.currentTimeMillis() - startMs),
            )
            if (response.statusCode !in 200..299) {
                // Status only: the upstream body can quote host paths or internal detail.
                adminError("HTTP ${response.statusCode}")
            }
            AdminProxyResponse(response.statusCode, json.parseToJsonElement(response.bodyText))
        } catch (e: AdminRpcClientError) {
            throw e
        } catch (e: Exception) {
            Telemetry.event("AdminRpc", "proxy.failed", "url" attr url, "error" attr (e.message ?: ""))
            throw e
        }
    }
}

/**
 * Bodies are read up to [maxBodyBytes]; a larger success body fails the call with an
 * [IOException] instead of being buffered whole. The default is the largest admin_rpc response
 * the Iroh frame codec can carry back to a client.
 */
internal class HttpUrlConnectionAdminProxyTransport(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 15_000,
    private val maxBodyBytes: Int = IrohFrameCodec.DEFAULT_MAX_REASSEMBLED_BYTES,
) : AdminProxyTransport {
    override fun execute(method: String, url: String, body: String?): AdminProxyTransportResponse {
        // HttpURLConnection hard-rejects PATCH (ProtocolException "Invalid HTTP
        // method: PATCH") and reflection is sealed on modern JDKs — this broke
        // admin_rpc agent.update (drawer model switch). Route PATCH through the
        // ktor CIO engine instead; other methods keep the proven URLConnection
        // path unchanged.
        if (method == "PATCH") return executePatchViaKtor(url, body)
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                OutputStreamWriter(connection.outputStream).use { it.write(body) }
            }

            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            AdminProxyTransportResponse(statusCode, readProxyBody(stream, statusCode))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A success body past [maxBodyBytes] throws, since a cut JSON body cannot be parsed. An error body
     * is never forwarded (the client sees only its status), so it is cut to [MAX_ERROR_BODY_BYTES] instead.
     */
    private fun readProxyBody(stream: InputStream?, statusCode: Int): String {
        if (stream == null) return "{\"error\":\"HTTP $statusCode\"}"
        if (statusCode !in 200..299) return stream.use { it.readUtf8AtMost(MAX_ERROR_BODY_BYTES).text }
        val read = stream.use { it.readUtf8AtMost(maxBodyBytes) }
        // The caller's proxy.failed event names the url.
        if (read.truncated) throw IOException("Admin proxy response exceeded $maxBodyBytes bytes")
        return read.text
    }

    /** PATCH via ktor CIO (HttpURLConnection cannot send PATCH on any JDK). */
    private fun executePatchViaKtor(url: String, body: String?): AdminProxyTransportResponse =
        kotlinx.coroutines.runBlocking {
            platformCioHttpClient(url).use { client ->
                // prepareRequest + execute streams the body; request() would save all of it first.
                client.prepareRequest(url) {
                    this.method = io.ktor.http.HttpMethod.Patch
                    header(io.ktor.http.HttpHeaders.ContentType, "application/json")
                    header(io.ktor.http.HttpHeaders.Accept, "application/json")
                    setBody(body ?: "{}")
                }.execute { response ->
                    val statusCode = response.status.value
                    val bodyText = withContext(Dispatchers.IO) {
                        readProxyBody(response.bodyAsChannel().toInputStream(), statusCode)
                    }
                    AdminProxyTransportResponse(statusCode, bodyText)
                }
            }
        }
}

private const val MAX_ERROR_BODY_BYTES = 64 * 1024

internal fun adminProxyRequest(vararg segments: String): AdminProxyRequest.Builder =
    AdminProxyRequest.Builder().segments(*segments)
