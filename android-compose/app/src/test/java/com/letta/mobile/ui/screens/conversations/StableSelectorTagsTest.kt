package com.letta.mobile.ui.screens.conversations

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.ui.navigation.AppTestTags
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class StableSelectorTagsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun stableValuesAreDistinctAndResolvableExactlyOnce() {
        val firstRow = AppTestTags.conversationRow(ConversationId("local-conv-1"))
        val secondRow = AppTestTags.conversationRow(ConversationId("local-conv-2"))

        composeRule.setContent {
            // StableSelectorWiringSourceTest separately proves production ownership.
            Column {
                Box(modifier = Modifier.testTag(AppTestTags.SCREEN_CONVERSATIONS))
                Box(modifier = Modifier.testTag(AppTestTags.CONVERSATIONS_FIRST_RUN_WELCOME))
                Box(modifier = Modifier.testTag(firstRow))
                Box(modifier = Modifier.testTag(secondRow))
            }
        }

        composeRule.onAllNodesWithTag(AppTestTags.SCREEN_CONVERSATIONS).assertCountEquals(1)
        composeRule.onAllNodesWithTag(AppTestTags.CONVERSATIONS_FIRST_RUN_WELCOME).assertCountEquals(1)
        composeRule.onAllNodesWithTag(firstRow).assertCountEquals(1)
        composeRule.onAllNodesWithTag(secondRow).assertCountEquals(1)
    }
}
