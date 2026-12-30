package ca.oculair.baken.data.node.joinwriter.turn

internal class HolderTextSnapshots(private val clockMs: () -> Long, private val store: (String) -> Unit) {
    private var message: String? = null
    private var pending: String? = null
    private var length = 0
    private var storedLength = 0
    private var deadline = 0L

    fun offer(identity: String, json: String, textLength: Int) {
        if (message != identity) {
            flush()
            message = identity
            storedLength = 0
        }
        if (pending == null) deadline = clockMs() + INTERVAL_MS
        pending = json
        length = textLength
        if (length - storedLength >= GROWTH) flush() else flushDue()
    }

    fun waitMs(): Long? = pending?.let { (deadline - clockMs()).coerceAtLeast(0) }

    fun flushDue() {
        if (waitMs() == 0L) flush()
    }

    fun flush() {
        val snapshot = pending ?: return
        pending = null
        store(snapshot)
        storedLength = length
    }

    private companion object {
        const val INTERVAL_MS = 250L
        const val GROWTH = 1024
    }
}
