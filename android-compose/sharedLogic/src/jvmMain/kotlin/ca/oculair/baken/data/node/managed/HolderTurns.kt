package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.node.carrier.DeviceJoinWireFailure
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.iroh.HolderLink
import ca.oculair.baken.data.node.carrier.readHolderFrame
import ca.oculair.baken.data.node.carrier.writeHolderFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface HolderTurnResult {
    data class Answer(val text: String) : HolderTurnResult
    data class Refused(val reason: String) : HolderTurnResult
}

internal class HolderTurns(private val timeoutMillis: Long = 120_000) {
    private class Channel(val link: HolderLink) {
        val turn = Mutex()
    }

    private val channels = mutableMapOf<String, Channel>()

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

    suspend fun ask(peer: String, request: HolderTurnFrame.Request): HolderTurnResult {
        val channel = synchronized(channels) { channels[peer] } ?: return refused("holder not connected")
        if (!channel.turn.tryLock()) return refused("busy")
        return try {
            withTimeoutOrNull(timeoutMillis) { exchange(channel.link, request) }
                ?: refused("timed out, outcome unknown")
        } finally {
            channel.turn.unlock()
        }
    }

    private suspend fun exchange(link: HolderLink, request: HolderTurnFrame.Request): HolderTurnResult {
        var sending = false
        return try {
            link.turn { stream ->
                sending = true
                stream.writeHolderFrame(request)
                stream.finish()
                collectHolderAnswer(request.id, stream::readHolderFrame)
            }
        } catch (cancelled: CancellationException) {
            link.close()
            throw cancelled
        } catch (_: InvalidHolderAnswer) {
            link.close()
            refused("invalid holder answer")
        } catch (failure: DeviceJoinWireFailure) {
            link.close()
            if (failure.oversized || failure.malformed) refused("invalid holder answer") else lost(sending)
        } catch (_: Exception) {
            link.close()
            lost(sending)
        }
    }
}

private class InvalidHolderAnswer : IllegalArgumentException()

internal suspend fun collectHolderAnswer(id: RequestId, read: suspend () -> HolderTurnFrame?): HolderTurnResult {
    var accepted = false
    var bytes = 0
    val answer = StringBuilder()
    while (true) {
        val frame = read() ?: throw DeviceJoinWireFailure()
        if (frame.id != id) throw InvalidHolderAnswer()
        val terminal = when (frame) {
            is HolderTurnFrame.Accepted -> {
                if (accepted) throw InvalidHolderAnswer()
                accepted = true
                null
            }
            is HolderTurnFrame.Answer -> {
                bytes += frame.text.encodeToByteArray().size
                if (!accepted || bytes > 262_144) throw InvalidHolderAnswer()
                answer.append(frame.text)
                null
            }
            is HolderTurnFrame.Completed -> {
                if (!accepted) throw InvalidHolderAnswer()
                HolderTurnResult.Answer(answer.toString())
            }
            is HolderTurnFrame.Refused -> refused(frame.reason)
            is HolderTurnFrame.Failed -> refused(frame.reason)
            is HolderTurnFrame.Request -> throw InvalidHolderAnswer()
        }
        if (terminal != null) {
            if (read() != null) throw InvalidHolderAnswer()
            return terminal
        }
    }
}

private fun refused(reason: String) = HolderTurnResult.Refused(reason)

private fun lost(sending: Boolean) = refused(if (sending) "connection lost, outcome unknown" else "holder not connected")
