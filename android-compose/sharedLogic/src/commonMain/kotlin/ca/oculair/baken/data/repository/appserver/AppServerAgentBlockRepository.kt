package ca.oculair.baken.data.repository.appserver

import ca.oculair.baken.data.model.Block
import ca.oculair.baken.data.model.BlockUpdateParams
import ca.oculair.baken.data.repository.api.AgentBlockTarget
import ca.oculair.baken.data.repository.api.IAgentBlockWriteRepository
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import kotlinx.serialization.builtins.ListSerializer

class AppServerAgentBlockRepository(
    private val transport: AppServerLocalRepositoryTransport,
) : IAgentBlockWriteRepository {
    override suspend fun getBlocks(agentId: String): List<Block> =
        AppServerProtocol.json.decodeFromJsonElement(
            ListSerializer(Block.serializer()),
            transport.listAgentBlocks(agentId),
        )

    override suspend fun writeAgentBlock(target: AgentBlockTarget, params: BlockUpdateParams): Block =
        AppServerProtocol.json.decodeFromJsonElement(
            Block.serializer(),
            transport.updateAgentBlock(target, params),
        )

    override suspend fun createAgentBlock(target: AgentBlockTarget, value: String): Block =
        AppServerProtocol.json.decodeFromJsonElement(
            Block.serializer(),
            transport.createAgentBlock(target, BlockUpdateParams(value = value)),
        )

    override suspend fun deleteAgentBlock(target: AgentBlockTarget) =
        transport.deleteAgentBlock(target)
}
