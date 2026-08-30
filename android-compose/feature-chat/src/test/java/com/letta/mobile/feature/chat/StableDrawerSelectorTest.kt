package com.letta.mobile.feature.chat

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.letta.mobile.feature.chat.screen.AgentScaffoldTestTags
import com.letta.mobile.feature.chat.screen.DrawerContent
import com.letta.mobile.feature.chat.screen.DrawerNavigationCallbacks
import com.letta.mobile.ui.chat.render.ContextWindowUiState
import com.letta.mobile.ui.test.setLettaTestContent
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StableDrawerSelectorTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun conversationsActionHasOneTagAndFiresCallback() {
        var called = false
        composeDrawer(DrawerNavigationCallbacks(onNavigateToConversations = { called = true }))

        composeRule.onAllNodesWithTag(AgentScaffoldTestTags.DRAWER_CONVERSATIONS).assertCountEquals(1)
        composeRule.onNodeWithTag(AgentScaffoldTestTags.DRAWER_CONVERSATIONS).performScrollTo().performClick()
        assertTrue("Conversations callback should fire", called)
    }

    @Test
    fun adminActionHasOneTagAndFiresCallback() {
        var called = false
        composeDrawer(DrawerNavigationCallbacks(onNavigateToAdmin = { called = true }))

        composeRule.onAllNodesWithTag(AgentScaffoldTestTags.DRAWER_ADMIN).assertCountEquals(1)
        composeRule.onNodeWithTag(AgentScaffoldTestTags.DRAWER_ADMIN).performScrollTo().performClick()
        assertTrue("Admin callback should fire", called)
    }

    private fun composeDrawer(navigation: DrawerNavigationCallbacks) {
        composeRule.setLettaTestContent(useChatTheme = false) {
            DrawerContent(
                agentName = "SelectorBot",
                agentId = "agent-selector-1",
                activeBackendLabel = "letta.test",
                currentModel = null,
                contextWindow = ContextWindowUiState(),
                chatMode = "interactive",
                onChatModeSelected = {},
                onModelTap = {},
                conversations = emptyList(),
                currentConversationId = null,
                onNewConversation = {},
                onConversationSelected = {},
                onEditAgent = {},
                onResetMessages = {},
                onRefreshContextWindow = {},
                navigation = navigation,
                onClose = {},
            )
        }
    }
}
