package com.letta.mobile.data.pairing.join

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/** Platform operations for a browser join listener and its streams. */
interface BrowserJoinTransport<Listener, Channel> {
    suspend fun listen(): Listener
    fun nodeId(listener: Listener): String?
    suspend fun accept(listener: Listener): Channel
    fun remote(channel: Channel): String?
    suspend fun send(channel: Channel, frame: String)
    fun poll(channel: Channel): String?
    fun connected(channel: Channel): Boolean
    fun closeChannel(channel: Channel)
    suspend fun closeListener(listener: Listener)
    fun errorMessage(error: Throwable, fallback: String): String
}

/** The browser cannot persist an identity and therefore cannot sign in by QR. */
class BrowserIdentityUnavailable : IllegalStateException("This browser cannot keep an identity")

/** Bind the platform transport to the shared join protocol. */
suspend fun <Listener, Channel> bindBrowserJoin(transport: BrowserJoinTransport<Listener, Channel>): JoinListener {
    val listener = runCatching { transport.listen() }.getOrElse { error ->
        val failure = when {
            error is CancellationException -> error
            transport.errorMessage(error, "").contains("no-identity") -> BrowserIdentityUnavailable()
            else -> IllegalStateException("Could not listen for sign-in: ${transport.errorMessage(error, "unknown error")}", error)
        }
        throw failure
    }
    val self = checkNotNull(transport.nodeId(listener)?.let(JoinNodeId::parse)) { "join listener has no node id" }
    return BrowserTransportListener(transport, listener, self)
}

private class BrowserTransportListener<Listener, Channel>(
    private val transport: BrowserJoinTransport<Listener, Channel>,
    private val listener: Listener,
    override val self: JoinNodeId,
) : JoinListener {
    override suspend fun accept(): JoinChannel {
        val channel = transport.accept(listener)
        val remote = checkNotNull(transport.remote(channel)?.let(JoinNodeId::parse)) { "join peer has no node id" }
        return BrowserTransportChannel(transport, channel, remote)
    }

    override suspend fun close() {
        runCatching { transport.closeListener(listener) }
    }
}

private class BrowserTransportChannel<Listener, Channel>(
    private val transport: BrowserJoinTransport<Listener, Channel>,
    private val channel: Channel,
    override val remote: JoinNodeId,
) : JoinChannel {
    override suspend fun send(frame: String) = transport.send(channel, frame)

    override suspend fun receive(): String? {
        while (true) {
            transport.poll(channel)?.let { return it }
            if (!transport.connected(channel)) return transport.poll(channel)
            delay(50.milliseconds)
        }
    }

    override suspend fun close() = transport.closeChannel(channel)
}

/** Untrusted user-agent hint shown by the approving device, never used for authentication. */
fun browserDisplayName(userAgent: String): String {
    val browser = BROWSERS.firstOrNull { (token, _) -> userAgent.contains(token) }?.second ?: "Browser"
    val os = SYSTEMS.firstOrNull { (token, _) -> userAgent.contains(token) }?.second
    return if (os == null) browser else "$browser on $os"
}

// More specific browser and OS tokens precede the generic ones they contain.
private val BROWSERS = listOf("Edg/" to "Edge", "OPR/" to "Opera", "Firefox/" to "Firefox", "Chrome/" to "Chrome", "Safari/" to "Safari")
private val SYSTEMS = listOf(
    "Android" to "Android", "iPhone" to "iPhone", "iPad" to "iPad", "Windows" to "Windows",
    "Mac OS X" to "macOS", "CrOS" to "ChromeOS", "Linux" to "Linux",
)
