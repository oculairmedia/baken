package com.letta.mobile.ui.chat.session

import com.letta.mobile.data.shellstate.drafts.ComposerDraftAutosave
import com.letta.mobile.data.shellstate.drafts.RecordingComposerDrafts
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The timeline port keeps its draft on the host: restored on open, saved while typing, removed once sent. */
@OptIn(ExperimentalCoroutinesApi::class)
class TimelineChatSessionDraftsTest {
    private val target = TimelineChatTarget(agentId = "agent-1", agentName = "Nora", conversationId = "conv-1")

    @Test
    fun aSavedDraftComesBackWhenTheConversationOpens() = runTest {
        val host = RecordingComposerDrafts(mapOf("conv-1" to "half a thought"))
        val port = port(host)
        runCurrent()
        assertEquals("half a thought", port.composer.value.text)
        assertTrue(host.writes.isEmpty(), "restoring is not a write")
    }

    @Test
    fun aDraftReadLaterNeverOverwritesWhatWasTyped() = runTest {
        val host = RecordingComposerDrafts(initial = null)
        val port = port(host)
        runCurrent()
        port.actions.updateComposerText("typed first")
        host.held.value = mapOf("conv-1" to "older draft")
        runCurrent()
        assertEquals("typed first", port.composer.value.text)
    }

    @Test
    fun typingIsSavedAfterTheDebounce() = runTest {
        val host = RecordingComposerDrafts()
        val port = port(host)
        runCurrent()
        port.actions.updateComposerText("hello")
        advanceTimeBy(ComposerDraftAutosave.WRITE_DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("hello", host.valueOf("conv-1"))
    }

    @Test
    fun aSuccessfulSendRemovesTheSavedDraft() = runTest {
        val host = RecordingComposerDrafts()
        val session = FakeTimelineChatSession()
        val port = port(host, session)
        runCurrent()
        port.actions.updateComposerText("hello")
        advanceTimeBy(ComposerDraftAutosave.WRITE_DEBOUNCE_MS + 1)
        runCurrent()
        port.actions.send()
        runCurrent()
        assertEquals(listOf("hello"), session.sends.map { it.first })
        assertNull(host.valueOf("conv-1"))
    }

    @Test
    fun aFailedSendKeepsTheSavedDraftForRecovery() = runTest {
        val host = RecordingComposerDrafts()
        val session = FakeTimelineChatSession(sendFailure = IllegalStateException("offline"))
        val port = port(host, session)
        runCurrent()
        port.actions.updateComposerText("hello")
        advanceTimeBy(ComposerDraftAutosave.WRITE_DEBOUNCE_MS + 1)
        runCurrent()
        port.actions.send()
        runCurrent()
        assertEquals("hello", host.valueOf("conv-1"))
    }

    private fun TestScope.port(
        drafts: RecordingComposerDrafts,
        session: FakeTimelineChatSession = FakeTimelineChatSession(),
    ): TimelineChatSessionPort {
        val port = TimelineChatSessionPort(session, target, backgroundScope, TimelineChatSessionOptions(drafts = drafts))
        backgroundScope.launch { port.uiState.collect {} }
        backgroundScope.launch { port.composer.collect {} }
        return port
    }
}
