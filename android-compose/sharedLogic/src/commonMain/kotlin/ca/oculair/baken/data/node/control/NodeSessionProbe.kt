package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.node.carrier.NodeCarrierException
import ca.oculair.baken.data.node.carrier.NodeCarrierFailure
import ca.oculair.baken.data.node.carrier.NodeFrame
import ca.oculair.baken.data.node.carrier.NodeSession
import ca.oculair.baken.data.teleport.TeleportCommand
import ca.oculair.baken.data.teleport.TeleportMessage
import ca.oculair.baken.data.teleport.TeleportProbe
import ca.oculair.baken.data.teleport.TeleportProbeResponse
import ca.oculair.baken.data.teleport.TeleportWire
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.jsonObject

/**
 * Exchange one fresh probe on this session's control lane. The node checks chat.read on each frame.
 * The caller owns the deadline, the binding to a particular member and the remote-route check.
 * Even a positive reply cannot establish that binding or authorize a transfer.
 */
internal suspend fun NodeSession.probeTeleport(probe: TeleportProbe): Result<TeleportProbeResponse> =
    runCatchingCancellable {
        ensureProbeSession()
        require(probe.requestId.isNotBlank())
        require(probe.runtime.agentId.isNotBlank() && probe.runtime.conversationId.isNotBlank())
        val command = TeleportWire.json.encodeToJsonElement(TeleportCommand.serializer(), probe)
        val frame = request(NodeFrame(command.jsonObject))
        check(frame.type != "error") { "Teleport probe refused" }
        val answer = TeleportWire.json.decodeFromJsonElement(TeleportMessage.serializer(), frame.json)
        check(answer is TeleportProbeResponse && answer.requestId == probe.requestId && answer.runtime == probe.runtime)
        check(acceptsProbe(answer)) { "Inconsistent teleport capabilities" }
        ensureProbeSession()
        answer
    }

private suspend fun NodeSession.ensureProbeSession() {
    currentCoroutineContext().ensureActive()
    closure.value?.let { throw NodeCarrierException(NodeCarrierFailure.Closed(it)) }
}

// A node with no executor still answers the probe, without advertising teleport or any guarantees.
private fun NodeSession.acceptsProbe(answer: TeleportProbeResponse): Boolean =
    if (answer.supported) {
        capabilities.supports("teleport")
    } else {
        !answer.drainsAcceptedInputs && !answer.idempotentContinuation && !answer.transfersTerminalConsumers
    }
