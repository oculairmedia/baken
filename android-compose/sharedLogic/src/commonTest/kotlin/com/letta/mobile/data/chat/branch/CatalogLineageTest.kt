package com.letta.mobile.data.chat.branch

import com.letta.mobile.data.catalog.lineage.CatalogLineageWire
import com.letta.mobile.data.catalog.lineage.LineageEdge
import com.letta.mobile.data.catalog.lineage.LineageKind
import com.letta.mobile.data.catalog.lineage.LineageRecordParams
import com.letta.mobile.data.catalog.lineage.lineageEdgesOfAgentView

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** catalog-v1 §6.4: the client reads and records conversation parents in the host-held session tree only. */
class CatalogLineageTest {
    private val host = FakeLineageHost()
    private val lineage = CatalogLineage { host }

    @Test
    fun aRecordedBranchIsKeptByTheHostAndShownAsItsParent() = runTest {
        assertTrue(lineage.record(branch("fork-1", "conv-1", LineageKind.Edit, MessageId("m3"))))

        assertEquals(LineageEdge("fork-1", "conv-1", "edit"), host.trees.getValue("agent-1").getValue("fork-1"))
        assertEquals(ConversationParent("conv-1", LineageKind.Edit), lineage.parents.value["fork-1"])
        val (method, params) = host.calls.single()
        assertEquals(CatalogLineageWire.RECORD, method)
        assertEquals(JsonPrimitive("m3"), params["message_id"])
    }

    @Test
    fun anotherDevicesBranchArrivesFromTheHostsTree() = runTest {
        CatalogLineage { host }.record(branch("aside-1", "conv-1", LineageKind.Aside))
        host.trees.getValue("agent-1")["sub-1"] = LineageEdge("sub-1", "conv-1", "subagent")

        lineage.refresh(AgentId("agent-1"))

        assertEquals(
            mapOf(
                "aside-1" to ConversationParent("conv-1", LineageKind.Aside),
                "sub-1" to ConversationParent("conv-1", LineageKind.Subagent),
            ),
            lineage.parents.value,
        )
    }

    @Test
    fun aHostWithoutTheTreeShowsNoParentsAndKeepsNothingLocally() = runTest {
        host.supported = false

        assertFalse(lineage.record(branch("fork-1", "conv-1", LineageKind.Fork)))
        lineage.refresh(AgentId("agent-1"))

        assertTrue(host.calls.isEmpty())
        assertTrue(lineage.parents.value.isEmpty())
    }

    @Test
    fun aRefusalIsNotShownAndTheLastTreeSurvivesAFailedRead() = runTest {
        lineage.record(branch("fork-1", "conv-1", LineageKind.Fork))

        assertFalse(lineage.record(branch("fork-1", "conv-2", LineageKind.Fork)))
        host.failing = CatalogLineageWire.CORE_OFF
        lineage.refresh(AgentId("agent-1"))

        assertEquals(ConversationParent("conv-1", LineageKind.Fork), lineage.parents.value["fork-1"])
    }

    @Test
    fun theHostRequestIsTheCoresBranchRequest() {
        val params = LineageRecordParams("agent-a", "conv-whole", "conv-root", "fork")
        val expected = buildJsonObject {
            put("agentId", "agent-a")
            put("conversationId", "conv-whole")
            put("parentId", "conv-root")
            put("kind", "fork")
            put("messageId", JsonNull)
        }
        assertEquals(expected, params.coreRequest())
        assertFalse(params.copy(parentId = " ").wellFormed)
    }

    @Test
    fun theAgentViewsParentedNodesAreItsBranches() {
        val view = """
            {"agentId":"agent-a","conversations":{
              "conv-root":{"id":"conv-root","parentId":null,"kind":"root"},
              "conv-fork":{"id":"conv-fork","parentId":"conv-root","kind":"fork"},
              "div-1":{"id":"div-1","parentId":"conv-fork","kind":"divergence"}}}
        """.trimIndent()

        assertEquals(
            listOf(LineageEdge("conv-fork", "conv-root", "fork"), LineageEdge("div-1", "conv-fork", "divergence")),
            lineageEdgesOfAgentView(view),
        )
        assertEquals(LineageKind.Unknown, LineageKind.fromWire("later"))
    }

    private fun branch(id: String, parent: String, kind: LineageKind, message: MessageId? = null) =
        LineageBranch(AgentId("agent-1"), ConversationId(id), ConversationId(parent), kind, message)
}
