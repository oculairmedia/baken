package ca.oculair.baken.data.chat.branch

import ca.oculair.baken.data.catalog.lineage.ConversationParent
import ca.oculair.baken.data.catalog.lineage.CatalogLineageWire
import ca.oculair.baken.data.catalog.lineage.LineageEdge
import ca.oculair.baken.data.catalog.lineage.LineageKind
import ca.oculair.baken.data.catalog.lineage.LineageRecordParams
import ca.oculair.baken.data.catalog.lineage.DivergenceBranch
import ca.oculair.baken.data.catalog.lineage.LineageDivergence
import ca.oculair.baken.data.catalog.lineage.LineageProvenance
import ca.oculair.baken.data.catalog.lineage.divergenceBranches
import ca.oculair.baken.data.catalog.lineage.lineageEdgesOfAgentView

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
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

    @Test
    fun aDivergenceIsReadWithWhoWroteItAndWhenAndItsBranchHasTheParent() = runTest {
        val view = """
            {"agentId":"agent-1","conversations":{
              "conv-1":{"id":"conv-1","parentId":null,"kind":"root"},
              "d-1":{"id":"d-1","parentId":"conv-1","kind":"divergence",
                "detail":{"strandedHolder":"aa11","detectedBy":"bb22","detectedAtMs":5000,"resolution":{"state":"open"}}}}}
        """.trimIndent()
        val edges = lineageEdgesOfAgentView(view, mapOf("aa11" to "Laptop"))
        val provenance = LineageDivergence("local-conv-d-1", "aa11", "Laptop", "bb22", 5_000)
        assertEquals(listOf(LineageEdge("d-1", "conv-1", "divergence", provenance)), edges)
        host.trees["agent-1"] = edges.associateBy { it.conversationId }.toMutableMap()

        lineage.refresh(AgentId("agent-1"))

        assertEquals(mapOf("local-conv-d-1" to ConversationParent("conv-1", LineageKind.Divergence, provenance)), lineage.parents.value)
        val (pair) = lineage.parents.value.divergenceBranches()
        assertEquals(DivergenceBranch("conv-1", "local-conv-d-1", provenance), pair)
    }

    @Test
    fun aDivergenceSaysWhichNodeWroteItAndWhenInOneQuietLine() {
        val zone = TimeZone.UTC
        val at = Instant.parse("2026-12-18T20:07:00Z").toEpochMilliseconds()
        val named = LineageDivergence("local-conv-d", "aa11bb22cc33", "Laptop", "ff", at)
        assertEquals("Diverged on Laptop at 8:07 PM", LineageProvenance.line(named, Instant.parse("2026-12-18T22:00:00Z"), zone))
        assertEquals("Diverged on Laptop at Dec 18, 8:07 PM", LineageProvenance.line(named, Instant.parse("2026-12-20T09:00:00Z"), zone))
        val unnamed = named.copy(strandedHolderName = null)
        assertEquals("device aa11bb22", LineageProvenance.writer(unnamed))
        assertEquals("Open line from Laptop", LineageProvenance.openOther(named, fromBranch = false))
        assertEquals(LineageProvenance.OPEN_CONTINUED, LineageProvenance.openOther(named, fromBranch = true))
        assertEquals("Plans (Laptop)", LineageProvenance.branchTitle("Plans", named))
    }

    @Test
    fun aDivergenceWithoutItsDetailIsStillABranchWithNoProvenance() {
        val view = """{"conversations":{"d-1":{"parentId":"conv-1","kind":"divergence","detail":{}}}}"""
        assertEquals(listOf(LineageEdge("d-1", "conv-1", "divergence")), lineageEdgesOfAgentView(view))
    }

    private fun branch(id: String, parent: String, kind: LineageKind, message: MessageId? = null) =
        LineageBranch(AgentId("agent-1"), ConversationId(id), ConversationId(parent), kind, message)
}
