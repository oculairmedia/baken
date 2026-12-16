package com.letta.mobile.data.repository.modelcontrol

import io.ktor.http.parseQueryString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

private const val CALLBACK_PATH = "/letta/openrouter/callback"
private const val POLL_MS = 250
private const val READ_MS = 1500
private const val MAX_REQUEST = 8192
private const val NONCE_BYTES = 24

/** Bind before publishing the URL. Each browser return belongs to exactly one PKCE attempt. */
internal actual suspend fun awaitOAuthReturn(expectedState: String?, onReady: (String) -> Unit): String? = try {
    val address = InetAddress.getByName("127.0.0.1")
    val fixed = expectedState?.let { java.net.URI(CLAUDE_CALLBACK) }
    var listener: ServerSocket? = null
    try {
        withContext(Dispatchers.IO) { listener = ServerSocket(fixed?.port ?: 0, 4, address) }
        val server = checkNotNull(listener)
        val uri = fixed ?: java.net.URI("http://127.0.0.1:${server.localPort}$CALLBACK_PATH/${Pkce.token(secureRandomBytes(NONCE_BYTES))}")
        onReady(uri.toString())
        withContext(Dispatchers.IO) { server.receiveCode(uri, expectedState) }
    } finally {
        listener?.close()
    }
} catch (_: IOException) {
    null
}

private suspend fun ServerSocket.receiveCode(uri: java.net.URI, expectedState: String?): String? {
    soTimeout = POLL_MS
    while (currentCoroutineContext().isActive) {
        val peer = try {
            accept()
        } catch (_: SocketTimeoutException) {
            continue
        }
        val code = try {
            peer.use { it.readReturn(uri, expectedState) }
        } catch (_: IOException) {
            null
        }
        if (code != null) return code
    }
    return null
}

private fun Socket.readReturn(uri: java.net.URI, expectedState: String?): String? {
    soTimeout = READ_MS
    val input = getInputStream().buffered()
    val request = StringBuilder()
    while (request.length < MAX_REQUEST) {
        val byte = input.read()
        if (byte < 0) return null
        request.append(byte.toChar())
        if (request.endsWith("\r\n\r\n")) break
    }
    val code = parseReturn(request.toString(), uri, expectedState)
    val status = if (code == null) "400 Bad Request" else "200 OK"
    val text = if (code == null) "Invalid sign-in request." else "Code received. Return to the app to finish signing in."
    val response = "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store\r\n" +
        "Referrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'none'\r\nConnection: close\r\n\r\n$text"
    getOutputStream().write(response.encodeToByteArray())
    return code
}

private fun parseReturn(request: String, uri: java.net.URI, expectedState: String?): String? {
    if (!request.endsWith("\r\n\r\n")) return null
    val lines = request.split("\r\n")
    val host = lines.singleOrNull { it.startsWith("Host:", ignoreCase = true) }
    if (host?.substringAfter(':')?.trim() != uri.authority) return null
    return parseTarget(lines.first(), uri.path, expectedState)
}

private fun parseTarget(line: String, path: String, expectedState: String?): String? {
    val first = line.split(' ')
    if (first.size != 3 || first.first() != "GET") return null
    val target = first[1]
    if (!target.startsWith("$path?")) return null
    val params = runCatching { parseQueryString(target.substringAfter('?')) }.getOrNull()
    if (params?.getAll("state") != expectedState?.let(::listOf)) return null
    return params?.getAll("code")?.singleOrNull()?.takeIf { it.isNotBlank() }
}
