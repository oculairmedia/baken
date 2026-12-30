package ca.oculair.baken.data.node.managed.turn

import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.node.carrier.readHolderFrame
import ca.oculair.baken.data.node.carrier.writeHolderFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface HolderTurnResult {
    data class Answer(val text: String) : HolderTurnResult
    data class Unknown(val reason: String) : HolderTurnResult
    data class Refused(val reason: String) : HolderTurnResult
}

internal class HolderTurns(
    private val timeoutMillis: Long = 120_000, private val placements: NoticePlacements = NoticePlacements(null),
) {
    private class Channel(val link: HolderLink) {
        val turn = Mutex()
    }

    private val channels = mutableMapOf<String, Channel>()

    fun connected(peer: String) = synchronized(channels) { peer in channels }

    fun selectedPath(peer: String): String? {
        val link = synchronized(channels) { channels[peer]?.link }
        return link?.selectedPath()
    }

    suspend fun serve(link: HolderLink) {
        val channel = Channel(link)
        synchronized(channels) { channels.put(link.peer, channel) }?.link?.close()
        try {
            link.awaitClosed()
        } finally {
            synchronized(channels) { channels.remove(link.peer, channel) }
            link.close()
        }
    }

    suspend fun ask(
        peer: String, request: HolderTurnFrame.Request, accepted: () -> Unit = {}, current: suspend () -> Boolean = { true },
    ): HolderTurnResult {
        val channel = synchronized(channels) { channels[peer] } ?: return refused("holder not connected")
        if (request.clientMessageId != null) {
            return withTimeoutOrNull(timeoutMillis) { exchange(channel.link, request, current, accepted) }
                ?: HolderTurnResult.Unknown("timed out, outcome unknown")
        }
        if (!channel.turn.tryLock()) return refused("busy")
        return try {
            withTimeoutOrNull(timeoutMillis) { exchange(channel.link, request, current, accepted) }
                ?: HolderTurnResult.Unknown("timed out, outcome unknown")
        } finally {
            channel.turn.unlock()
        }
    }

    private suspend fun permission(
        peer: String, request: HolderTurnFrame.Request, current: suspend () -> Boolean,
    ): HolderTurnResult.Refused? {
        if (!current()) return refused("moving; not sent")
        val key = ca.oculair.baken.data.node.carrier.turn.HolderRecordKey(request.agent, request.conversation, request.epoch)
        return if (placements.grant(peer, key)) null else refused("server storage; not sent")
    }

    private suspend fun exchange(
        link: HolderLink, request: HolderTurnFrame.Request, current: suspend () -> Boolean, accepted: () -> Unit,
    ): HolderTurnResult {
        var sending = false
        return try {
            link.turn { stream ->
                permission(link.peer, request, current)?.let { return@turn it }
                sending = true
                stream.writeHolderFrame(request)
                stream.finish()
                if (request.clientMessageId == null) collectHolderAnswer(request.id, accepted, false, stream::readHolderFrame)
                else readChatReply(request, accepted, stream::readHolderFrame)
            }
        } catch (cancelled: CancellationException) {
            if (request.clientMessageId == null) link.close()
            throw cancelled
        } catch (_: InvalidHolderAnswer) {
            if (request.clientMessageId == null) link.close()
            refused("invalid holder answer")
        } catch (failure: DeviceJoinWireFailure) {
            if (request.clientMessageId == null) link.close()
            if (failure.oversized || failure.malformed) refused("invalid holder answer") else lost(sending)
        } catch (_: Exception) {
            ca.oculair.baken.util.Telemetry.event("HolderTurns", "exchange.failed", level = ca.oculair.baken.util.Telemetry.Level.WARN)
            if (request.clientMessageId == null) link.close()
            lost(sending)
        }
    }
}

private fun refused(reason: String) = HolderTurnResult.Refused(reason)

private fun lost(sending: Boolean) =
    if (sending) HolderTurnResult.Unknown("connection lost, outcome unknown") else refused("holder not connected")

private fun validateChatReply(valid: Boolean) {
    if (!valid) throw InvalidHolderAnswer()
}

private suspend fun readChatReply(
    request: HolderTurnFrame.Request, accepted: () -> Unit, read: suspend () -> HolderTurnFrame?,
): HolderTurnResult {
    val reply = read() ?: throw DeviceJoinWireFailure()
    validateChatReply(reply.id == request.id && read() == null)
    return when (reply) {
        is HolderTurnFrame.Accepted -> HolderTurnResult.Answer("").also { accepted() }
        is HolderTurnFrame.Refused -> refused(reply.reason)
        is HolderTurnFrame.Failed -> HolderTurnResult.Unknown(reply.reason)
        else -> throw InvalidHolderAnswer()
    }
}
