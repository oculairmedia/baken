package com.letta.mobile.desktop

import com.letta.mobile.data.chat.runtime.NowActiveStatus
import com.letta.mobile.desktop.chat.DesktopChatSurfaceState
import com.letta.mobile.desktop.chat.DesktopConversationSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pure-function coverage for the header identity block's state mapping
 * (letta-mobile-3arhe.1 AC #8). [deriveNowActiveBarPin] is deliberately
 * Compose-free so these run as plain JVM tests without a UI test harness.
 */
class DesktopNowActiveBarTest {

    private fun conversation(
        id: String,
        title: String = "Conversation $id",
        agentName: String = "Agent $id",
        agentId: String? = "agent-$id",
    ) = DesktopConversationSummary(
        id = id,
        title = title,
        agentName = agentName,
        updatedAtLabel = "Just now",
        lastMessagePreview = "preview",
        agentId = agentId,
    )

    private val defaultConversation = conversation("c1")

    private fun surfaceState(
        conversations: List<DesktopConversationSummary>,
        selectedConversationId: String?,
        errorMessage: String? = null,
    ) = DesktopChatSurfaceState(
        conversations = conversations,
        selectedConversationId = selectedConversationId,
        messagesByConversationId = emptyMap(),
        composerText = "",
        isSending = false,
        errorMessage = errorMessage,
        backendLabel = "test-backend",
        sessionGraphId = 0L,
    )

    private fun host(
        thinkingConversationId: String? = null,
        isStreamingReplySelected: Boolean = false,
        avatarStyleByAgentId: Map<String, Int> = emptyMap(),
        fallbackOrbIndex: Int = 0,
        avatarCompanionActive: Boolean = false,
    ) = NowActiveBarHostState(
        thinkingConversationId = thinkingConversationId,
        isStreamingReplySelected = isStreamingReplySelected,
        avatarStyleByAgentId = avatarStyleByAgentId,
        fallbackOrbIndex = fallbackOrbIndex,
        avatarCompanionActive = avatarCompanionActive,
    )

    private fun derivePin(
        conversations: List<DesktopConversationSummary> = listOf(defaultConversation),
        selectedConversationId: String? = conversations.firstOrNull()?.id,
        lastPromptedId: String? = selectedConversationId,
        streamingId: String? = null,
        cancellingId: String? = null,
        errorMessage: String? = null,
        hostState: NowActiveBarHostState = host(),
    ) = deriveNowActiveBarPin(
        lastPromptedId = lastPromptedId,
        streamingId = streamingId,
        cancellingId = cancellingId,
        chatState = surfaceState(
            conversations = conversations,
            selectedConversationId = selectedConversationId,
            errorMessage = errorMessage,
        ),
        host = hostState,
    )

    @Test
    fun noConversationAtAllReturnsNull() {
        assertNull(derivePin(conversations = emptyList()))
    }

    @Test
    fun fallsBackToSelectedConversationWhenNothingWasPrompted() {
        val pin = derivePin(lastPromptedId = null)

        assertEquals("c1", pin?.conversationId)
        assertEquals("Conversation c1", pin?.state?.conversationTitle)
        assertEquals("Agent c1", pin?.state?.agentName)
        assertEquals(NowActiveStatus.Idle, pin?.state?.status)
    }

    @Test
    fun pinsToLastPromptedConversationEvenWhenBrowsingElsewhere() {
        val pin = derivePin(
            conversations = listOf(conversation("c1"), conversation("c2")),
            selectedConversationId = "c2",
            lastPromptedId = "c1",
        )

        // Pinned to the prompted conversation (c1), not the one currently
        // being browsed (c2) — Spotify-style now-playing semantics.
        assertEquals("c1", pin?.conversationId)
        assertEquals("Conversation c1", pin?.state?.conversationTitle)
    }

    @Test
    fun mapsThinkingStatusForThePinnedConversation() {
        val pin = derivePin(hostState = host(thinkingConversationId = "c1"))

        assertEquals(NowActiveStatus.Thinking, pin?.state?.status)
    }

    @Test
    fun mapsErrorStatusOnlyWhenPinnedConversationIsSelected() {
        val pin = derivePin(errorMessage = "boom")

        assertEquals(NowActiveStatus.Error, pin?.state?.status)
    }

    @Test
    fun mapsStoppingStatusFromCancellingId() {
        val pin = derivePin(cancellingId = "c1")

        assertEquals(NowActiveStatus.Stopping, pin?.state?.status)
    }

    @Test
    fun surfacesBackgroundWorkFromADifferentConversation() {
        val pin = derivePin(
            conversations = listOf(
                conversation("c1"),
                conversation("c2", agentName = "Background agent"),
            ),
            hostState = host(thinkingConversationId = "c2"),
        )

        assertEquals("Background agent", pin?.state?.backgroundWorkAgentName)
    }

    @Test
    fun noBackgroundWorkChipWhenTheThinkingConversationIsTheOneAlreadyPinned() {
        val pin = derivePin(hostState = host(thinkingConversationId = "c1"))

        assertNull(pin?.state?.backgroundWorkAgentName)
    }

    @Test
    fun orbIndexPrefersTheAgentStyleOverrideOverTheFallback() {
        val pin = derivePin(
            hostState = host(avatarStyleByAgentId = mapOf("agent-c1" to 4), fallbackOrbIndex = 9),
        )

        assertEquals(4, pin?.state?.orbIndex)
    }

    @Test
    fun orbIndexFallsBackWhenTheAgentHasNoStyleOverride() {
        val pin = derivePin(hostState = host(fallbackOrbIndex = 9))

        assertEquals(9, pin?.state?.orbIndex)
    }

    @Test
    fun avatarCompanionActiveFlowsThroughUnchanged() {
        val pin = derivePin(hostState = host(avatarCompanionActive = true))

        assertEquals(true, pin?.state?.avatarCompanionActive)
    }
}
