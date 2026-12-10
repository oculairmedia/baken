package com.letta.mobile.data.node.diagnostics

/** Read-only diagnostics from a core node that has already started. */
fun interface CoreDiagnosticsSource {
    suspend fun read(): CoreDiagnostics
}

/** A core node's identity and current membership. */
class CoreDiagnostics(val nodeId: String, val constellationId: String, val members: List<CoreMemberDiagnostics>)

/** One member and its evaluated status. */
class CoreMemberDiagnostics(val nodeId: String, val name: String?, val status: String)
