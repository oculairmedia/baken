package com.letta.mobile.data.node.core

import com.letta.mobile.data.teleport.TeleportKey
import com.letta.mobile.data.teleport.TeleportSessionTree

/** Select the sole live document of the agent. Ambiguous or retired catalog entries cannot authorize a handoff. */
internal suspend fun CoreNodeHandle.teleportSessionTree(key: TeleportKey): TeleportSessionTree? {
    val document = catalogDocuments().singleOrNull {
        it.state == "live" && it.`class` == "agent" && it.agentId == key.agentId
    } ?: return null
    return TeleportSessionTree.fromCatalog(key, catalogViewJson(document.url))
}
