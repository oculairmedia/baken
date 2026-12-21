package ca.oculair.baken.feature.chat.screen

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.feature.chat.coordination.SelectedChatRuntime
import ca.oculair.baken.feature.chat.coordination.SelectedChatSendOwner
import ca.oculair.baken.feature.chat.route.ChatRouteArgs
import ca.oculair.baken.testutil.TestData
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatPreparationGenerationTest {
    @Test
    fun staleGenerationCannotPrepareOrCacheReadinessAcrossSuspension() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        var model: AdminChatViewModel? = null
        try {
            val agent = TestData.agent("agent-ready", "Ready")
            val workspace = ShellWorkspaceState().apply {
                bindSource("source", 1L)
                navigate(ShellDestination.Chat(agent.id.value, "conv-ready"))
            }
            val args = ChatRouteArgs(SavedStateHandle(mapOf("agentId" to agent.id.value, "workspaceOwned" to true)))
            val session = FixtureSession("ready", focus = workspace, routeArgs = args)
            model = openedChatViewModel(ChatPagingHost(), agent, "conv-ready", session)
            var live = 2L
            args.liveGeneration = { live }
            var calls = 0
            val runtime = mockk<SelectedChatRuntime>(relaxed = true) {
                every { generation } returns 1L
                coEvery { ready("conv-ready") } coAnswers {
                    if (++calls == 1) live = 2L
                    Unit
                }
            }
            val owner = model.sendOwner(runtime)
            assertRejected(owner)
            assertEquals(0, calls)
            live = 1L
            assertRejected(owner)
            assertEquals(1, calls)
            live = 1L
            owner.ready("conv-ready")
            owner.ready("conv-ready")
            assertEquals(2, calls)
        } finally {
            model?.viewModelScope?.cancel()
            Dispatchers.resetMain()
        }
    }

    private suspend fun assertRejected(owner: SelectedChatSendOwner) {
        val error = runCatching { owner.ready("conv-ready") }.exceptionOrNull()
        assertEquals("Chat focus superseded", (error as CancellationException).message)
    }

    // Exercise the existing owner factory without opening a transport or exposing a new controller member.
    private fun AdminChatViewModel.sendOwner(runtime: SelectedChatRuntime): SelectedChatSendOwner {
        val factory = javaClass.getDeclaredMethod("newSendOwner", SelectedChatRuntime::class.java)
        factory.isAccessible = true
        return factory.invoke(this, runtime) as SelectedChatSendOwner
    }
}
