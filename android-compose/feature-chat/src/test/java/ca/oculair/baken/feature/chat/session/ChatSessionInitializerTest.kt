package ca.oculair.baken.feature.chat.session
import ca.oculair.baken.feature.chat.render.*
import ca.oculair.baken.ui.chat.render.*

import ca.oculair.baken.data.channel.CurrentConversationTracker
import ca.oculair.baken.data.repository.SettingsRepository
import ca.oculair.baken.feature.chat.coordination.ChatConversationCoordinator
import ca.oculair.baken.feature.chat.coordination.ChatRunExpansionState
import ca.oculair.baken.feature.chat.coordination.ChatSessionResolver
import ca.oculair.baken.feature.chat.coordination.ChatComposerController
import ca.oculair.baken.feature.chat.state.ChatBannerController
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionInitializerTest {
    @Test
    fun `blank agent marks ui error and skips ready-session bootstrap`() = runTest {
        val harness = Harness(scope = this, agentId = "")

        harness.initializer.run()
        advanceUntilIdle()

        assertEquals("No agent selected", harness.uiState.value.error)
        assertFalse(harness.seededAgentName)
        assertFalse(harness.observedAgentName)
        verify(exactly = 0) { harness.runExpansionState.hydrateUiState() }
    }

    @Test
    fun `initializer cannot clear visibility or independently resume a conversation`() = runTest {
        val harness = Harness(
            scope = this,
            resumeRecentEnabled = true,
        )
        coEvery {
            harness.sessionResolver.resolveMostRecentConversation("agent-1", 123L)
        } returns "conv-recent"

        harness.currentConversationTracker.setCurrent("owner-visible")
        harness.initializer.run()
        advanceUntilIdle()

        assertEquals("owner-visible", harness.currentConversationTracker.current)
        assertEquals(1, harness.resolveRequests)
        coVerify(exactly = 0) {
            harness.sessionResolver.resolveMostRecentConversation("agent-1", 123L)
        }
        verify(exactly = 0) { harness.conversationCoordinator.setActiveConversationId(any()) }
    }

    private class Harness(
        scope: kotlinx.coroutines.CoroutineScope,
        val agentId: String = "agent-1",
        resumeRecentEnabled: Boolean? = null,
    ) {
        val settingsRepository: SettingsRepository = mockk(relaxed = true)
        val sessionResolver: ChatSessionResolver = mockk(relaxed = true)
        val conversationCoordinator: ChatConversationCoordinator = mockk(relaxed = true)
        val uiState = MutableStateFlow(ChatUiState())
        val runExpansionState = mockk<ChatRunExpansionState>(relaxed = true)
        val bannerController = ChatBannerController(uiState, ChatComposerController())
        val currentConversationTracker = CurrentConversationTracker()
        var refreshedAgentsCount = 0
        var seededAgentName = false
        var observedAgentName = false
        var resolveRequests = 0

        val initializer = ChatSessionInitializer(
            scope = scope,
            agentId = agentId,
            settingsRepository = settingsRepository,
            bannerController = bannerController,
            runExpansionState = runExpansionState,
            refreshAvailableAgents = { refreshedAgentsCount++ },
            prepareChat = {
                seededAgentName = true
                observedAgentName = true
            },
            openConversation = { conversationCoordinator.recordOpenRequested(); resolveRequests++ },
        )

        init {
            every { settingsRepository.activeConfigChanges } returns emptyFlow()
            every { settingsRepository.observeResumeRecentConversation() } returns when (resumeRecentEnabled) {
                null -> emptyFlow()
                else -> flowOf(resumeRecentEnabled)
            }
            coEvery { sessionResolver.resolveMostRecentConversation(any(), any()) } returns null
            every { runExpansionState.hydrateUiState() } returns Unit
        }
    }
}
