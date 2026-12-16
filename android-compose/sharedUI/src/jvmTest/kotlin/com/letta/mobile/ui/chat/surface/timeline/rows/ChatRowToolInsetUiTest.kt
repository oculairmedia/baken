@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.chat.surface.timeline.rows

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.chat.tools.ToolArgumentField
import com.letta.mobile.data.chat.tools.ToolInset
import kotlin.test.Test

class ChatRowToolInsetUiTest {
    @Test
    fun rawFallbackTextOpensOnlyFromItsExplicitDetail() = runComposeUiTest {
        val raw = "line one\nline two"
        setContent { MaterialTheme { ToolInsetView(ToolInset.Text(raw)) } }

        onNodeWithText(raw).assertDoesNotExist()
        onNodeWithText("Open full output").assertIsDisplayed().performClick()
        onNodeWithText("line one").assertIsDisplayed()
        onNodeWithText("line two").assertIsDisplayed()
    }

    @Test
    fun argumentsStayStructuredWhileTheirResultOpensOnDemand() = runComposeUiTest {
        val rawResult = "unstructured result"
        setContent {
            MaterialTheme {
                ToolInsetView(
                    ToolInset.Arguments(
                        fields = listOf(ToolArgumentField("path", "/workspace/readme.md")),
                        result = rawResult,
                    ),
                )
            }
        }

        onNodeWithText("path").assertIsDisplayed()
        onNodeWithText("/workspace/readme.md").assertIsDisplayed()
        onNodeWithText(rawResult).assertDoesNotExist()
        onNodeWithText("Open full output").performClick()
        onNodeWithText(rawResult).assertIsDisplayed()
    }

    @Test
    fun worktreeFactsStayVisibleWhileScriptAndRawResultNeedDisclosure() = runComposeUiTest {
        val detail = "Script:\necho prepare\n\nRaw result:\n{\\\"branch\\\":\\\"letta/ui\\\"}"
        setContent {
            MaterialTheme {
                ToolInsetView(
                    ToolInset.Arguments(
                        fields = listOf(
                            ToolArgumentField("Path", "/opt/worktree"),
                            ToolArgumentField("Branch", "letta/ui"),
                        ),
                        result = detail,
                    ),
                )
            }
        }

        onNodeWithText("Path").assertIsDisplayed()
        onNodeWithText("/opt/worktree").assertIsDisplayed()
        onNodeWithText("echo prepare").assertDoesNotExist()
        onNodeWithText("Open full output").performClick()
        onNodeWithText("echo prepare").assertIsDisplayed()
        onNodeWithText("Raw result:").assertIsDisplayed()
    }
}
