package ca.oculair.baken.data.controller.node.iroh.lifecycle

/** Rejects stale frames and detects missed disconnects under the host lifecycle mutex. */
internal class ConnectionGeneration {
    private var current: Long? = null
    private var failedThrough = Long.MIN_VALUE
    private var reconnecting = false
    var disconnected = false

    fun failed(generation: Long? = current): Boolean {
        if (generation != null) failedThrough = maxOf(failedThrough, generation)
        if (generation != null && (current ?: generation) > generation) return false
        reconnecting = true
        return true
    }

    suspend fun advance(next: Long?, missedDisconnect: suspend () -> Unit): Boolean {
        if (next == null) return !disconnected
        val previous = current
        if (next <= failedThrough) return false
        if (previous != null && next < previous) return false
        disconnected = false
        current = next
        val advanced = previous != null && next > previous
        if (!reconnecting && advanced) missedDisconnect()
        reconnecting = false
        return true
    }
}
