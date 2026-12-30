package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

internal class JoinedTurnInbox(runtime: AppServerRuntimeScope) : AutoCloseable {
    private val frames = Channel<AppServerReceivedFrame>(1)
    val socket = JoinedSocket(
        connected = { source, ws -> source.socket = ws; ws.request(1) },
        receive = { source, received ->
            if (received.frame.runtime?.copy(actingUserId = null) != runtime) source.socket?.request(1)
            else frames.trySend(received)
        },
        lost = { frames.close() },
        sendReady = {},
        demandOnReceive = false,
    )

    suspend fun next(): ChannelResult<AppServerReceivedFrame> = frames.receiveCatching().also(::advance)

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun nextBefore(wait: Long): ChannelResult<AppServerReceivedFrame>? =
        select<ChannelResult<AppServerReceivedFrame>?> {
            frames.onReceiveCatching { it.also(::advance) }
            onTimeout(wait) { null }
        }

    // Only ask for another frame after dequeueing this one, keeping disk stalls off the socket callback.
    private fun advance(result: ChannelResult<AppServerReceivedFrame>) {
        if (result.isSuccess) socket.socket?.request(1)
    }

    override fun close() = frames.cancel()
}

internal suspend fun JoinedTurnInbox.nextRecorded(recording: JoinedRecordTurn):
    ChannelResult<AppServerReceivedFrame> {
    while (true) {
        recording.flushDue()
        val wait = recording.waitMs() ?: return next()
        nextBefore(wait)?.let { return it }
    }
}
