@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.timeline.rows

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.runtime.TurnFailureNotices
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.modelcontrol.testModelPicker
import ca.oculair.baken.ui.chat.surface.ambient.LocalOpenProviderLogin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Wait for the error text to lay out above its action before clicking or checking for a missing action. */
class ChatRowErrorActionUiTest {
    private val prompt = message("u-1", "user", "summarise the repo")

    private fun error(text: String) =
        UiMessage(id = ERROR_ID, role = "assistant", content = text, timestamp = "2026-10-08T10:00:00Z", isError = true)

    @Test
    fun invalidKeyOpensLoginInsteadOfResendingOrShowingJson() {
        checkLoginRow("""401 {"type":"authentication_error","message":"invalid x-api-key","request_id":"private"}""")
    }

    @Test
    fun phoneAppServerFailureRendersLoginAction() {
        val body = """
            {
              "error": {
                "error": {
                  "type": "llm_error",
                  "message": "authentication_error",
                  "detail": "authentication_error"
                },
                "run_id": "local-run-1"
              }
            }
        """.trimIndent()
        val notice = checkNotNull(TurnFailureNotices.forFailedTerminal(body, false, kindHint = "app_server_error"))
        checkLoginRow(notice.message)
    }

    private fun checkLoginRow(body: String) = runComposeUiTest {
        val actions = RecordingChatActions()
        var logins = 0
        val login: () -> Unit = { logins++ }
        setContent {
            CompositionLocalProvider(LocalOpenProviderLogin provides login) {
                MaterialTheme { ChatMessageRow(error(body), newest(), callbacks(actions, lastPrompt = prompt)) }
            }
        }
        awaitText(TurnFailureNotices.messageFor("provider_login"))
        onNodeWithText("request_id", substring = true).assertDoesNotExist()
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertTextEquals("Update API key").performClick()
        runOnIdle {
            assertEquals(1, logins)
            assertTrue(actions.sent.isEmpty() && actions.reruns.isEmpty())
        }
    }

    @Test
    fun aRateLimitOffersRetryWhichRerunsTheLastPrompt() = runComposeUiTest {
        val actions = RecordingChatActions()
        val notice = TurnFailureNotices.messageFor("rate_limited")
        setContent {
            MaterialTheme {
                ChatMessageRow(
                    error(notice),
                    newest(),
                    callbacks(actions, lastPrompt = prompt),
                )
            }
        }
        awaitText(notice)
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertTextEquals("Retry").performClick()
        runOnIdle { assertEquals(listOf(prompt), actions.reruns) }
    }

    @Test
    fun withoutRerunRetrySendsThePromptTextAgain() = runComposeUiTest {
        val actions = RecordingChatActions()
        val notice = "fetch failed: ECONNRESET"
        setContent {
            MaterialTheme {
                ChatMessageRow(
                    error(notice),
                    rowContext(capabilities = ChatSurfaceCapabilities(rerun = false), newestMessageId = ERROR_ID),
                    callbacks(actions, lastPrompt = prompt),
                )
            }
        }
        awaitText(notice)
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertTextEquals("Retry").performClick()
        runOnIdle { assertEquals(listOf("summarise the repo"), actions.sent) }
    }

    @Test
    fun losingTheConnectionExplainsHowToCheckTheTurnWithoutOfferingToResend() {
        val notice = TurnFailureNotices.messageFor(TurnFailureNotices.CONNECTION_LOST_KIND)
        for (width in listOf(360, 700, 760, 1200)) {
            runDesktopComposeUiTest(width = width, height = 800) {
                setContent {
                    MaterialTheme {
                        ChatMessageRow(error(notice), newest(), callbacks(RecordingChatActions(), lastPrompt = prompt))
                    }
                }
                awaitText(notice)
                onNodeWithText("may still be running on the host", substring = true).assertIsDisplayed()
                onNodeWithText("Reconnect to check it or use Stop", substring = true).assertIsDisplayed()
                onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertDoesNotExist()
            }
        }
    }

    @Test
    fun aCreditLimitOffersTheModelPicker() = runComposeUiTest {
        val picker = testModelPicker()
        val notice = TurnFailureNotices.messageFor("credit_limit")
        setContent {
            MaterialTheme {
                ChatMessageRow(
                    error(notice),
                    newest(),
                    callbacks(RecordingChatActions(), host = ChatSurfaceHost(modelPicker = picker)),
                )
            }
        }
        awaitText(notice)
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertTextEquals("Switch model").performClick()
        runOnIdle { assertTrue(picker.pickerOpen) }
    }

    @Test
    fun aFullContextWindowPutsCompactInTheDraft() = runComposeUiTest {
        val actions = RecordingChatActions()
        val notice = TurnFailureNotices.messageFor("context_window_exceeded")
        assertTrue(notice.contains("phone's model"))
        assertTrue(notice.contains("New chat"))
        assertTrue(notice.contains("another model"))
        setContent {
            MaterialTheme {
                ChatMessageRow(error(notice), newest(), callbacks(actions))
            }
        }
        awaitText(notice)
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertTextEquals("Compact").performClick()
        runOnIdle { assertEquals(listOf(COMPACT_COMMAND), actions.texts) }
    }

    @Test
    fun anUnknownErrorKeepsTheGenericBubble() = runComposeUiTest {
        val notice = TurnFailureNotices.GENERIC_MESSAGE
        setContent {
            MaterialTheme { ChatMessageRow(error(notice), newest(), callbacks(RecordingChatActions())) }
        }
        awaitText(notice)
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertDoesNotExist()
    }

    @Test
    fun switchModelIsHiddenWhenThePageCannotOpenThePicker() = runComposeUiTest {
        val notice = TurnFailureNotices.messageFor("model_not_supported")
        setContent {
            MaterialTheme {
                ChatMessageRow(error(notice), newest(), callbacks(RecordingChatActions()))
            }
        }
        awaitText(notice)
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertDoesNotExist()
    }

    @Test
    fun anOlderErrorOffersNoAction() = runComposeUiTest {
        // ckmub.1 (S4): Retry re-sends the newest prompt, so only the newest error offers it.
        val notice = TurnFailureNotices.messageFor("rate_limited")
        setContent {
            MaterialTheme {
                ChatMessageRow(error(notice), rowContext(newestMessageId = null), callbacks(RecordingChatActions(), lastPrompt = prompt))
            }
        }
        awaitText(notice)
        onNodeWithTag(ChatRowTestTags.ERROR_ACTION).assertDoesNotExist()
    }

    private fun newest() = rowContext(newestMessageId = ERROR_ID)

    private fun callbacks(
        actions: RecordingChatActions,
        host: ChatSurfaceHost = ChatSurfaceHost(),
        lastPrompt: UiMessage? = null,
    ) = ChatRowCallbacks(actions = actions, host = host, onImageTap = { _, _ -> }, lastPrompt = { lastPrompt })

    private companion object {
        const val ERROR_ID = "e-1"
    }
}
