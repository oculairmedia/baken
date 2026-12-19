package ca.oculair.baken.data.repository.api

import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.Block
import ca.oculair.baken.data.model.BlockAgentsListParams
import ca.oculair.baken.data.model.BlockCreateParams
import ca.oculair.baken.data.model.BlockListParams
import ca.oculair.baken.data.model.BlockUpdateParams

/**
 * Remote HTTP (or equivalent) block admin surface used by
 * [ca.oculair.baken.data.repository.CachedBlockRepository].
 * Platform modules supply Ktor/[BlockApi] bindings; Iroh traffic goes through
 * [BlockIrohSource].
 */
interface BlockRemoteSource {
    suspend fun listBlocks(agentId: String): List<Block>
    suspend fun retrieveBlock(blockId: String): Block
    suspend fun countBlocks(): Int
    suspend fun updateAgentBlock(agentId: String, blockLabel: String, params: BlockUpdateParams): Block
    suspend fun updateGlobalBlock(
        blockId: String,
        params: BlockUpdateParams,
        clearDescription: Boolean = false,
        clearLimit: Boolean = false,
    ): Block

    suspend fun createBlock(params: BlockCreateParams): Block
    suspend fun deleteBlock(blockId: String)
    suspend fun attachBlock(agentId: String, blockId: String)
    suspend fun detachBlock(agentId: String, blockId: String)
    suspend fun listAllBlocks(params: BlockListParams = BlockListParams()): List<Block>

    suspend fun listAgentsForBlock(params: BlockAgentsListParams): List<Agent>

    suspend fun attachIdentityToBlock(blockId: String, identityId: String): Block
    suspend fun detachIdentityFromBlock(blockId: String, identityId: String): Block
}

/**
 * Iroh admin_rpc block surface. Implemented by
 * [ca.oculair.baken.data.repository.IrohAdminRpcBlockSource].
 */
interface BlockIrohSource {
    fun shouldUseIroh(): Boolean
    suspend fun listAgentBlocks(agentId: String): List<Block>
    suspend fun retrieveBlock(blockId: String): Block
    suspend fun countBlocks(): Int
    suspend fun updateAgentBlock(agentId: String, blockLabel: String, params: BlockUpdateParams): Block

    /** `block.create_agent` — a committed new memory file under the agent. */
    suspend fun createAgentBlock(target: AgentBlockTarget, value: String): Block

    /** `block.delete_agent` — a committed memory-file delete under the agent. */
    suspend fun deleteAgentBlock(target: AgentBlockTarget)
    suspend fun updateGlobalBlock(
        blockId: String,
        params: BlockUpdateParams,
        clearDescription: Boolean = false,
        clearLimit: Boolean = false,
    ): Block

    suspend fun createBlock(params: BlockCreateParams): Block
    suspend fun deleteBlock(blockId: String)
    suspend fun attachBlock(agentId: String, blockId: String)
    suspend fun detachBlock(agentId: String, blockId: String)
    suspend fun listAllBlocks(params: BlockListParams = BlockListParams()): List<Block>
}
