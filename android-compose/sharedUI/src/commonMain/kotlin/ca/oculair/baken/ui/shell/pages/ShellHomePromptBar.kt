package ca.oculair.baken.ui.shell.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.a2ui.A2uiAction
import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.repository.modelcontrol.ReasoningEffortChoice
import ca.oculair.baken.ui.chat.session.A2uiSnackbarId
import ca.oculair.baken.ui.chat.session.A2uiSurfaceId
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatApprovalAnswer
import ca.oculair.baken.ui.chat.session.ChatComposerCommand
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatMessageId
import ca.oculair.baken.ui.chat.session.ChatModelHandle
import ca.oculair.baken.ui.chat.session.ChatRunId
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatWorkingDirectory
import ca.oculair.baken.ui.chat.surface.ChatSurfacePlatform
import ca.oculair.baken.ui.chat.surface.composer.ChatComposerPanel
import ca.oculair.baken.ui.chat.surface.composer.ComposerInputs

/**
 * The chat composer over a draft of its own, for a page that only hands the text on (Home's prompt
 * bar): the same bar, field and Send as the chat page, in the host's idiom (the Touch bar on touch,
 * the prompt card on pointer). Images, the model, commands and voice stay the chat page's, so their
 * controls hide. [onSubmit] gets the trimmed draft, which then clears.
 */
@Composable
internal fun HomePromptComposer(placeholder: String?, onSubmit: (String) -> Unit, modifier: Modifier = Modifier) {
    var draft by remember { mutableStateOf("") }
    val submit by rememberUpdatedState(onSubmit)
    val actions = remember { promptBarActions(read = { draft }, write = { draft = it }, submit = { submit(it) }) }
    val composer = ChatComposerUiState(text = draft, canSend = draft.isNotBlank(), placeholder = placeholder)
    val inputs = ComposerInputs(
        composer, actions, capabilities = PromptBarCapabilities, inChat = false, platform = PromptBarPlatform,
    )
    ChatComposerPanel(inputs, modifier)
}

/** No keyboard hints: "@ to add files" and "/ for commands" are the chat page's, not the prompt bar's. */
private val PromptBarPlatform = ChatSurfacePlatform(showKeyboardHints = false)

/** Nothing but the draft: no images, model, history or approvals to offer. */
private val PromptBarCapabilities = ChatSurfaceCapabilities(
    attachImages = false,
    rerun = false,
    approvals = false,
    modelSwitch = false,
    pagedHistory = false,
    fontScale = false,
)

/**
 * [ChatActions] over a draft alone ([read] it, [write] it, [submit] a finished one): typing edits it,
 * Send hands it on; everything else has no control on the prompt bar.
 */
private fun promptBarActions(read: () -> String, write: (String) -> Unit, submit: (String) -> Unit): ChatActions = object : ChatActions {
    override fun updateComposerText(text: String) = write(text)

    override fun send(appContext: String): Boolean {
        val text = read().trim()
        if (text.isEmpty()) return false
        write("")
        submit(text)
        return true
    }

    override fun sendText(text: String) {
        text.trim().takeIf { it.isNotEmpty() }?.let(submit)
    }

    override fun attachImage(image: MessageContentPart.Image) = Unit
    override fun removeAttachment(index: Int) = Unit
    override fun reportComposerError(message: String) = Unit
    override fun clearComposerError() = Unit
    override fun runComposerCommand(command: ChatComposerCommand) = Unit
    override fun uninstallComposerCommand(command: ChatComposerCommand) = Unit
    override fun submitA2uiAction(action: A2uiAction) = Unit
    override fun stopRun() = Unit
    override fun rerun(message: UiMessage) = Unit
    override fun submitApproval(answer: ChatApprovalAnswer) = Unit
    override fun dismissA2uiSurface(surfaceId: A2uiSurfaceId) = Unit
    override fun markA2uiSnackbarShown(id: A2uiSnackbarId) = Unit
    override fun retryLoad() = Unit
    override fun clearError() = Unit
    override fun setFontScale(scale: Float) = Unit
    override fun updateSearchQuery(query: String) = Unit
    override fun clearSearch() = Unit
    override fun refreshGoalStatus() = Unit
    override fun continueGoal() = Unit
    override fun cancelQueuedSend(id: QueuedSendId) = Unit
    override fun sendQueuedNow(id: QueuedSendId) = Unit
    override fun resumeSendQueue() = Unit
    override fun toggleRunCollapsed(runId: ChatRunId) = Unit
    override fun toggleReasoningExpanded(messageId: ChatMessageId) = Unit
    override fun loadOlderMessages() = Unit
    override fun releaseOlderMessages() = Unit
    override fun expandTruncatedToolResult(messageId: ChatMessageId) = Unit
    override fun selectModel(handle: ChatModelHandle, effort: ReasoningEffortChoice) = Unit
    override fun changeWorkingDirectory(directory: ChatWorkingDirectory) = Unit
}
