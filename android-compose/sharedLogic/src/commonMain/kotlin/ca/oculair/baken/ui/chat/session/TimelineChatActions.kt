package ca.oculair.baken.ui.chat.session

import ca.oculair.baken.data.model.MessageContentPart

/*
 * letta-mobile-o4ygk.4.5: the page's intents, forwarded to a TimelineChatSessionPort.
 */

/** [ChatActions] over a [TimelineChatSessionPort]; the extension points answer the rest. */
internal class TimelineChatActions(
    private val port: TimelineChatSessionPort,
    options: TimelineChatSessionOptions,
    state: ChatExtensionActionState,
) : ChatExtensionActions(options, state) {
    override fun discardRecoveredContext() = port.updateDraft { it.copy(state = it.state.copy(appContext = "")) }

    override fun updateComposerText(text: String) = port.updateDraft { it.withText(text) }

    override fun send(appContext: String): Boolean = port.sendDraft(appContext)

    override fun sendText(text: String) = port.sendDirect(TimelineSend(text.trim(), emptyList()))

    override fun attachImage(image: MessageContentPart.Image) = port.attachImage(image)

    override fun removeAttachment(index: Int) = port.updateDraft { it.withoutImage(index) }

    override fun reportComposerError(message: String) = port.updateDraft { it.copy(hostError = message) }

    override fun clearComposerError() {
        backgroundProcessErrorClear?.invoke()
        port.updateDraft { it.cleared() }
    }

    override fun stopRun() = port.stopRun()

    override fun updateSearchQuery(query: String) = port.updateSearchQuery(query)

    override fun clearSearch() = port.clearSearch()

    override fun refreshGoalStatus() = port.refreshGoalStatus()

    override fun continueGoal() = port.continueGoal()

    override fun submitApproval(answer: ChatApprovalAnswer) = port.answerApproval(answer)

    override fun retryLoad() = port.retryLoad()
}
