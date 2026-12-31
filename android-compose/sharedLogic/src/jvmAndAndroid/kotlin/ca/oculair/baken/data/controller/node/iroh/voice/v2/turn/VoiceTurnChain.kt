package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import kotlinx.coroutines.channels.Channel

/** Keep the old terminal provisional until the socket resolves all in-flight correction requests. */
internal class VoiceTurnChain(initial: OwnTurn) {
    val changes = Channel<Unit>(Channel.CONFLATED)
    val replies = Channel<VoiceReply>(Channel.UNLIMITED)
    private val pending = mutableMapOf<String, OwnTurn>()
    private val accepted = mutableListOf(initial)
    private val mappings = mutableMapOf<String, List<String>>()
    private var terminal: VoiceReply.Finished? = null
    private var closed = false

    @Synchronized fun expect(request: String, message: String): Boolean {
        if (closed) return false
        pending[request] = OwnTurn(request, message)
        return true
    }

    @Synchronized fun failed(request: String) {
        pending.remove(request)
        finishIfReady()
    }

    @Synchronized fun receive(frame: AppServerInboundFrame, read: (AppServerInboundFrame) -> VoiceReply?): Boolean {
        if (frame is AppServerInboundFrame.InputAccepted) acknowledge(frame)
        if (frame is AppServerInboundFrame.UpdateLoopStatus) mappings.putAll(frame.loopStatus.clientMessageIdsByRunId)
        val current = accepted.last()
        accepted.dropLast(1).forEach { it.claims(frame) }
        val reply = when {
            current.wasCancelledBy(frame) -> VoiceReply.Finished(true)
            current.claims(frame) -> read(frame)
            else -> null
        }
        when (reply) {
            is VoiceReply.Text -> replies.trySend(reply)
            is VoiceReply.Finished -> terminal = reply
            null -> Unit
        }
        finishIfReady()
        changes.trySend(Unit)
        return current.started && !closed
    }

    private fun acknowledge(frame: AppServerInboundFrame.InputAccepted) {
        val next = pending.remove(frame.requestId) ?: return
        if (!frame.accepted) return
        terminal = null
        next.exclude(accepted.last().runId)
        accepted += next
        replies.trySend(VoiceReply.Text("", reset = true))
    }

    private fun finishIfReady() {
        val end = terminal ?: return
        if (pending.isNotEmpty() || closed) return
        closed = true
        replies.trySend(end)
        replies.close()
    }

    @Synchronized fun hasAnswer(): Boolean = terminal?.failed == false

    @Synchronized fun withdrawing(): Boolean = pending.isNotEmpty() || accepted.drop(1).any { it.runId == null && it.queueItem == null }

    @Synchronized fun stops(explicit: Boolean): List<OwnTurn> {
        closed = true
        val ids = accepted.map { it.clientMessageId }.toSet()
        val queued = accepted.filter { !it.started && it.queueItem != null }
        val candidates = if (explicit) accepted else accepted.takeLast(1)
        val running = candidates.filter { it.runId != null && mappings[it.runId].orEmpty().all(ids::contains) }
        return queued + running.distinctBy { it.runId }
    }
}
