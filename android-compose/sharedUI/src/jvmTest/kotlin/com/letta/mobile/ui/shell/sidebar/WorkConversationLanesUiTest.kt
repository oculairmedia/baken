@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.sidebar

import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.runtime.toChatConversationSummary
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.ui.chat.surface.recents.RecentInteractionsMapping
import com.letta.mobile.ui.shell.header.UnifiedSearchQuery
import com.letta.mobile.ui.shell.header.UnifiedSearchSources
import com.letta.mobile.ui.shell.header.UnifiedShellSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Instant

class WorkConversationLanesUiTest {
    private fun record(key: String, title: String, tags: List<String>) =
        Conversation(ConversationId(key), AgentId("owner"), summary = title, tags = tags).toChatConversationSummary()

    private val records = listOf(
        record("home", "Human chat", listOf("lane:home")),
        record("work-a", "Build · implement · one", listOf("lane:work", "bead:one", "run:first")),
        record("work-b", "Build · verify · one", listOf("lane:work", "bead:one", "run:second")),
        record("work-c", "Review · inspect · two", listOf("lane:work", "bead:two", "run:third")),
    )

    @Test
    fun workRecordsAreGroupedByBeadCollapsedInitiallyAndOpenable() = runComposeUiTest {
        var opened: String? = null
        val state = ShellSidebarMapping.panelState(
            ShellSidebarInput(ShellPanelAgent("Owner", agentId = "owner"), conversations = records),
            Instant.parse("2026-11-02T12:00:00Z"),
        )
        setContent { MaterialTheme {
            ShellAgentPanel(state, ShellAgentPanelActions(onConversationSelected = { opened = it }), Modifier.size(350.dp, 1000.dp))
        } }
        onNodeWithText("bead:one (2)").assertExists()
        onNodeWithText("bead:two (1)").assertExists()
        onNodeWithText("Build · implement · one").assertDoesNotExist()
        onNodeWithText("Build · verify · one").assertDoesNotExist()
        onNodeWithText("Review · inspect · two").assertDoesNotExist()
        onNodeWithText("bead:one (2)").performClick()
        onNodeWithText("Build · implement · one").assertExists().performClick()
        assertEquals("work-a", opened)
        onNodeWithText("Build · verify · one").assertExists()
        onNodeWithText("Review · inspect · two").assertDoesNotExist()
        onNodeWithText("bead:one (2)").performClick()
        onNodeWithText("Build · implement · one").assertDoesNotExist()
    }

    @Test
    fun renderedConversationPickerHasNoWorkTargets() = runComposeUiTest {
        setContent { MaterialTheme {
            com.letta.mobile.ui.host.ProvideLettaHost(com.letta.mobile.ui.host.LettaHost.Pointer) {
                com.letta.mobile.ui.shell.palette.CommandPalettePane(
                    UnifiedSearchSources(conversations = records), onOpen = {}, onDismiss = {},
                )
            }
        } }
        onNodeWithText("Human chat").assertExists()
        onNodeWithText("Build · implement · one").assertDoesNotExist()
        onNodeWithText("Build · verify · one").assertDoesNotExist()
        onNodeWithText("Review · inspect · two").assertDoesNotExist()
    }

    @Test
    fun archivedConversationPickerAlsoExcludesWorkRecords() = runComposeUiTest {
        val rows = ShellSidebarMapping.conversationRows(
            records.map { it.copy(archived = true) }, ShellConversationMarks(), timeLabel = { it },
        )
        setContent { MaterialTheme {
            com.letta.mobile.ui.host.ProvideLettaHost(com.letta.mobile.ui.host.LettaHost.Pointer) {
                ShellArchivedChatsDialog(rows, onRestore = {}, onOpen = {}, onDismiss = {})
            }
        } }
        onNodeWithText("Human chat").assertExists()
        onNodeWithText("Build · implement · one").assertDoesNotExist()
        onNodeWithText("Build · verify · one").assertDoesNotExist()
        onNodeWithText("Review · inspect · two").assertDoesNotExist()
    }

    @Test
    fun sharedTargetListsExcludeEveryWorkRecord() {
        val recents = RecentInteractionsMapping.rows(records, null, timeLabel = { it })
        assertEquals(listOf("home"), recents.map { it.id })
        val search = UnifiedShellSearch.sections(UnifiedSearchQuery(""), UnifiedSearchSources(conversations = records))
        val labels = search.flatMap { it.rows }.map { it.label }
        assertEquals(listOf("Human chat"), labels)
        assertFalse(records.first { it.id == "work-a" }.isMessageTarget)
    }
}
