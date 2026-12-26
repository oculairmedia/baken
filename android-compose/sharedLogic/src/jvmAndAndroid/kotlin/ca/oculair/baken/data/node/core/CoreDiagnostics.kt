package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.node.diagnostics.CoreDiagnostics
import ca.oculair.baken.data.node.diagnostics.CoreMemberDiagnostics

/** Reads the node's public identity and membership through the owned core port. */
internal suspend fun CoreNodeHandle.readCoreDiagnostics(): CoreDiagnostics {
    val id = address().nodeId
    val view = membership()
    val members = view.members.map { CoreMemberDiagnostics(it.nodeId, it.name, it.status.name) }
    return CoreDiagnostics(id, view.constellation, members)
}
