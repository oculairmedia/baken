package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.BackendKind
import ca.oculair.baken.data.repository.api.ISlashCommandRepository
import ca.oculair.baken.feature.chat.send.ChatSendStrategySelector
import ca.oculair.baken.feature.chat.state.ChatBannerController
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

class AdminChatComposerCoordinatorStopAbortTest {

    private val testScope = TestScope()
    private val composerController = mockk<ChatComposerController>(relaxed = true)
    private val chatSendStrategySelector = mockk<ChatSendStrategySelector>(relaxed = true)
    private val slashCommandRepository = mockk<ISlashCommandRepository>(relaxed = true)
    private val uiState = MutableStateFlow(ChatUiState())
    private lateinit var bannerController: ChatBannerController
    private lateinit var coordinator: AdminChatComposerCoordinator


    @Before
    fun setup() {
        every { composerController.state } returns MutableStateFlow(ChatComposerState())
        bannerController = ChatBannerController(uiState, composerController)
        coordinator = AdminChatComposerCoordinator(
            scope = testScope,
            composerController = composerController,
            chatSendStrategySelector = chatSendStrategySelector,
            chatBannerController = bannerController,
            uiState = uiState,
            agentId = AgentId("agent_123"),
            explicitConversationId = "conv_123",
            backendKind = { BackendKind.DIRECT_WS },
            slashCommandRepository = slashCommandRepository,
            isStreaming = { uiState.value.isStreaming },
            projectContextAvailable = true,
        )
    }

    private fun beginStreamingTurn() {
        uiState.value = ChatUiState(
            conversationState = ConversationState.Ready("conv_123"),
            isStreaming = true,
            isAgentTyping = true,
        )
    }

    /** The authoritative terminal frame: the only thing allowed to settle the turn. */
    private fun deliverTerminalFrame() {
        uiState.value = uiState.value.copy(isStreaming = false, isAgentTyping = false)
    }

    @Test
    fun `late frames after the cancelled turn's terminal do not reopen streaming`() {
        beginStreamingTurn()
        deliverTerminalFrame()
        coordinator.guardAgainstLateFrames()
        testScope.runCurrent()

        // Ghost resume: the killed turn's tail arrives and tries to re-open the
        // streaming UI without any new user send.
        uiState.value = uiState.value.copy(isStreaming = true, isAgentTyping = true)
        testScope.runCurrent()

        assertFalse("late frame must not resurrect the cancelled turn", uiState.value.isStreaming)
        assertFalse(uiState.value.isAgentTyping)
    }
}
