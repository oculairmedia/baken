package com.letta.mobile.data.node.core

import com.letta.mobile.data.node.diagnostics.CoreDiagnostics
import com.letta.mobile.data.node.diagnostics.CoreMemberDiagnostics

/** Reads the node's public identity and membership through the owned core port. */
suspend fun CoreNodeHandle.readCoreDiagnostics(): CoreDiagnostics {
    val id = address().nodeId
    val view = membership()
    val members = view.members.map { CoreMemberDiagnostics(it.nodeId, it.name, it.status.name) }
    return CoreDiagnostics(id, view.constellation, members)
}
