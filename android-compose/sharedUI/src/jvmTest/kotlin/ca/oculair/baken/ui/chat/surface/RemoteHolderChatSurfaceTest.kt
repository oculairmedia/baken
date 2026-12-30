@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.remote.PairedExecution
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectionHandle
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.composer.ComposerTestTags
import ca.oculair.baken.ui.shell.execution.LocalExecutionPickers
import ca.oculair.baken.ui.shell.execution.ProvideShellExecution
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class RemoteHolderChatSurfaceTest {
    @Test
    fun remoteHolderUsesNormalSendWithoutAnAttachmentPrompt() = runComposeUiTest {
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val host = RedirectingHost(scope)
        val draft = MutableStateFlow(ChatComposerUiState(canSend = true))
        val recorded = RecordingChatActions { draft.value = draft.value.copy(text = it) }
        val messages = mutableListOf<String>()
        val port = object : ChatSessionPort {
            override val uiState = MutableStateFlow(ChatUiState(
                agentId = AGENT.value, conversationState = ConversationState.Ready("conv-1"), isLoadingMessages = false,
            ))
            override val composer = draft
            override val actions = object : ChatActions by recorded {
                override fun send(appContext: String): Boolean = messages.add(draft.value.text)
            }
        }
        try {
            runBlocking { host.transport.connect("iroh://${host.endpoint}", "", "device", "test") }
            val execution = pairedExecution(scope, host.transport)
            setContent {
                MaterialTheme {
                    val indicator by remember { execution.replication.of(AGENT) }.collectAsState(initial = null)
                    CompositionLocalProvider(LocalExecutionPickers provides execution.pickers) {
                        ProvideShellExecution(AGENT, null, false) {
                            if (indicator != null) ChatSurface(
                                port = port, presentation = ChatSurfacePresentation.ChatFirst,
                                onIntent = {}, host = ChatSurfaceHost(),
                            )
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 10_000) {
                onAllNodes(androidx.compose.ui.test.hasTestTag(ComposerTestTags.INPUT)).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag(ComposerTestTags.INPUT).performTextInput("Send to Desktop")
            onNodeWithTag(ComposerTestTags.SEND).performClick()
            runOnIdle {
                assertEquals(listOf("Send to Desktop"), messages, "Composer errors: ${recorded.composerErrors}")
            }
            onNodeWithText("Pair both devices in this session to attach this chat. Your draft stays here.").assertDoesNotExist()
            onNodeWithText("Choose the paired holder before sending.").assertDoesNotExist()
        } finally {
            runBlocking { host.transport.close() }
            scope.cancel()
        }
    }

    private class RedirectingHost(scope: CoroutineScope) {
        private val vector = generateSequence(File(".").absoluteFile) { it.parentFile }
            .map { it.resolve("docs/reference/contracts/node.info/core-binding-vectors-v1.json") }
            .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject.getValue("cases").jsonArray.first().jsonObject }
        val endpoint = vector.getValue("session_endpoint_id").jsonPrimitive.content
        private val binding = vector.getValue("core_binding").jsonObject
        private val core = binding.getValue("core_node_id").jsonPrimitive.content
        private val holder = "02".repeat(32)
        val transport = IrohChannelTransport(scope = scope, livenessProbeIntervalMs = 0L, testDialer = { config ->
            IrohConnectionHandle(
                config = config, ticket = "$endpoint@127.0.0.1:7777", sessionId = "session",
                adminRpcCall = { method, _, _ -> rpc(method) }, connectionAlive = { true }, close = {},
            )
        })

        private fun rpc(method: String): AppServerInboundFrame.AdminRpcResponse {
            val result = when (method) {
                "node.info" -> buildJsonObject { put("schema", 1); put("core_binding", binding) }
                "node.placement.get" -> buildJsonObject {
                    put("node_id", core)
                    put("gate", "not_holder")
                    put("placement", buildJsonObject {
                        put("agent_id", AGENT.value)
                        put("holder_node_id", holder)
                        put("state", "active")
                        put("epoch", buildJsonObject { put("n", 2); put("claimant", holder) })
                    })
                }
                else -> null
            }
            return AppServerInboundFrame.AdminRpcResponse("test", result != null, result)
        }
    }

    private companion object {
        val AGENT = AgentId("agent-move-check")

        // The pre-fix constructor needs its receipt session to enable the obsolete holder prompt.
        // Keep the integration test source identical on both sides of that API removal.
        fun pairedExecution(scope: CoroutineScope, transport: IrohChannelTransport): PairedExecution {
            val constructor = PairedExecution::class.java.constructors.single { !it.isSynthetic }
            val arguments = arrayOf(scope, flowOf(transport), null, null)
            return if (constructor.parameterCount == arguments.size) constructor.newInstance(*arguments) as PairedExecution
            else constructor.newInstance(*arguments, ConfirmedHostSession()) as PairedExecution
        }
    }
}
