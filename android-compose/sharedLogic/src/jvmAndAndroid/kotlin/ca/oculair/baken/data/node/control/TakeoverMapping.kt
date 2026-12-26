package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.FailoverSetting
import ca.oculair.baken.core.ffi.TakeoverOutcome

/** The core's failover setting as the shared text model reads it. */
internal fun FailoverSetting.toChoice(): FailoverChoice = when (this) {
    is FailoverSetting.Automatic -> FailoverChoice.Automatic(afterMs.toLong())
    is FailoverSetting.Manual -> FailoverChoice.Manual
}

/** What a takeover left in doubt, for [TakeoverText.confirm] and [TakeoverText.uncertainList]. */
internal fun TakeoverOutcome.uncertainCalls(): List<UncertainToolCall> =
    uncertain.map { UncertainToolCall(it.idempotencyKey, it.toolCallId, it.conversationId) }
