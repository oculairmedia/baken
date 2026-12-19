package ca.oculair.baken.data.repository.iroh

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Block
import ca.oculair.baken.data.model.BlockCreateParams
import ca.oculair.baken.data.model.BlockId
import ca.oculair.baken.data.model.BlockUpdateParams

class IrohBlockApi(
    private val directory: IrohAdminRpcAgentDirectory,
) {
    suspend fun getBlockById(blockId: String): Block =
        directory.getBlock(BlockId(blockId)) ?: throw NoSuchElementException("Block $blockId not found over iroh admin_rpc")

    suspend fun updateBlockById(blockId: String, value: String, limit: Int? = null): Block =
        directory.updateBlock(BlockId(blockId), BlockUpdateParams(value = value, limit = limit))

    suspend fun deleteBlockById(blockId: String) {
        directory.deleteBlock(BlockId(blockId))
    }

    suspend fun createAndAttachBlock(agentId: String, label: String, value: String, limit: Int? = null): Block {
        val block = directory.createBlock(BlockCreateParams(label = label, value = value, limit = limit))
        return try {
            directory.attachBlock(AgentId(agentId), block.id)
            block
        } catch (t: Throwable) {
            runCatching { directory.deleteBlock(block.id) }
            throw t
        }
    }
}
