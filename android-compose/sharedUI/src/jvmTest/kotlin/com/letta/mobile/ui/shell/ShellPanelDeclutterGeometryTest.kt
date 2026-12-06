@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.ProvideLettaHost
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPage
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageActions
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageState
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageTags
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanel
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelState
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelTags
import com.letta.mobile.ui.shell.sidebar.ShellArchiveFilter
import com.letta.mobile.ui.shell.sidebar.ShellConversationRowModel
import com.letta.mobile.ui.shell.sidebar.ShellPanelAgent
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.SharedMaterialTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * One conversation list and one archive filter on screen, at every viewport: the agent panel's filter
 * is one segmented control under its section links that fits the panel with every label whole; a
 * caption only sits over rows ("Pinned" over pinned ones, "Recent" over the rest); on Home the panel
 * keeps only its sections and Settings; beside the Conversations page the panel leaves its filter
 * out; and the page itself has one filter and no second way into archived chats.
 */
class ShellPanelDeclutterGeometryTest {
    private val now = Instant.parse("2026-12-04T12:00:00Z")
    private val drawer = ShellNavDrawerMapping.state(
        ShellNavDrawerInput(agent = ShellPanelAgent(name = "Ada", agentId = "ada"), agents = listOf("ada" to "Ada", "scout" to "Scout")),
        now,
    )
    private val panel = ShellAgentPanelState(
        agent = ShellPanelAgent(name = "Ada", agentId = "ada"),
        conversations = listOf(
            ShellConversationRowModel(id = "p1", title = PINNED_CHAT, preview = "Roadmap", timeLabel = "1h", pinned = true),
            ShellConversationRowModel(id = "r1", title = RECENT_CHAT, preview = "Green", timeLabel = "2m"),
        ),
    )

    /** The panel as a window of [width] dp draws it: beside the rail at its own width when wide, in the drawer when compact. */
    private fun side(width: Int, state: ShellAgentPanelState, check: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width, height = HEIGHT) {
            setContent {
                SharedMaterialTheme {
                    ProvideLettaHost(LettaHost.Pointer) {
                        Surface(Modifier.fillMaxSize()) {
                            if (width.dp >= LettaDimens.Pane.wideBreakpoint) {
                                Row(Modifier.fillMaxSize()) {
                                    val sized = Modifier.width(LettaDimens.Pane.agentPanelWidth).fillMaxHeight()
                                    ShellAgentPanel(state, ShellNavDrawerActions().panel, sized)
                                }
                            } else {
                                ShellNavDrawer(drawer.copy(panel = state), ShellNavDrawerActions(), Modifier.width(width.dp))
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

    private fun Rect.assertHolds(inner: Rect, what: String) {
        val across = inner.left >= left - SLACK && inner.right <= right + SLACK
        val down = inner.top >= top - SLACK && inner.bottom <= bottom + SLACK
        assertTrue(across && down, "$what $inner is outside $this")
    }

    /** The label of the segment tagged [segmentTag] is laid out whole: no ellipsis, nothing clipped. */
    private fun ComposeUiTest.assertWholeLabel(segmentTag: String, label: String) {
        val segment = onNodeWithTag(segmentTag).bounds()
        val text = onNode(hasText(label) and hasAnyAncestor(hasTestTag(segmentTag)), useUnmergedTree = true)
        segment.assertHolds(text.bounds(), "label $label")
        val layouts = mutableListOf<TextLayoutResult>()
        text.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val layout = layouts.single()
        // Desktop paragraph overflow can flag a fractional-pixel difference. Check the visible glyphs instead.
        assertEquals(1, layout.lineCount, "label $label should fit on one line")
        assertEquals(label.length, layout.getLineEnd(0, visibleEnd = true), "label $label is cut short")
        assertTrue(layout.getLineRight(0) <= layout.size.width + SLACK, "label $label exceeds its width")
    }

    @Test
    fun thePanelFilterIsOneSegmentedControlUnderTheSectionLinksThatFitsThePanel() = WIDTHS.forEach { width ->
        side(width, panel) {
            val panelBounds = onNodeWithTag(ShellAgentPanelTags.PANEL).bounds()
            val filter = onNodeWithTag(ShellAgentPanelTags.FILTER).bounds()
            panelBounds.assertHolds(filter, "filter at $width")
            ShellArchiveFilter.entries.forEach { entry ->
                val tag = ShellAgentPanelTags.FILTER_SEGMENT_PREFIX + entry.name
                filter.assertHolds(onNodeWithTag(tag).bounds(), "segment ${entry.label} at $width")
                assertWholeLabel(tag, entry.label)
            }
            assertTrue(filter.top >= onNodeWithTag(ShellAgentPanelTags.NEW_CHAT).bounds().bottom - SLACK, "filter under New chat at $width")
            assertTrue(filter.bottom <= onNodeWithText("PINNED").bounds().top + SLACK, "filter above the first caption at $width")
        }
    }

    @Test
    fun aCaptionOnlySitsOverItsRows() = WIDTHS.forEach { width ->
        side(width, panel) {
            val pinnedCaption = onNodeWithText("PINNED").bounds()
            val pinnedRow = onNodeWithText(PINNED_CHAT).bounds()
            val recentCaption = onNodeWithText("RECENT").bounds()
            val recentRow = onNodeWithText(RECENT_CHAT).bounds()
            val tops = listOf(pinnedCaption.top, pinnedRow.top, recentCaption.top, recentRow.top)
            assertEquals(tops.sorted(), tops, "Pinned, its row, Recent, its row at $width")
        }
        side(width, panel.copy(conversations = panel.conversations.filterNot { it.pinned })) {
            onNodeWithText("PINNED").assertDoesNotExist()
            onNodeWithText("RECENT").assertExists()
        }
    }

    @Test
    fun onHomeThePanelKeepsOnlyItsSectionsAndSettings() = WIDTHS.forEach { width ->
        side(width, panel.copy(home = true)) {
            listOf("Memory", "Schedules", "Skills", "New chat", "Settings").forEach { onNodeWithText(it).assertExists() }
            onNodeWithTag(ShellAgentPanelTags.LIBRARY).assertDoesNotExist()
            onNodeWithTag(ShellAgentPanelTags.FILTER).assertDoesNotExist()
            onNodeWithText(RECENT_CHAT).assertDoesNotExist()
            onNodeWithText(PINNED_CHAT).assertDoesNotExist()
            // Settings still keeps to the panel's bottom with the library gone.
            val panelBounds = onNodeWithTag(ShellAgentPanelTags.PANEL).bounds()
            val settings = onNodeWithText("Settings").bounds()
            assertTrue(panelBounds.bottom - settings.bottom < BOTTOM_SLACK, "Settings at the bottom at $width")
        }
    }

    @Test
    fun besideTheConversationsPageThePanelLeavesItsFilterOut() = WIDTHS.forEach { width ->
        side(width, panel.copy(conversationsPage = true)) {
            onNodeWithTag(ShellAgentPanelTags.FILTER).assertDoesNotExist()
            onNodeWithTag(ShellAgentPanelTags.LIBRARY).assertExists()
            onNodeWithText(RECENT_CHAT).assertExists()
        }
    }

    @Test
    fun theConversationsPageHasOneFilterAndNoArchivedChatsButton() = WIDTHS.forEach { width ->
        runDesktopComposeUiTest(width = width, height = HEIGHT) {
            setContent {
                SharedMaterialTheme {
                    ProvideLettaHost(LettaHost.Pointer) {
                        Surface(Modifier.fillMaxSize()) {
                            ConversationsPage(ConversationsPageState(pinned = panel.conversations), ConversationsPageActions())
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Archived chats").assertDoesNotExist()
            val page = onNodeWithTag(ConversationsPageTags.PAGE).bounds()
            val filter = onNodeWithTag(ConversationsPageTags.FILTER).bounds()
            page.assertHolds(filter, "page filter at $width")
            ShellArchiveFilter.entries.forEach { entry ->
                val tag = ConversationsPageTags.filter(entry)
                filter.assertHolds(onNodeWithTag(tag).bounds(), "page segment ${entry.label} at $width")
                assertWholeLabel(tag, entry.label)
            }
            val refresh = onNodeWithTag(ConversationsPageTags.REFRESH).bounds()
            assertTrue(refresh.left >= filter.right, "refresh after the filter at $width")
            page.assertHolds(refresh, "refresh at $width")
        }
    }

    private companion object {
        const val HEIGHT = 900
        const val SLACK = 0.5f
        const val BOTTOM_SLACK = 40f
        const val PINNED_CHAT = "Roadmap review"
        const val RECENT_CHAT = "Release train check-in"
        val WIDTHS = listOf(360, 700, 760, 1200)
    }
}
