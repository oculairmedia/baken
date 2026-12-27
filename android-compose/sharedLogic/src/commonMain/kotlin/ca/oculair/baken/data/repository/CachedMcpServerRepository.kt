package ca.oculair.baken.data.repository

import ca.oculair.baken.data.backend.RemoteRoute
import ca.oculair.baken.data.model.McpServer
import ca.oculair.baken.data.model.Tool
import ca.oculair.baken.data.repository.api.IMcpServerRepository
import ca.oculair.baken.data.repository.api.McpServerIrohSource
import ca.oculair.baken.data.repository.api.McpServerRemoteSource
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Phase 5l: platform-neutral cached MCP server repository. */
internal open class CachedMcpServerRepository(
    private val remote: RemoteRoute<McpServerRemoteSource>,
    private val irohMcpSource: McpServerIrohSource? = null,
) : IMcpServerRepository {
    private val _servers = MutableStateFlow<List<McpServer>>(emptyList())
    override val servers: StateFlow<List<McpServer>> = _servers.asStateFlow()

    override suspend fun refreshServers() {
        val irohSource = irohMcpSource
        if (irohSource != null && irohSource.shouldUseIroh()) {
            _servers.update { irohSource.listMcpServers() }
            return
        }
        _servers.update { remote.source().listMcpServers() }
    }

    override suspend fun fetchAllMcpTools(): List<Tool> {
        if (irohMcpSource?.shouldUseIroh() == true) {
            refreshServers()
            return emptyList()
        }
        refreshServers()
        return _servers.value.flatMap { server ->
            runCatchingCancellable {
                remote.source().listMcpServerTools(server.id.value)
            }.getOrElse { emptyList() }
        }
    }
}
