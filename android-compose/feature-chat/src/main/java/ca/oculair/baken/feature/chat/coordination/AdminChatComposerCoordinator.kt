package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.ui.chat.render.AppContextSend
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.AskUserQuestion
import ca.oculair.baken.data.model.BackendKind
import ca.oculair.baken.data.model.GoalStatus
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.repository.api.ISlashCommandRepository
import ca.oculair.baken.feature.chat.send.ChatSendContext
import ca.oculair.baken.feature.chat.send.ChatSendStrategySelector
import ca.oculair.baken.feature.chat.state.ChatBannerController
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.GoalStatusUi
import ca.oculair.baken.ui.chat.render.ConversationState


internal class AdminChatComposerCoordinator(
    private val scope: CoroutineScope,
    private val composerController: ChatComposerController,
    private val chatSendStrategySelector: ChatSendStrategySelector,
    private val chatBannerController: ChatBannerController,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val agentId: AgentId,
    private val explicitConversationId: String?,
    private val backendKind: () -> BackendKind,
    private val slashCommandRepository: ISlashCommandRepository,
    private val isStreaming: () -> Boolean,
    private val pendingUserInput: () -> PendingUserInput? = { null },
    private val submitUserInput: (PendingUserInput, String) -> Unit = { _, _ -> },
    private val projectContextAvailable: Boolean,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private var lateFrameJob: Job? = null

    val state: StateFlow<ChatComposerState> = composerController.state

    fun addAttachment(image: MessageContentPart.Image): Boolean =
        composerController.addAttachment(image)

    fun removeAttachment(index: Int) {
        composerController.removeAttachment(index)
    }

    fun updateInputText(text: String) {
        composerController.updateText(text)
    }

    fun setSlashCommands(commands: List<ca.oculair.baken.data.model.SlashCommand>) {
        composerController.setSlashCommands(commands)
    }

    fun insertSlashCommand(command: ca.oculair.baken.data.model.SlashCommand) {
        composerController.insertSlashCommand(command)
    }

    fun reportComposerError(message: String) {
        chatBannerController.showComposerError(message)
    }

    fun clearComposerError() {
        chatBannerController.clearComposerError()
    }

    fun handleComposerTextChanged(newText: String): ChatComposerEffect? {
        val composer = state.value
        return if (newText.endsWith("\n") && composer.hasSendableContent) {
            submitComposer(composer.inputText)
        } else {
            updateInputText(newText)
            null
        }
    }

    fun submitComposer(
        text: String = state.value.inputText,
        app: AppContextSend = AppContextSend.None,
    ): ChatComposerEffect? {
        val trimmed = text.trim()
        val firstToken = trimmed.substringBefore(' ').substringBefore('\n')
        if (firstToken == "/goal") {
            composerController.clearText()
            scope.launch {
                slashCommandRepository.executeGoalCommand(agentId.value, trimmed)
                    .onSuccess { message ->
                        chatBannerController.showComposerError("Goal: $message")
                        slashCommandRepository.getGoalStatus(agentId.value).onSuccess { status ->
                            uiState.update { it.copy(goalStatus = status.goal?.toUi(), isGoalStatusLoading = false) }
                        }.onFailure {
                            uiState.update { it.copy(isGoalStatusLoading = false) }
                        }
                    }
                    .onFailure { err -> chatBannerController.showComposerError(err.message ?: "Goal command failed") }
            }
            return null
        }
        return when (ChatSlashCommandParser.parse(text, projectContextAvailable = projectContextAvailable)) {
            ChatSlashCommand.Bug -> {
                composerController.clearText()
                ChatComposerEffect.OpenBugReport
            }
            null -> {
                val pending = pendingUserInput()
                if (pending != null && trimmed.isNotBlank()) {
                    submitUserInput(pending, pending.encodeAnswer(trimmed))
                    composerController.clearText()
                } else if (uiState.value.isCancellingRun) {
                    // letta-mobile-lgns8.19: sends are REJECTED (not queued)
                    // while a stop is in flight — matching the existing
                    // "no free-form steering during an active run" convention.
                    composerController.setError(STOPPING_SEND_BLOCKED_MESSAGE)
                } else {
                    sendMessage(text, app)
                }
                null
            }
        }
    }

    internal data class PendingUserInput(
        val requestId: String,
        val toolCallId: String,
        val arguments: String?,
        val question: String,
    ) {
        fun encodeAnswer(answer: String): String = AskUserQuestion.encodeAnswerReason(
            AskUserQuestion.buildUpdatedInput(arguments, mapOf(question to listOf(answer))),
        )
    }

    fun sendMessage(text: String) = sendMessage(text, AppContextSend.None)

    /** Whether a send can go out now; otherwise says why not. */
    private fun canSendNow(): Boolean {
        // letta-mobile-lgns8.19: the stop is not confirmed yet — the server turn
        // is still live, so a send now is exactly the interleaving the bead
        // reports. Reject with a specific message rather than queueing.
        if (uiState.value.isCancellingRun) {
            chatBannerController.showComposerError(STOPPING_SEND_BLOCKED_MESSAGE)
            return false
        }
        when (uiState.value.conversationState) {
            ConversationState.Loading -> chatBannerController.showConversationStillLoading()
            is ConversationState.Error -> chatBannerController.showRetryConversationLoadBeforeSend()
            ConversationState.NoConversation, is ConversationState.Ready -> return true
        }
        return false
    }

    private fun sendMessage(text: String, app: AppContextSend) {
        if (!canSendNow()) return
        val draft = composerController.payloadForSend(text) ?: return
        if (Telemetry.isTimelineOpenTraceEnabled()) Telemetry.measure("InteractiveSend", "submitted") {}
        val payload = draft.copy(text = app.wire(draft.text))
        // letta-mobile-1n5py / by4vm.110.6: every backend's channel route queues a send made during a turn.
        if (isStreaming()) {
            queueMessagePayload(payload)
        } else {
            sendMessagePayload(payload.text, payload.attachments)
        }
        app.sent(draft.text)
    }

    /**
     * The turn ahead keeps running, so none of the new-turn bookkeeping below applies: its cancel
     * watcher, banners and send epoch belong to it until its terminal.
     */
    private fun queueMessagePayload(payload: ComposerSendPayload) {
        chatSendStrategySelector.send(payload.text, payload.attachments, chatSendContext())
    }

    /**
     * letta-mobile-1n5py: a queued message is about to become a new turn outside [sendMessage]
     * (Send now, Resume). Retire the previous turn's cancel watcher first, or its ghost-resume
     * guard would read the new turn's first frames as the stopped turn's tail and clear them.
     */
    fun beginQueuedTurn() = retireCancel()

    /** A new turn starts: the previous one's stop bookkeeping must never touch it. */
    private fun retireCancel() {
        lateFrameJob?.cancel()
        lateFrameJob = null
        chatBannerController.clearCancelling()
    }

    fun rerunMessage(message: UiMessage) {
        val text = message.content.trim()
        if (message.role != "user" || text.isBlank()) return
        sendMessagePayload(text, emptyList())
    }

    private fun sendMessagePayload(
        text: String,
        attachments: List<MessageContentPart.Image>,
    ) {
        // letta-mobile-lgns8.19: a new turn starts here — retire any cancel
        // bookkeeping from the previous one so "stopping…" can never leak.
        retireCancel()
        // letta-mobile-aujte: a failed-turn banner from a PRIOR turn must not
        // survive into a new one — without this, ChatUiState.error is sticky
        // forever (TurnFailureNotices only ever SETS it; nothing else in the
        // send path cleared it), so a successful turn still rendered under a
        // stale red error banner from turns ago.
        chatBannerController.clearError()
        val context = chatSendContext()
        chatSendStrategySelector.send(text, attachments, context)
    }

    fun chatSendContext() = ChatSendContext(
        explicitConversationId = explicitConversationId,
        backendKind = backendKind(),
    )

    private fun GoalStatus.toUi() = GoalStatusUi(
        objective = objective,
        status = status.wireValue,
        activeTimeSeconds = activeTimeSeconds,
        tokensUsed = tokensUsed,
        tokenBudget = tokenBudget,
    )

    /**
     * Ghost-resume guard: for a short window after a CANCELLED turn's terminal,
     * any frame that tries to re-open the streaming UI without a new user send
     * belongs to the turn that was just killed. Drop it back to idle and
     * telemeter instead of letting the dead turn's tail render as a live reply.
     * A real new turn ([retireCancel]) stands this watcher down.
     */
    fun guardAgainstLateFrames() {
        lateFrameJob?.cancel()
        val endedAt = nowMs()
        lateFrameJob = scope.launch {
            withTimeoutOrNull(LATE_FRAME_SUPPRESSION_WINDOW_MS.milliseconds) {
                uiState.collect { state ->
                    if (!state.isStreaming) return@collect
                    Telemetry.event(
                        TELEMETRY_TAG,
                        "interrupt.lateFrameSuppressed",
                        "sinceTerminalMs" attr (nowMs() - endedAt),
                        "agentId" attr agentId.value,
                        "conversationId" attr explicitConversationId,
                        level = Telemetry.Level.WARN,
                    )
                    chatBannerController.forceClearStreamingAfterInterrupt()
                }
            }
        }
    }

    internal companion object {
        const val STOPPING_SEND_BLOCKED_MESSAGE =
            "Stopping the current run — wait for it to finish before sending another message."

        /** Ghost-resume guard window after a cancelled turn's terminal frame. */
        const val LATE_FRAME_SUPPRESSION_WINDOW_MS = 5_000L

        private const val TELEMETRY_TAG = "AdminChatVM"
    }
}
