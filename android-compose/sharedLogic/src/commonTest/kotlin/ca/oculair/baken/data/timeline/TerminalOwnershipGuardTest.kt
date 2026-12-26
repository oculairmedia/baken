package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TerminalOwnershipGuardTest {
    private val scope = TimelineScope("backend", "conversation", "agent")
    private fun event() = TimelineEvent.Confirmed(
        position = 1.0, otid = "owner", content = "complete answer", serverId = "server",
        messageType = TimelineMessageType.ASSISTANT, date = parseTimelineInstantOrNull("2026-01-01T00:00:00Z")!!,
        runId = "run", stepId = null, seqId = 10,
    )

    @Test
    fun validatesBudgetBeforeScopeAndRejectsChangedMessageType() = runTest {
        val body = event()
        val owner = TerminalOwnershipEvidence.checkpoint(scope, body)
        assertFailsWith<IllegalArgumentException> {
            mergeOwnedTerminal(scope.copy(agentId = "foreign"), owner, body, 0) { _, _, _ -> error("must not read") }
        }
        val decision = mergeOwnedTerminal(scope, owner, body, 10) { _, _, _ ->
            body.copy(messageType = TimelineMessageType.REASONING)
        }
        assertEquals(TerminalEvidenceDecision.Unavailable("checkpoint_changed"), decision)
    }
}
