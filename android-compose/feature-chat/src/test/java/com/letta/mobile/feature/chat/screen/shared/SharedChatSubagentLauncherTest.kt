package com.letta.mobile.feature.chat.screen.shared

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import com.letta.mobile.data.controller.node.iroh.AdminRpcHostServices
import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcPairing
import com.letta.mobile.data.controller.node.iroh.AdminRpcRegistry
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.ControllerSubagentRegistrySource
import com.letta.mobile.data.controller.node.iroh.InMemoryPairedPeerStore
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.model.SubagentStatus
import com.letta.mobile.data.repository.SubagentRepository
import com.letta.mobile.data.repository.api.SubagentParentScope
import com.letta.mobile.data.subagents.SubagentChipSource
import com.letta.mobile.data.transport.ChannelTransportState
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.data.transport.api.NoOpChannelTransport
import com.letta.mobile.data.transport.api.SubagentScopeAwareChannelTransport
import com.letta.mobile.feature.chat.screen.AdminChatViewModel
import com.letta.mobile.feature.chat.screen.ChatPagingHost
import com.letta.mobile.feature.chat.screen.ChatPagingPresentation
import com.letta.mobile.feature.chat.screen.ChatScreenNavigationCallbacks
import com.letta.mobile.feature.chat.screen.openedChatViewModel
import com.letta.mobile.feature.chat.subagent.WsActiveSubagentSource
import com.letta.mobile.testutil.TestData
import com.letta.mobile.ui.chat.subagents.ActiveSubagentRingsTags
import com.letta.mobile.ui.chat.subagents.SubagentTodoSheetTags
import com.letta.mobile.ui.theme.LettaChatTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Runs without a TodoWrite plan still surface in the phone's composer shelf and open the selected
 * worker's details. The real scoped RPC, repository, active source, and page carry the registry
 * entries from host to screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, qualifiers = "w412dp-h915dp-xhdpi")
@Tag("integration")
class SharedChatSubagentLauncherTest {
    @get:Rule val compose = createComposeRule()

    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hostSource = ControllerSubagentRegistrySource()
    private val router = AdminRpcRegistry.buildRouter(
        services = AdminRpcHostServices(subagentRegistrySource = hostSource),
        pairing = AdminRpcPairing(pairingService = IrohPairingService(InMemoryPairedPeerStore())),
    )
    private val peer = AdminRpcRequestContext(
        authenticated = true,
        authorizedConversationIds = setOf(PARENT_CONVERSATION),
        authorizedAgentIds = setOf(PARENT_AGENT),
    )
    private val transport = RouterTransport(router, peer)
    private val repository = SubagentRepository(transport, owner)
    private val source = WsActiveSubagentSource(repository, owner, PARENT_AGENT, MutableStateFlow(PARENT_CONVERSATION))
    private val paging = ChatPagingPresentation(flowOf(PagingData.empty()), MutableStateFlow(emptyList()), {})
    private lateinit var viewModel: AdminChatViewModel

    @After
    fun tearDown() {
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        repository.close()
        owner.cancel()
    }

    @Test
    fun runningPlanlessSubagentsShowInTheComposerAndOpenTheSelectedWorker() {
        hostSource.ingestFromSource(PARENT_CONVERSATION, PARENT_AGENT, dispatches, SubagentChipSource.CONTROLLER_NATIVE)
        val opened = mutableListOf<Pair<String, String>>()
        showPage(ChatScreenNavigationCallbacks(onViewSubagentConversation = { agent, conversation ->
            opened += agent to conversation
        }))

        compose.waitUntil(WAIT_MS) { repository.currentActiveSubagents(scope).size == dispatches.size }
        val toggle = hasTestTag(RUNNING_TASKS_TOGGLE) and hasText("3 tasks running")
        compose.waitUntil(WAIT_MS) { compose.onAllNodes(toggle).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasTestTag(ActiveSubagentRingsTags.RINGS)).assertDoesNotExist()

        compose.onNode(toggle).assertIsDisplayed().performTouchInput { click() }
        dispatches.forEach { compose.onNode(hasText(it.description)).assertIsDisplayed() }
        compose.onNode(hasText("Worker 62")).performTouchInput { click() }
        compose.onNode(hasTestTag(SubagentTodoSheetTags.SHEET)).assertIsDisplayed()

        val viewWorker = hasContentDescription("View conversation: Worker 62")
        compose.waitUntil(WAIT_MS) { compose.onAllNodes(viewWorker).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(viewWorker).performClick()
        compose.runOnIdle { assertEquals(listOf("agent-local-62" to "child-conversation-62"), opened) }
    }

    @Test
    fun aConversationWithNothingRunningShowsNoTaskShelf() {
        val ended = dispatches.map { it.copy(status = SubagentStatus.COMPLETED) }
        hostSource.ingestFromSource(PARENT_CONVERSATION, PARENT_AGENT, ended, SubagentChipSource.CONTROLLER_NATIVE)
        showPage(ChatScreenNavigationCallbacks())

        compose.waitUntil(WAIT_MS) { transport.answered > 0 }
        compose.waitForIdle()
        compose.onNode(hasTestTag(RUNNING_TASKS_TOGGLE)).assertDoesNotExist()
    }

    private fun showPage(navigation: ChatScreenNavigationCallbacks) {
        viewModel = openedChatViewModel(
            ChatPagingHost().apply { openCanonical = { _, _, _, _ -> paging } },
            TestData.agent(PARENT_AGENT, "Parent"),
            PARENT_CONVERSATION,
            "task-shelf",
        )
        compose.setContent { LettaChatTheme { CanonicalParityPage(viewModel, paging, source, navigation) } }
    }

    /** The phone's Iroh transport, reduced to the scoped `subagent.list` call through the host's router. */
    private class RouterTransport(
        private val router: AdminRpcRouter,
        private val peer: AdminRpcRequestContext,
    ) : NoOpChannelTransport(), SubagentScopeAwareChannelTransport {
        override val state = MutableStateFlow<ChannelTransportState>(
            ChannelTransportState.Connected(serverId = "host", sessionId = "session", deviceId = "phone"),
        )

        /** Scoped lists the host answered successfully. */
        @Volatile var answered = 0

        override suspend fun sendSubagentListForScope(
            scope: SubagentParentScope,
            all: Boolean,
            timeoutMs: Long,
        ): ServerFrame.SubagentListResponse {
            val params = buildJsonObject {
                put("conversation_id", scope.parentConversationId)
                put("agent_id", scope.parentAgentId)
                put("all", all)
            }
            val envelope = json.parseToJsonElement(router.dispatch(AdminRpcInvocation("list", "subagent.list", params, peer))).jsonObject
            if (envelope.getValue("success").jsonPrimitive.content != "true") {
                return ServerFrame.SubagentListResponse(id = "list", ts = "t", success = false, error = envelope.toString())
            }
            val subagents: List<SubagentEntry> =
                json.decodeFromJsonElement(envelope.getValue("result").jsonObject.getValue("subagents"))
            answered++
            return ServerFrame.SubagentListResponse(id = "list", ts = "t", success = true, subagents = subagents)
        }

        private companion object {
            val json = Json { ignoreUnknownKeys = true }
        }
    }

    private companion object {
        const val PARENT_AGENT = "agent-c356b54a-8b37-4d53-b9d0-b43164749b6f"
        const val PARENT_CONVERSATION = "local-conv-95806527"
        const val WAIT_MS = 10_000L
        val scope = SubagentParentScope(PARENT_AGENT, PARENT_CONVERSATION)

        /** Shaped like the live registry's records: RUNNING, General-purpose, a task id, no plan. */
        val dispatches = listOf(60, 62, 64).map { task ->
            SubagentEntry(
                toolCallId = "toolu_$task",
                description = "Worker $task",
                subagentType = "General-purpose",
                status = SubagentStatus.RUNNING,
                taskId = "task_$task",
                subagentAgentId = "agent-local-$task",
                subagentConversationId = "child-conversation-$task",
                parentAgentId = PARENT_AGENT,
                parentConversationId = PARENT_CONVERSATION,
            )
        }
    }
}
