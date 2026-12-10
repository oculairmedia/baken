package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.HostException
import com.letta.mobile.core.ffi.QuiesceOutcome
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.RuntimeInfo

/**
 * The core's [RuntimeHost] for a node that runs no agents (a phone light node, or a probe): it
 * refuses to start a runtime, is always idle, and reports no letta-code, so node.info says
 * `unknown` and offers neither `execute` nor models.
 */
class NoRuntimeHost : RuntimeHost {
    override fun info(): RuntimeInfo = RuntimeInfo(null, null, null, null, emptyList(), null)

    override suspend fun start(spec: AgentRuntimeSpec): String = throw HostException.NotRunning()

    override suspend fun stop(agent: String) = Unit

    override suspend fun quiesce(agent: String, timeoutMs: ULong): QuiesceOutcome = QuiesceOutcome.IDLE

    override suspend fun checkpoint(agent: String) = Unit

    override suspend fun abortTurn(agent: String) = Unit

    override fun endpoint(): String? = null
}
