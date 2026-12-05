package com.letta.mobile.data.pairing.join

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException

/**
 * An in-process join transport: browsers [listen] under their NodeId, a host [dialer] reaches them. Each
 * dial gives two connected [JoinChannel] ends whose [JoinChannel.remote] is the other side's id, as the Iroh
 * handshake would prove it.
 */
class InMemoryJoinNetwork {
    private val listeners = mutableMapOf<JoinNodeId, Channel<JoinChannel>>()

    /** Browser ids that answer a dial as some other id (a swapped or relayed browser). */
    val impostors = mutableMapOf<JoinNodeId, JoinNodeId>()

    fun listen(self: JoinNodeId): JoinListener {
        val accepted = Channel<JoinChannel>(Channel.UNLIMITED)
        listeners[self] = accepted
        return object : JoinListener {
            override val self: JoinNodeId = self

            override suspend fun accept(): JoinChannel = accepted.receive()

            override suspend fun close() {
                listeners.remove(self)
                accepted.close()
            }
        }
    }

    fun dialer(host: JoinNodeId): JoinDialer = JoinDialer { browser ->
        val listener = listeners[browser] ?: error("no browser listening as $browser")
        val answeredAs = impostors[browser] ?: browser
        val toBrowser = Channel<String>(Channel.UNLIMITED)
        val toHost = Channel<String>(Channel.UNLIMITED)
        listener.send(End(host, inbox = toBrowser, outbox = toHost))
        End(answeredAs, inbox = toHost, outbox = toBrowser)
    }

    private class End(
        override val remote: JoinNodeId,
        private val inbox: Channel<String>,
        private val outbox: Channel<String>,
    ) : JoinChannel {
        override suspend fun send(frame: String) {
            require(frame.encodeToByteArray().size <= JOIN_MAX_FRAME_BYTES) { "join frame too large" }
            outbox.send(frame)
        }

        override suspend fun receive(): String? = try {
            inbox.receive()
        } catch (_: ClosedReceiveChannelException) {
            null
        }

        override suspend fun close() {
            outbox.close()
            inbox.close()
        }
    }
}
