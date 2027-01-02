package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine.Event

internal fun slotHolding(lease: TurnLease): TurnLeaseSlot {
    val slot = TurnLeaseSlot(TurnRuntimeKey(requireNotNull(lease.agentId), requireNotNull(lease.conversationId)))
    check(slot.acquire(lease))
    slot.apply(Event.PhaseChanged(lease.token, lease.phase))
    lease.runId?.let { slot.apply(Event.Promoted(lease.token, it)) }
    return slot
}
