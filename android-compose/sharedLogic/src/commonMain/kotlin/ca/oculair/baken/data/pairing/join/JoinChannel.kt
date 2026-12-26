package ca.oculair.baken.data.pairing.join

/**
 * One join conversation between a host and a browser: a few small text frames ([JoinFrame]) both ways
 * on one stream. The transport (Iroh on [JOIN_ALPN]) proves who the other side is; [remote] is that
 * proven NodeId, never a value read from a frame.
 */
interface JoinChannel {
    val remote: JoinNodeId

    suspend fun send(frame: String)

    /** The next frame, or null once the other side has closed the stream or the connection. */
    suspend fun receive(): String?

    /** Ends the conversation; safe to call more than once. */
    suspend fun close()
}

/** The host's side: dials a browser that is showing its join QR. Relay only; a browser has no direct address. */
fun interface JoinDialer {
    /** Throws when the browser cannot be reached (closed tab, expired QR, relay down). */
    suspend fun dial(browser: JoinNodeId): JoinChannel
}

/** The browser's side while its QR is on screen: bound with its persistent identity, waiting to be dialled. */
interface JoinListener {
    /** The NodeId the QR carries: the browser's persistent identity. */
    val self: JoinNodeId

    /** The next host that dials in. Throws once [close] ran. */
    suspend fun accept(): JoinChannel

    /**
     * Stops listening. Call it before the browser dials the App Server with the same identity: the relay
     * keeps one connection per NodeId.
     */
    suspend fun close()
}

/** The join protocol's ALPN. Must equal `JOIN_ALPN` in native/iroh-wasm/src/join.rs. */
internal val JOIN_ALPN: ByteArray get() = "meridian/join/1".encodeToByteArray()

/** Join frames are a few hundred bytes. Must equal `JOIN_MAX_FRAME_BYTES` in native/iroh-wasm/src/join.rs. */
internal const val JOIN_MAX_FRAME_BYTES: Int = 4 * 1024
