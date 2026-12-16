@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.chat.runtime.toChatConversationSummary
import com.letta.mobile.data.model.Conversation
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.ui.chat.surface.timeline.rows.RenderRow
import com.letta.mobile.ui.chat.surface.timeline.rows.awaitText
import com.letta.mobile.ui.chat.surface.timeline.rows.single
import com.letta.mobile.ui.shell.rail.ShellRailFocus
import com.letta.mobile.ui.shell.rail.ShellLibraryRailState
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanel
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelActions
import com.letta.mobile.ui.shell.sidebar.ShellConversationMarks
import com.letta.mobile.ui.shell.sidebar.ShellPanelAgent
import com.letta.mobile.ui.shell.sidebar.ShellSidebarInput
import com.letta.mobile.ui.shell.sidebar.ShellSidebarMapping
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class ConversationLanesUiTest {
    @Test
    fun socketFramesIncrementRenderedBadgeWithoutChangingRenderedHome() = runDesktopComposeUiTest(width = 1100, height = 1100) {
        LaneFrameFixture().use { fixture ->
            val selected = mutableStateOf(fixture.home.value)
            renderPanelAndHome(fixture, selected)
            waitUntil(timeoutMillis = 30_000) { fixture.frames.subscriptionCount.value >= 2 }
            onNodeWithText("Inbox · 0").assertIsDisplayed()
            fixture.emit(fixture.home, "Human home message", "home-message")
            waitUntil(timeoutMillis = 30_000) { fixture.homeLoop.state.value.events.isNotEmpty() }
            awaitText("Human home message")
            onNodeWithText("Human home message").assertExists()
            val before = fixture.homeLoop.state.value
            val clientId = "a2a:v1:incoming:sender:recipient"
            fixture.emit(fixture.inbox, "Dispatcher wake", "inbox-message", clientId)
            awaitInboxCount(1)
            onNodeWithText("Inbox · 1").assertIsDisplayed()
            onNodeWithText("Human home message").assertExists()
            onNodeWithText("Dispatcher wake").assertDoesNotExist()
            assertEquals(before, fixture.homeLoop.state.value)
            // Replayed frames do not inflate the count, and opening the inbox advances its persisted cursor.
            fixture.emit(fixture.inbox, "Dispatcher wake", "inbox-message", clientId)
            onNodeWithText("Inbox · 1").performClick()
            runOnIdle { assertEquals(fixture.inbox.value, selected.value) }
            awaitInboxCount(0)
            onNodeWithText("Inbox · 0").assertExists()
            assertEquals(fixture.inbox.value, selected.value)
        }
    }

    @Test
    fun switchingInboxesRetiresThePreviousProjectionAndUnreadItems() = runDesktopComposeUiTest(width = 1100, height = 1100) {
        LaneFrameFixture().use { fixture ->
            val selected = mutableStateOf(fixture.home.value)
            val displayed = mutableStateOf(fixture.inbox)
            renderPanelAndHome(fixture, selected, displayed)
            waitUntil(timeoutMillis = 30_000) { fixture.frames.subscriptionCount.value >= 2 }
            fixture.emit(fixture.inbox, "First inbox item", "first-inbox-message", "a2a:v1:first:sender:recipient")
            awaitInboxCount(1)
            runOnIdle { displayed.value = ConversationId("another-inbox") }
            awaitInboxCount(0)
            onNodeWithText("Inbox · 0").assertExists()
            fixture.emit(fixture.inbox, "Delayed item", "delayed-message", "a2a:v1:delayed:sender:recipient")
            fixture.emit(displayed.value, "Second inbox item", "second-inbox-message", "a2a:v1:second:sender:recipient")
            awaitInboxCount(1)
            onNodeWithText("Inbox · 1").assertExists()
            onNodeWithText("Inbox · 2").assertDoesNotExist()
        }
    }

    private fun ComposeUiTest.awaitInboxCount(count: Int) {
        waitUntil(timeoutMillis = 30_000) {
            onAllNodes(hasText("Inbox · $count")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun ComposeUiTest.renderPanelAndHome(
        fixture: LaneFrameFixture,
        selected: MutableState<String>,
        inbox: MutableState<ConversationId> = mutableStateOf(fixture.inbox),
    ) {
        setContent {
            val rows = listOf(
                Conversation(fixture.home, fixture.agent, summary = "Home", tags = listOf("lane:home")),
                Conversation(inbox.value, fixture.agent, summary = "Inbox", tags = listOf("lane:inbox")),
            ).map { it.toChatConversationSummary() }
            val panel = ShellSidebarMapping.panelState(
                ShellSidebarInput(
                    ShellPanelAgent("Recipient", agentId = fixture.agent.value), conversations = rows,
                    marks = ShellConversationMarks(selectedId = selected.value),
                ),
                Instant.parse("2026-11-02T12:00:00Z"),
            )
            val navigation = ShellWorkspaceNavigation(ShellLibraryRailState(emptyList(), ShellRailFocus()), panel)
            val state = rememberInboxNavigation(
                LettaShellWorkspaceState(ShellWorkspaceHeaderState("Test"), navigation), fixture.session,
            )
            val home by fixture.homeLoop.state.collectAsState()
            MaterialTheme {
                Row(Modifier.size(1000.dp, 900.dp)) {
                    ShellAgentPanel(
                        state.navigation.panel, ShellAgentPanelActions(onConversationSelected = { selected.value = it }),
                        Modifier.size(300.dp, 900.dp),
                    )
                    Column {
                        home.events.mapNotNull { timelineEventToUiMessage(it, fixture.agent.value) }.forEach { RenderRow(single(it)) }
                    }
                }
            }
        }
    }
}
