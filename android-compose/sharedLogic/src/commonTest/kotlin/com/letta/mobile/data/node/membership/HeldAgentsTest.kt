package com.letta.mobile.data.node.membership

import com.letta.mobile.data.node.core.CoreNodeId
import kotlin.test.Test
import kotlin.test.assertEquals

class HeldAgentsTest {
    private val a = CoreNodeId("a".repeat(64))
    private val b = CoreNodeId("b".repeat(64))

    @Test
    fun `agents group under their holder ordered by name then id`() {
        val byNode = heldByNode(
            listOf(
                AgentHolding(HeldAgent("z", "Zed"), a),
                AgentHolding(HeldAgent("y", "Al"), a),
                AgentHolding(HeldAgent("x", "Al"), a),
                AgentHolding(HeldAgent("n", "Nia"), b),
            ),
        )
        assertEquals(listOf("x", "y", "z"), byNode.getValue(a).map { it.id })
        assertEquals(listOf("n"), byNode.getValue(b).map { it.id })
    }

    @Test
    fun `an agent with no holder is under nobody`() {
        val byNode = heldByNode(listOf(AgentHolding(HeldAgent("lost", "Lost"), null)))
        assertEquals(emptyMap(), byNode)
    }
}
