package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import java.util.concurrent.ConcurrentHashMap

/**
 * Follow the newest accepted client message, not the first run. The server may attach it to a tool
 * continuation or start a separate turn. Only the frame listener advances ownership, in socket order.
 */
internal class VoiceTurnChain(initial: OwnTurn) {
    private val pending = ConcurrentHashMap<String, OwnTurn>()
    @Volatile var current = initial
        private set

    fun expect(request: String, message: String) {
        pending[request] = OwnTurn(request, message)
    }

    fun advance(frame: AppServerInboundFrame): Boolean {
        if (frame !is AppServerInboundFrame.InputAccepted) return false
        val next = pending.remove(frame.requestId) ?: return false
        if (!frame.accepted) return false
        current = next
        return true
    }
}
