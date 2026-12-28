package ca.oculair.baken.data.node.core.device

import ca.oculair.baken.data.node.carrier.DeviceJoinChannel

/** Serializes ownership and lifecycle callbacks, but never holds the monitor across a suspension. */
internal class ServerJoinSession(
    private val owners: MutableMap<String, ServerJoinSession>,
    private val wire: DeviceJoinChannel,
    private val onActive: () -> Unit,
    private val onClose: () -> Unit,
) {
    private val shell = wire.peer
    private var active = false

    fun claim(): Unit = synchronized(owners) {
        val previous = owners.put(shell, this)
        if (previous != null) previous.supersede()
    }

    fun activate(): Unit = synchronized(owners) {
        if (owners[shell] !== this) throw JoinDenied("PENDING")
        active = true
        onActive()
    }

    fun release(): Unit = synchronized(owners) {
        if (owners.remove(shell, this)) onClose()
        Unit
    }

    private fun supersede() {
        try { wire.close() } finally { if (active) onClose() }
    }

}

internal class JoinSessionOwner {
    private val sessions = mutableMapOf<String, ServerJoinSession>()

    fun session(wire: DeviceJoinChannel, onActive: () -> Unit, onClose: () -> Unit): ServerJoinSession =
        ServerJoinSession(sessions, wire, onActive, onClose)
}
