package ca.oculair.baken.data.node.core.shell

/**
 * The shell-state v1 and pins v1 wire over the catalog shell document (catalog-v1 §6.5). Reads come from this
 * node's replica; writes are refused (`CoreException.Refused`) unless this node is the shell's only writer.
 * Write answers are `{"document","changed"}` or `{"refusal": <v1 code>}` as JSON.
 */
interface CoreCatalogShell {
    /** Creates the shell document on the genesis node, or finds the one it listed; refused on any other node. */
    suspend fun create()

    /** The shell-state v1 document as JSON. */
    suspend fun stateJson(): String

    /** The pins v1 list as JSON. */
    suspend fun pinsJson(): String

    /** Applies a `shell.state.propose` [write]. */
    suspend fun propose(write: CoreShellWrite): String

    /** Applies a `pins.set` [write]. */
    suspend fun setPins(write: CoreShellWrite): String
}

/** One v1 write for the core: its params as JSON, and who asked (the serving connection's endpoint, or `host-local`). */
data class CoreShellWrite(val paramsJson: String, val asker: String)
