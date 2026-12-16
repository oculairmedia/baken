package com.letta.mobile.web

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.memory.RepositoryMemoryParitySource
import com.letta.mobile.data.memory.graph.MemoryPageController
import com.letta.mobile.data.memory.graph.RepositoryMemoryBlockPort
import com.letta.mobile.data.model.Agent
import com.letta.mobile.data.repository.appserver.AppServerAgentBlockRepository
import com.letta.mobile.data.repository.appserver.DefaultAppServerLocalRepositoryTransport
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerProtocol
import com.letta.mobile.runtime.BackendCapabilities
import com.letta.mobile.runtime.BackendDescriptor
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.BackendKind
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.ui.memory.MemoryPage
import com.letta.mobile.web.data.WasmAppServerClientGateway
import com.letta.mobile.web.data.WebConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * bfooy.6: the web Memory route renders the shared [MemoryPage] (graph, card,
 * edit, New block, Delete) over the connected session's admin_rpc. There is no
 * session graph on web, so the overview comes from [RepositoryMemoryParitySource]
 * and block writes go through the same `block.*_agent` routes as desktop.
 */
@Composable
internal fun WebMemoryPane(
    gateway: WasmAppServerClientGateway,
    connectionState: WebConnectionState,
    modifier: Modifier = Modifier,
) {
    if (connectionState !is WebConnectionState.Connected) {
        Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text("Connect to an App Server to view memory.", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val controller = remember(connectionState) { webMemoryController(gateway, scope).also { it.start() } }
    DisposableEffect(controller) { onDispose { controller.close() } }
    val state by controller.state.collectAsState()
    MemoryPage(state = state, actions = controller, modifier = modifier)
}

private fun webMemoryController(gateway: WasmAppServerClientGateway, scope: CoroutineScope): MemoryPageController {
    val transport = DefaultAppServerLocalRepositoryTransport(
        clientProvider = { gateway.activeClient() },
        requestId = gateway::nextRequestId,
    )
    val blocks = AppServerAgentBlockRepository(transport)
    val source = RepositoryMemoryParitySource(
        loadAgents = { loadWebAgents(gateway) },
        blocks = blocks,
        backendDescriptor = WEB_MEMORY_BACKEND,
        scope = scope,
    )
    return MemoryPageController(source = source, blocks = RepositoryMemoryBlockPort(blocks), scope = scope)
}

/** Same roster call the sidebar makes (`agent.list` over admin_rpc), decoded as full agents. */
private suspend fun loadWebAgents(gateway: WasmAppServerClientGateway): List<Agent> {
    val response = gateway.activeClient().adminRpc(
        AppServerCommand.AdminRpc(
            requestId = gateway.nextRequestId("memory-agents"),
            method = "agent.list",
            params = buildJsonObject {
                put("limit", MEMORY_AGENT_LIMIT.toString())
                put("offset", "0")
            },
        ),
    )
    check(response.success) { response.error ?: "Agent list failed" }
    val agents = response.result as? JsonArray ?: JsonArray(emptyList())
    return AppServerProtocol.json.decodeFromJsonElement(ListSerializer(Agent.serializer()), agents)
}

private const val MEMORY_AGENT_LIMIT = 100

private val WEB_MEMORY_BACKEND = BackendDescriptor(
    backendId = BackendId("web-app-server"),
    runtimeId = RuntimeId("web-app-server"),
    kind = BackendKind.LocalLettaCode,
    label = "App Server",
    capabilities = BackendCapabilities(
        supportsStreaming = true,
        supportsMemFs = true,
        supportsToolEvents = true,
        supportsToolExecution = true,
        supportsApprovals = true,
        supportsAgentFileImport = false,
        supportsAgentFileExport = false,
    ),
)
