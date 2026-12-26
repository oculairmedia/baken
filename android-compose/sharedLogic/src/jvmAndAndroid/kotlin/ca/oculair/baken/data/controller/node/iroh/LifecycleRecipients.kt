package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.AppServerLoopStatus
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import java.lang.ref.WeakReference

/** Keep each wire's input attribution when the collector exits ahead of the lifecycle relay. */
internal typealias LeaseInput = Pair<MessageId?, WeakReference<ViewerHandle>>
internal typealias LifecycleLease = Pair<AppServerTurnId, List<LeaseInput>>

/** An idle status without a known lease still reaches the runtime's live senders. */
internal fun LifecycleLease?.liveRecipients(active: () -> List<NodeTurn>): Set<ViewerHandle> =
    if (this == null) active().mapNotNullTo(mutableSetOf()) { it.fanout.liveInitiator }
    else second.mapNotNullTo(mutableSetOf()) { it.second.get() }

/** An idle snapshot normally has no turn id and closes the current lease. */
internal fun AppServerLoopStatus.leaseId(current: AppServerTurnId?): AppServerTurnId? = turnId ?: current

/** A held frame may drain after another input has started or its own collector has exited. */
internal fun AppServerInboundFrame.captureInputs(
    key: AppServerRuntimeScope,
    active: (AppServerRuntimeScope) -> List<NodeTurn>,
): List<NodeTurn> = if (isLifecycle()) active(key) else emptyList()

/** No named input means unbounded delivery to every live sender, not proof of consumption. */
private fun AppServerInboundFrame.consumes(input: MessageId?): Boolean? = when (this) {
    is AppServerInboundFrame.TurnFinished -> answers(input)
    is AppServerInboundFrame.UpdateLoopStatus -> when {
        input == null -> null
        names(input) -> true
        loopStatus.clientMessageIdsByRunId.values.any { it.isNotEmpty() } -> false
        else -> null
    }
    else -> null
}

private fun NodeTurn.recipient(lease: AppServerTurnId, frame: AppServerInboundFrame): LeaseInput? {
    val viewer = fanout.liveInitiator ?: return null
    val input = clientMessageId?.let(::MessageId)
    when (frame.consumes(input)) {
        true -> consumedBy = lease
        false -> {
            if (consumedBy == lease && frame is AppServerInboundFrame.TurnFinished) consumedBy = null
            return null
        }
        null -> if (consumedBy != null && consumedBy != lease) return null
    }
    return input to ((viewer as? IrohViewerHandle)?.liveWire ?: WeakReference(viewer))
}

/** Refresh even on the same turn: a subsequent status or end can identify a merged input. */
internal fun AppServerTurnId.bindInitiators(
    previous: LifecycleLease?,
    active: List<NodeTurn>,
    frame: AppServerInboundFrame,
): LifecycleLease {
    val retained = previous?.takeIf { it.first == this }?.second.orEmpty()
        .filter { it.second.get() != null && frame.consumes(it.first) != false }
    val current = active.mapNotNull { it.recipient(this, frame) }
    return this to (retained + current).distinctBy { it.first to it.second.get() }
}
