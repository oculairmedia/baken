package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.teleport.TeleportKey
import ca.oculair.baken.data.teleport.TeleportSessionTree

/** Select the sole live document of the agent. Ambiguous or retired catalog entries cannot authorize a handoff. */
internal suspend fun CoreNodeHandle.teleportSessionTree(key: TeleportKey): TeleportSessionTree? {
    val document = catalogDocuments().singleOrNull {
        it.state == "live" && it.`class` == "agent" && it.agentId == key.agentId
    } ?: return null
    return TeleportSessionTree.fromCatalog(key, catalogViewJson(document.url))
}
