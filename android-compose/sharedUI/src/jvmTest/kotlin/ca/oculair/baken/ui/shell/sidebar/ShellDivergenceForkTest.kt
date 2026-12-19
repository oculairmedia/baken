@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.sidebar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.catalog.lineage.CatalogLineageWire
import ca.oculair.baken.data.catalog.lineage.ConversationParent
import ca.oculair.baken.data.catalog.lineage.LineageProvenance
import ca.oculair.baken.data.chat.branch.CatalogLineage
import ca.oculair.baken.data.chat.branch.CatalogLineageLink
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.shell.ShellNavDrawer
import ca.oculair.baken.ui.shell.ShellNavDrawerActions
import ca.oculair.baken.ui.shell.ShellNavDrawerInput
import ca.oculair.baken.ui.shell.ShellNavDrawerMapping
import ca.oculair.baken.ui.shell.ShellNavDrawerState
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A divergence-as-fork in the shared session tree (catalog-v1 §3.4), driven by the shared two-node
 * fixture `catalog-v1/lineage/divergence.json`: the host's `catalog.lineage.get` answer goes through
 * the real [CatalogLineage] and drawer mapping into the agent panel, which lists both lines. The
 * stranded one says, quietly, which node wrote it and when; each line's menu opens the other. Checked
 * at every viewport the shell draws (360, 700, 760, 1200 dp).
 */
class ShellDivergenceForkTest {
    private val fixture = divergenceFixture()
    private val rows = fixture.getValue("expectedRows").jsonArray.map { it.jsonObject }
    private val continued = rows.first { "provenance_writer" !in it }
    private val stranded = rows.first { "provenance_writer" in it }
    private val now = Instant.parse("2026-12-18T12:00:00Z")

    /** The fixture's tree read through the real lineage owner, as every host reads it. */
    private val parents: Map<String, ConversationParent> = runBlocking {
        val lineage = CatalogLineage { FixtureHost(fixture.getValue("expectedResult")) }
        lineage.refresh(AgentId("agent-a"))
        lineage.parents.value
    }

    private val conversations = fixture.getValue("conversations").jsonArray.map { it.jsonObject }.map { row ->
        Conversation(
            id = ConversationId(row.text("id")),
            agentId = AgentId("agent-a"),
            summary = row.text("title"),
            updatedAt = "2026-12-18T11:00:00Z",
        )
    }

    private val drawer: ShellNavDrawerState = ShellNavDrawerMapping.state(
        ShellNavDrawerInput(
            agent = ShellPanelAgent(name = "Ada", agentId = "agent-a"),
            agents = listOf("agent-a" to "Ada"),
            conversations = conversations,
            conversationParents = parents,
        ),
        now,
    )

    private val provenance = LineageProvenance.line(
        requireNotNull(parents.getValue(stranded.text("id")).divergence),
        now,
        TimeZone.currentSystemDefault(),
    )

    @Test
    fun bothLinesAreListedWithTheirProvenanceAndTheOtherLineToOpen() {
        val panelRows = drawer.panel.conversations
        assertEquals(rows.map { it.text("id") }, panelRows.map { it.id })
        assertEquals(rows.map { it.text("title") }, panelRows.map { it.title })
        assertEquals(rows.map { it.text("opens") }, panelRows.map { it.divergence?.otherId })
        assertEquals(rows.map { it.text("menu") }, panelRows.map { it.divergence?.openOtherLabel })
        val strandedRow = panelRows.first { it.id == stranded.text("id") }
        assertTrue(strandedRow.subtitle.startsWith("Diverged on ${stranded.text("provenance_writer")} at "), strandedRow.subtitle)
        assertEquals(provenance, strandedRow.subtitle)
    }

    @Test
    fun bothLinesRenderWithAQuietWholeProvenanceLineAtEveryWidth() = WIDTHS.forEach { width ->
        side(width, ShellAgentPanelActions()) {
            val library = onNodeWithTag(ShellAgentPanelTags.LIBRARY).bounds()
            val continuedTitle = onNodeWithText(continued.text("title"), useUnmergedTree = true).bounds()
            val strandedTitle = onNodeWithText(stranded.text("title"), useUnmergedTree = true).bounds()
            val line = onNodeWithText(provenance, useUnmergedTree = true)
            library.assertHolds(continuedTitle, width)
            library.assertHolds(strandedTitle, width)
            library.assertHolds(line.bounds(), width)
            assertTrue(continuedTitle.bottom <= strandedTitle.top + SLACK, "the stranded line follows the one it split from at $width")
            assertTrue(line.bounds().top >= strandedTitle.bottom - SLACK, "provenance under its title at $width")
            assertOneLine(line, width)
        }
    }

    @Test
    fun eitherLineOpensTheOtherFromItsMenu() = WIDTHS.forEach { width ->
        val opened = mutableListOf<String>()
        side(width, ShellAgentPanelActions(onConversationSelected = { opened += it }), menuAsButtons) {
            onNodeWithText("menu:" + continued.text("menu")).performClick()
            onNodeWithText("menu:" + stranded.text("menu")).performClick()
            onNodeWithText(stranded.text("title"), useUnmergedTree = true).performClick()
        }
        assertEquals(listOf(continued.text("opens"), stranded.text("opens"), stranded.text("id")), opened, "at $width")
    }

    @Test
    fun archivedBranchIsNotDuplicatedAndSyntheticBranchWithholdsRename() {
        val archivedBranch = Conversation(
            id = ConversationId(stranded.text("id")),
            agentId = AgentId("agent-a"),
            summary = stranded.text("title"),
            updatedAt = "2026-12-18T11:00:00Z",
            archived = true,
        )
        val withArchived = ShellNavDrawerMapping.state(
            ShellNavDrawerInput(
                agent = ShellPanelAgent(name = "Ada", agentId = "agent-a"),
                agents = listOf("agent-a" to "Ada"),
                conversations = conversations + archivedBranch,
                conversationParents = parents,
            ),
            now,
        )
        assertEquals(listOf(continued.text("id")), withArchived.panel.conversations.map { it.id })
        assertEquals(listOf(stranded.text("id")), withArchived.panel.archivedConversations.map { it.id })
        assertEquals(false, withArchived.panel.archivedConversations.single().divergence?.synthetic)

        val syntheticRow = drawer.panel.conversations.first { it.id == stranded.text("id") }
        assertEquals(true, syntheticRow.divergence?.synthetic)
        val actions = conversationRowActions(
            syntheticRow,
            ShellAgentPanelActions(onRenameConversation = { _, _ -> }),
        )
        assertEquals(null, actions.onRename)
    }

    /** The panel as a window of [width] dp draws it: beside the rail when wide, in the drawer when compact. */
    private fun side(width: Int, actions: ShellAgentPanelActions, host: LettaHost = LettaHost.Pointer, check: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width, height = HEIGHT) {
            setContent {
                SharedMaterialTheme {
                    ProvideLettaHost(host) {
                        Surface(Modifier.fillMaxSize()) {
                            if (width.dp >= LettaDimens.Pane.wideBreakpoint) {
                                Row(Modifier.fillMaxSize()) {
                                    ShellAgentPanel(drawer.panel, actions, Modifier.width(LettaDimens.Pane.agentPanelWidth).fillMaxHeight())
                                }
                            } else {
                                ShellNavDrawer(drawer, ShellNavDrawerActions(panel = actions), Modifier.width(width.dp))
                            }
                        }
                    }
                }
            }
            waitForIdle()
            check()
        }

    private fun SemanticsNodeInteraction.bounds(): Rect = getUnclippedBoundsInRoot().let {
        Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
    }

    private fun Rect.assertHolds(inner: Rect, width: Int) {
        val across = inner.left >= left - SLACK && inner.right <= right + SLACK
        val down = inner.top >= top - SLACK && inner.bottom <= bottom + SLACK
        assertTrue(across && down, "at $width $inner is outside $this")
    }

    /** The text is laid out on one line; at a narrow width it may end in an ellipsis, never wrap. */
    private fun assertOneLine(node: SemanticsNodeInteraction, width: Int) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertEquals(1, layouts.single().lineCount, "provenance at $width should be one line")
    }

    /** A stand-in host: each row's menu entries as plain buttons under the row, as ShellConversationOptionsTest draws them. */
    private val menuAsButtons = LettaHost(
        input = LettaInput.Pointer,
        rowMenu = { items, content ->
            Column {
                content()
                items.forEach { Text("menu:${it.label}", Modifier.clickable(onClick = it.onClick)) }
            }
        },
    )

    /** A host whose `catalog.lineage.get` answers the fixture's result. */
    private class FixtureHost(private val result: JsonElement) : CatalogLineageLink {
        override val supported: Boolean = true

        override suspend fun call(method: String, params: JsonObject): JsonElement? {
            assertEquals(CatalogLineageWire.GET, method)
            return result
        }
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private companion object {
        const val HEIGHT = 900
        const val SLACK = 0.5f
        val WIDTHS = listOf(360, 700, 760, 1200)

        const val FIXTURE_PATH = "docs/reference/contracts/catalog-v1/lineage/divergence.json"

        fun divergenceFixture(): JsonObject {
            val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
                .first { File(it, FIXTURE_PATH).isFile }
            return Json.parseToJsonElement(File(root, FIXTURE_PATH).readText()).jsonObject
        }
    }
}
