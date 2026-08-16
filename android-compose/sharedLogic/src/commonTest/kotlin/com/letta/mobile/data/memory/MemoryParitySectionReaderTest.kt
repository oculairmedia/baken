package com.letta.mobile.data.memory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class MemoryParityControllerStateTest {
    @Test
    fun `initial controller state leaves memory metrics unknown`() {
        val state = MemoryParityControllerState()

        assertFalse(state.isLoading)
        assertNull(state.errorMessage)
        assertEquals(emptyList(), state.agents)
        assertEquals(
            listOf("—", "—", "—", "—", "—"),
            state.memory.summary.metrics.map { it.value },
        )
    }

    @Test
    fun `controller state retains current agent options and memory`() {
        val memory = MemoryParityState(selectedAgentId = "agent-1", selectedAgentName = "Ada")
        val state = MemoryParityControllerState(
            memory = memory,
            agents = listOf(MemoryParityAgentOption(id = "agent-1", name = "Ada")),
            isLoading = true,
        )

        assertEquals("agent-1", state.memory.selectedAgentId)
        assertEquals(listOf("Ada"), state.agents.map { it.name })
        assertEquals(true, state.isLoading)
    }
}
