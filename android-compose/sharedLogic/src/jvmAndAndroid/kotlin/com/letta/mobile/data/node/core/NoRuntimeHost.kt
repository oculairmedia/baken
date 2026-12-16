package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.HostException
import com.letta.mobile.core.ffi.QuiesceOutcome
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.data.node.info.RuntimePatchSet
import com.letta.mobile.data.node.info.RuntimePatchStatusFileSource
import com.letta.mobile.data.runtime.host.LettaCodeRuntimePatches
import java.io.InputStream

/**
 * The core's [RuntimeHost] for a node that runs no agents (a phone light node, or a probe): it
 * refuses to start a runtime and is always idle. A packaged patch summary is evidence about
 * the shipped bundle only. The runtime version stays unknown and the host offers no models.
 */
class NoRuntimeHost internal constructor(private val patches: RuntimePatchStatusFileSource?) : RuntimeHost {
    /** A probe or a light node with no bundled runtime assets. */
    constructor() : this(null)

    override fun info(): RuntimeInfo = (patches?.current() ?: RuntimePatchSet.UNKNOWN).toRuntimeInfo()

    override suspend fun start(spec: AgentRuntimeSpec): String = throw HostException.NotRunning()

    override suspend fun stop(agent: String) = Unit

    override suspend fun quiesce(agent: String, timeoutMs: ULong): QuiesceOutcome = QuiesceOutcome.IDLE

    override suspend fun checkpoint(agent: String) = Unit

    override suspend fun abortTurn(agent: String) = Unit

    override fun endpoint(): String? = null
}

/** The build stages this summary beside the patched letta.js. Read it without extracting or starting the runtime. */
internal fun phonePatchStatus(open: (String) -> InputStream): RuntimePatchStatusFileSource =
    RuntimePatchStatusFileSource {
        val packageDir = "letta-code/nodejs-project/node_modules/@letta-ai/letta-code"
        open("$packageDir/${LettaCodeRuntimePatches.STATUS_FILE}").bufferedReader().use { it.readLine() }
    }

/** Shared conversion for hosts with a running runtime and hosts with only a packaged summary. */
internal fun RuntimePatchSet.toRuntimeInfo(
    lettaCodeVersion: String? = null,
    models: List<String> = emptyList(),
): RuntimeInfo {
    val read = isKnown && applied != null
    return RuntimeInfo(
        lettaCodeVersion = lettaCodeVersion,
        patchIds = null,
        patchesApplied = applied?.takeIf { read }?.toUInt(),
        patchesSkipped = skipped?.takeIf { read }?.toUInt(),
        models = models,
        patchIdsSha256 = digest?.takeIf { read },
        patchesFromFile = read && source == RuntimePatchSet.SOURCE_STATUS_FILE,
    )
}
