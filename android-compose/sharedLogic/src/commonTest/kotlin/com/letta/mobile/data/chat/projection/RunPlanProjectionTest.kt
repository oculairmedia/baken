package com.letta.mobile.data.chat.projection

import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.model.UiToolCall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RunPlanProjectionTest {
    private fun message(arguments: String, name: String = "update_plan") = UiMessage(
        id = arguments, role = "assistant", content = "", timestamp = "",
        toolCalls = listOf(UiToolCall(name, arguments, null)),
    )
    private fun plan(status: String) = message("""{"plan":[{"step":"Verify","status":"$status"}]}""")

    @Test fun runtimePlanReplacesCodexPlan() {
        val next = message("""{"plan":[{"step":"Check history","status":"in_progress"}]}""", "UpdatePlan")
        val activity = projectRunActivity(listOf(plan("completed"), next), true)!!
        assertEquals("Check history", activity.plan.single().content)
    }

    @Test fun replacementAndMalformedUpdate() {
        val result = projectRunActivity(listOf(plan("pending"), plan("completed"), message("{")), true)!!
        assertEquals(listOf("completed"), result.plan.map { it.status })
        assertTrue(projectRunActivity(listOf(plan("pending"), message("""{"plan":[]}""")), true)!!.plan.isEmpty())
    }

    @Test fun switchingRunsDoesNotRetainPlan() {
        projectRunActivity(listOf(plan("in_progress")), true)
        assertTrue(projectRunActivity(listOf(message("{}")), true)!!.plan.isEmpty())
    }

    @Test fun completionDoesNotInventCompletedSteps() {
        val result = projectRunActivity(listOf(plan("in_progress")), false)!!
        assertEquals("in_progress", result.plan.single().status)
        assertEquals(false, result.isActive)
    }
}
