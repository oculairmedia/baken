package com.letta.mobile.feature.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.feature.chat.coordination.ChatProjectBindings
import com.letta.mobile.feature.chat.coordination.ChatComposerState
import com.letta.mobile.feature.chat.screen.AdminChatViewModel
import com.letta.mobile.feature.chat.screen.AgentScaffoldMainContent
import com.letta.mobile.feature.chat.screen.AgentScaffoldRuntimeState
import com.letta.mobile.feature.chat.screen.AgentScaffoldTestTags
import com.letta.mobile.feature.chat.screen.AgentScaffoldBodyParams
import com.letta.mobile.ui.chat.render.ChatUiState
import com.letta.mobile.ui.chat.render.ConversationState
import com.letta.mobile.ui.chat.render.ProjectChatContext
import com.letta.mobile.ui.theme.ChatBackground
import com.letta.mobile.ui.test.setLettaTestContent
import io.mockk.every
import io.mockk.mockk
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-mdpi")
@Tag("integration")
class AgentScaffoldMainContentLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun noProjectOverflowingListStartsBelowTopbarInsetAndComposerStaysAtBottom() {
        setContent(project = null)

        assertLayout(inset = 40, minimumChatTop = 40)
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(19)
        composeRule.onNodeWithText("overflow-message-0").assertIsDisplayed()
        val scrolledChat = composeRule.onNodeWithTag(AgentScaffoldTestTags.CHAT_SCREEN_CONTENT)
            .fetchSemanticsNode().boundsInRoot
        assertTrue("scrolled viewport must remain below the header", scrolledChat.top >= 40f)
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        assertLayout(inset = 40, minimumChatTop = 40)
    }

    @Test
    fun projectTrayConsumesTopbarInsetOnceWhileCollapsedAndExpanded() {
        setContent(project = ProjectChatContext(identifier = "layout-project", name = "Layout Project"))

        val collapsedTray = composeRule.onAllNodesWithTag(AgentScaffoldTestTags.PROJECT_CONTEXT_CARD)
            .fetchSemanticsNodes().first().boundsInRoot
        val collapsedChat = composeRule.onNodeWithTag(AgentScaffoldTestTags.CHAT_SCREEN_CONTENT)
            .fetchSemanticsNode().boundsInRoot
        assertEquals(40f, collapsedTray.top, 1f)
        assertTrue("chat must follow the collapsed project tray", collapsedChat.top >= collapsedTray.bottom)

        composeRule.onNodeWithText("Details").performClick()
        val expandedTray = composeRule.onAllNodesWithTag(AgentScaffoldTestTags.PROJECT_CONTEXT_CARD)
            .fetchSemanticsNodes().first().boundsInRoot
        val expandedChat = composeRule.onNodeWithTag(AgentScaffoldTestTags.CHAT_SCREEN_CONTENT)
            .fetchSemanticsNode().boundsInRoot
        assertTrue("Details must actually expand the tray", expandedTray.height > collapsedTray.height)
        assertEquals(40f, expandedTray.top, 1f)
        assertTrue("chat must follow the expanded project tray: chat=$expandedChat tray=$expandedTray", expandedChat.top >= expandedTray.bottom)
        assertTrue("expanded tray must not consume the topbar inset twice", expandedTray.top < 80f)
        composeRule.onAllNodesWithTag(AgentScaffoldTestTags.PROJECT_CONTEXT_CARD)
            .get(0)
            .performClick()
        assertLayout(inset = 40, minimumChatTop = collapsedTray.bottom.toInt())
    }

    private fun assertLayout(inset: Int, minimumChatTop: Int) {
        val chat = composeRule.onNodeWithTag(AgentScaffoldTestTags.CHAT_SCREEN_CONTENT)
            .fetchSemanticsNode().boundsInRoot
        assertTrue("chat viewport paints into header: $chat", chat.top >= minimumChatTop)
        val newest = composeRule.onNodeWithText("overflow-message-19").fetchSemanticsNode().boundsInRoot
        assertTrue("overflowing list content paints into header: $newest", newest.top >= inset)
        val composer = composeRule.onNodeWithText("Type a message…").fetchSemanticsNode().boundsInRoot
        assertTrue("composer must remain inside the bottom edge: $composer", composer.bottom <= 640f)
    }

    private fun setContent(project: ProjectChatContext?) {
        val viewModel = mockk<AdminChatViewModel>(relaxed = true)
        val bodyParams = mockk<AgentScaffoldBodyParams>(relaxed = true)
        val state = mockk<AgentScaffoldRuntimeState>(relaxed = true)
        val uiState = ChatUiState(
            conversationState = ConversationState.Ready("layout-conversation"),
            messages = persistentListOf(*Array(20) { index ->
                UiMessage(
                    id = "layout-message-$index",
                    role = "user",
                    content = "overflow-message-$index",
                    timestamp = "2026-05-01T12:00:00Z",
                )
            }),
            isLoadingMessages = false,
            agentName = "Layout Agent",
        )
        every { viewModel.uiState } returns MutableStateFlow(uiState)
        every { viewModel.availableAgents } returns MutableStateFlow(emptyList())
        every { viewModel.activeAgent } returns MutableStateFlow(null)
        every { viewModel.llmModels } returns MutableStateFlow(emptyList())
        every { viewModel.favoriteAgentId } returns MutableStateFlow(null)
        every { viewModel.pinnedAgentIds } returns MutableStateFlow(emptySet())
        every { viewModel.activeBackendLabel } returns MutableStateFlow(null)
        every { viewModel.composerState } returns MutableStateFlow(ChatComposerState())
        every { viewModel.chatFontScale } returns MutableStateFlow(1f)
        every { viewModel.chatBackground } returns MutableStateFlow(ChatBackground.Default)
        every { viewModel.hapticsEnabled } returns MutableStateFlow(false)
        every { viewModel.agentId } returns AgentId("layout-agent")
        every { viewModel.conversationId } returns null
        every { viewModel.projectContext } returns project
        val projectExpanded = mutableStateOf(false)
        every { bodyParams.projectUi.isProjectInfoExpanded } answers { projectExpanded.value }
        every { bodyParams.projectUi.onProjectInfoExpandedChange } returns { expanded ->
            projectExpanded.value = expanded
        }
        every { bodyParams.viewModel } returns viewModel
        every { state.params } returns bodyParams
        every { state.uiState } returns uiState
        every { state.projectContext } returns project
        every { state.chatBackground } returns ChatBackground.Default
        every { state.projectBindings } returns mockk<ChatProjectBindings>(relaxed = true)

        composeRule.setLettaTestContent {
            Box(Modifier.size(360.dp, 640.dp)) {
                AgentScaffoldMainContent(
                    state = state,
                    paddingValues = PaddingValues(top = 40.dp),
                )
            }
        }
    }
}
