package com.letta.mobile.data.node.core

/** The diagnostic activation mode for this JVM process. The property takes precedence over the environment. */
object CoreNodeLaunch {
    /** Whether [property] or [env] opts into core identity diagnostics. */
    fun identityRequested(property: String?, env: String?): Boolean =
        (property ?: env)?.trim()?.equals("identity", ignoreCase = true) == true

    /** Whether this process opts into core identity diagnostics. */
    fun identityRequestedFromSystem(): Boolean =
        identityRequested(System.getProperty("baken.coreNode"), System.getenv("BAKEN_CORE_NODE"))
}
