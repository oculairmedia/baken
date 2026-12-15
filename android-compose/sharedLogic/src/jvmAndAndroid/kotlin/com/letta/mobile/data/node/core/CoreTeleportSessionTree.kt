package com.letta.mobile.data.node.core

import com.letta.mobile.data.teleport.TeleportSessionTree

/** Select the sole live document of the agent. Ambiguous or retired catalog entries cannot authorize a handoff. */
internal suspend fun CoreNodeHandle.teleportSessionTree(agentId: String): TeleportSessionTree? {
    val document = catalogDocuments().singleOrNull {
        it.state == "live" && it.`class` == "agent" && it.agentId == agentId
    } ?: return null
    return TeleportSessionTree.fromCatalog(agentId, catalogViewJson(document.url))
}
