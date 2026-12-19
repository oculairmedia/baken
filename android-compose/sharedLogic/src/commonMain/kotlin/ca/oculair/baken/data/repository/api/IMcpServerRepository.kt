package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.McpServer
import ca.oculair.baken.data.model.Tool
import kotlinx.coroutines.flow.StateFlow

/** The MCP server catalog the tool library lists. Reads only: MCP servers are host configuration. */
interface IMcpServerRepository {
    val servers: StateFlow<List<McpServer>>
    suspend fun refreshServers()
    suspend fun fetchAllMcpTools(): List<Tool>
}
