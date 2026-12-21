package ca.oculair.baken.feature.chat.screen

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.CurrentFocus
import ca.oculair.baken.data.shell.CurrentFocusChatMode
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.feature.chat.route.ChatRouteArgs
import ca.oculair.baken.testutil.TestData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOwnershipTest {
    @Test
    fun searchAnchorIsConsumedOnceAndOnlyVisiblePresentationCanRequestTail() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        var model: AdminChatViewModel? = null
        try {
            val targets = mutableListOf<String?>()
            val host = ChatPagingHost().apply {
                openCanonical = { _, _, target, _ ->
                    targets += target
                    ChatPagingPresentation(flowOf(PagingData.empty()), MutableStateFlow(emptyList()), {})
                }
            }
            val agent = TestData.agent("agent-owner", "Owner")
            val args = ChatRouteArgs(SavedStateHandle(mapOf(
                "agentId" to agent.id.value, "conversationId" to "conv-owner", "scrollToMessageId" to "msg-anchor",
            )))
            model = openedChatViewModel(host, agent, "conv-owner", FixtureSession("owner", routeArgs = args))
            val first = checkNotNull(model.pagingPresentation.value)
            assertEquals("msg-anchor", first.routeTarget)
            first.requestTail()
            val tail = checkNotNull(model.pagingPresentation.value)
            first.requestTail()
            assertSame(tail, model.pagingPresentation.value)
            assertNull(tail.routeTarget)
            assertEquals(listOf("msg-anchor", null), targets)
        } finally {
            model?.viewModelScope?.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun restoredNewChatDoesNotAdoptACompletionFromAnotherSourceGeneration() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        var model: AdminChatViewModel? = null
        try {
            val agent = TestData.agent("agent-owner", "Owner")
            val pending = CurrentFocus("chat", agent.id, chatMode = CurrentFocusChatMode.New)
            val old = ShellWorkspaceState().apply { bindSource("source", 1L); selectFocus(pending) }
            val args = ChatRouteArgs(SavedStateHandle(mapOf("agentId" to agent.id.value, "workspaceOwned" to true)))
            model = openedChatViewModel(ChatPagingHost(), agent, "conv-owner", FixtureSession("owner", focus = old, routeArgs = args))
            assertEquals(true, args.complete(args.requestToken(), ConversationId("old-result")))
            val next = ShellWorkspaceState().apply { bindSource("source", 2L); selectFocus(pending) }
            model.bindWorkspace(next) {}
            assertEquals(pending, next.currentFocus)
        } finally {
            model?.viewModelScope?.cancel()
            Dispatchers.resetMain()
        }
    }
}
