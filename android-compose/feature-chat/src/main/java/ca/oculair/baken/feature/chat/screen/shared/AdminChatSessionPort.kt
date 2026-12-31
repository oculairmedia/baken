package ca.oculair.baken.feature.chat.screen.shared

import ca.oculair.baken.data.media.OriginalImage
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.data.composer.Mentionable
import ca.oculair.baken.data.context.ContextWindowUsagePolicy
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.LlmModel
import ca.oculair.baken.data.model.SlashCommand
import ca.oculair.baken.data.repository.modelcontrol.ConversationModelChoices
import ca.oculair.baken.data.repository.modelcontrol.ReasoningEffortChoice
import ca.oculair.baken.data.runtime.RuntimeLiveStatus
import ca.oculair.baken.feature.chat.coordination.ChatComposerState
import ca.oculair.baken.feature.chat.screen.AdminChatViewModel
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatBranchView
import ca.oculair.baken.ui.chat.session.ChatComposerHostInputs
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatExtensionActionState
import ca.oculair.baken.ui.chat.session.ChatModelHandle
import ca.oculair.baken.ui.chat.session.ChatModelSource
import ca.oculair.baken.ui.chat.session.ChatModelUiState
import ca.oculair.baken.ui.chat.session.ChatSessionExtensions
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.DerivedStateFlow
import ca.oculair.baken.ui.chat.session.TimelineChatSessionOptions
import ca.oculair.baken.ui.chat.session.TimelineLocalState
import ca.oculair.baken.ui.chat.session.withChrome
import ca.oculair.baken.ui.chat.session.withExtensions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * letta-mobile-bglj6.1: Android's [ChatSessionPort], binding the shared chat page to the
 * existing [AdminChatViewModel] without moving any of its state.
 *
 * letta-mobile-by4vm.98.4: the chips, the send queue, the composer's commands, mentionables and
 * context usage, A2UI, branching and the live status are the shared extension points
 * ([ChatSessionExtensions]) bound to the ViewModel, as desktop's port binds them to its controller.
 *
 * @param scope the page's scope; the derived flows live exactly as long as it. Never the ViewModel's
 *   (letta-mobile-09m53): this port holds the screen's callbacks, which a rotation must free.
 * @param onOpenBugReport see [AdminChatActions].
 */
internal class AdminChatSessionPort(
    private val viewModel: AdminChatViewModel,
    scope: CoroutineScope,
    onOpenBugReport: () -> Unit = {},
    /** letta-mobile-bzvro.15/.16: navigates to a fork; null leaves fork and edit off. */
    onOpenConversation: ((agentId: String, conversationId: String) -> Unit)? = null,
    /** letta-mobile-bzvro.37: workspace files for the composer's `@` suggestions. */
    fileMentions: Flow<List<Mentionable>> = flowOf(emptyList()),
) : ChatSessionPort {
    override suspend fun originalImage(conversation: String, ref: OriginalImage): UiMediaAttachment? =
        viewModel.originalImage(conversation, ref)

    /** letta-mobile-7mys7: the page can open a fork and the backend can make one. */
    private val branching = onOpenConversation?.let(viewModel::branching)

    private val options = TimelineChatSessionOptions(
        permissionModes = viewModel.permissionModes,
        models = AdminChatModels(viewModel, scope),
        sendQueue = viewModel.sendQueue,
        composerHost = hostInputs(scope, fileMentions),
        backgroundProcesses = viewModel.approvalRelay?.let { relay -> ca.oculair.baken.ui.chat.session.backgroundProcessHost(
            scope, kotlinx.coroutines.flow.combine(relay.deviceStatuses, viewModel.uiState) { statuses, _ ->
                statuses[ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope(
                    viewModel.agentId.value, viewModel.conversationId?.value.orEmpty(),
                )]
            },
            viewModel.uiState.map { viewModel.conversationId?.value?.let {
                ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope(viewModel.agentId.value, it)
            } }, relay::stopBackgroundProcess,
        ) },
        onA2uiAction = viewModel::submitA2uiAction,
        branching = branching,
        attachmentLimits = viewModel.attachmentLimits,
    )
    private val extensions = ChatSessionExtensions(options, scope)

    override val stop = viewModel.chatStop
    override val uiState: StateFlow<ChatUiState> = viewModel.uiState

    /**
     * Send readiness is read from the ViewModel at each emission; its session reducer mirrors
     * every change into [ChatUiState], so sampling on [uiState] stays current.
     */
    override val composer: StateFlow<ChatComposerUiState> =
        combine(viewModel.composerState, viewModel.uiState, extensions.chrome) { typed, _, chrome -> draft(typed).withChrome(chrome) }
            .stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), initialComposer())

    override val actions: ChatActions = AdminChatActions(
        viewModel = viewModel,
        options = options,
        // The ViewModel keeps its own (saved-state) run expansion and error, so the shared local
        // state and error only answer the branch view here.
        state = ChatExtensionActionState(MutableStateFlow(TimelineLocalState()), branchView = ::branchView, error = { null }),
        onOpenBugReport = onOpenBugReport,
        branching = branching,
    )

    /** letta-mobile-bzvro.7: the run state the view model folds from this screen's runtime events. */
    override val liveStatus: StateFlow<RuntimeLiveStatus> = viewModel.liveStatus

    /** Android's own support, with what its extension points turn on (the model switch, branching). */
    override val capabilities: StateFlow<ChatSurfaceCapabilities> =
        DerivedStateFlow(extensions.facts.map(Capabilities::withExtensions)) { Capabilities.withExtensions(extensions.facts.value) }

    private fun initialComposer() = draft(viewModel.composerState.value).withChrome(extensions.chrome.value)

    private fun draft(composer: ChatComposerState) =
        AdminChatComposerMapping.composerUiState(composer, viewModel.canSendMessages, viewModel.attachmentLimits)

    private fun branchView() = viewModel.uiState.value.let { ChatBranchView(it.messages, it.hasMoreOlderMessages) }

    /**
     * The composer's commands, `@` files and context chip. letta-mobile-0ofhc: the chip follows the
     * streamed reading on its own — when the chat opens, after every settled turn, and on a
     * conversation switch — with no drawer tap involved.
     */
    private fun hostInputs(scope: CoroutineScope, fileMentions: Flow<List<Mentionable>>): StateFlow<ChatComposerHostInputs> {
        val usage = AdminChatContextSources(
            agentId = viewModel.agentId.value,
            ui = viewModel.uiState,
            readings = viewModel.contextReadings,
            agent = viewModel.activeAgent,
            models = viewModel.llmModels,
            modelSelections = viewModel.conversationModelSelections,
            breakdown = viewModel.sessionGraph.map { it.contextBreakdown },
        ).contextUsage()
        val slash = viewModel.composerState.map { it.slashCommands }.distinctUntilChanged()
        return combine(slash, usage, fileMentions) { commands, contextUsage, files ->
            ChatComposerHostInputs(hostCommands(commands), files, contextUsage)
        }.stateIn(
            scope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            ChatComposerHostInputs(hostCommands(viewModel.composerState.value.slashCommands), contextUsage = INITIAL_USAGE),
        )
    }

    private fun hostCommands(slash: List<SlashCommand>) = AdminChatComposerMapping.hostCommands(
        slash,
        canFork = branching != null,
        select = viewModel::selectSlashCommand,
        uninstall = viewModel::uninstallSlashCommand,
    )

    companion object {
        private const val STOP_TIMEOUT_MS = 5_000L

        /** The context chip's placeholder until the first reading. */
        private val INITIAL_USAGE = ContextWindowUsagePolicy.cleared()

        val Capabilities = ChatSurfaceCapabilities(
            attachImages = true,
            rerun = true,
            approvals = true,
            modelSwitch = true,
            search = true,
            pagedHistory = true,
            fontScale = true,
            goals = true,
        )
    }
}

/** The conversation's model chip and switch over the ViewModel's agent, models and per-conversation picks. */
internal class AdminChatModels(private val viewModel: AdminChatViewModel, scope: CoroutineScope) : ChatModelSource {
    override val model: StateFlow<ChatModelUiState?> =
        combine(viewModel.activeAgent, viewModel.llmModels, viewModel.conversationModelSelections, ::chip).stateIn(
            scope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            chip(viewModel.activeAgent.value, viewModel.llmModels.value, viewModel.conversationModelSelections.value),
        )

    override fun selectModel(handle: ChatModelHandle, effort: ReasoningEffortChoice) =
        viewModel.updateActiveAgentModel(handle.value, AdminChatComposerMapping.effortSelection(effort))

    private fun chip(agent: Agent?, models: List<LlmModel>, selections: ConversationModelChoices): ChatModelUiState? {
        val conversation = viewModel.conversationId?.value
        return AdminChatComposerMapping.modelUiState(
            AdminChatComposerMapping.ModelInputs(
                agent = agent,
                models = models,
                conversationOverride = conversation?.let(selections.models::get),
                effortsFor = viewModel::reasoningEffortsFor,
                conversationEffort = conversation?.let(selections.efforts::get),
            ),
        )
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
