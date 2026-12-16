package com.letta.mobile.ui.chat.surface.timeline.rows

import com.letta.mobile.data.model.SubagentTodo
import kotlin.test.Test
import kotlin.test.assertEquals

class RunPlanItemLabelTest {
    @Test fun activeItemIsCurrentOnlyWhileRunIsActive() {
        val item = SubagentTodo(content = "Verify", status = "in_progress")
        assertEquals("Current: Verify", runPlanItemLabel(item, true))
        assertEquals("Not completed: Verify", runPlanItemLabel(item, false))
    }

    @Test fun closedRunDoesNotCompletePendingItems() {
        assertEquals("Pending: Verify", runPlanItemLabel(SubagentTodo("Verify", "pending"), false))
        assertEquals("Completed: Verify", runPlanItemLabel(SubagentTodo("Verify", "completed"), false))
    }
}
