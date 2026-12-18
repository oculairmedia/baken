package com.letta.mobile.data.node

import com.letta.mobile.core.ffi.CoreBinding
import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.InternalException
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.info.NodeCoreBinding
import com.letta.mobile.data.transport.identity.TransportPeerId

/**
 * Reads node.info's `core_binding` (info-v1 "Core binding"): the running core signs its id bound to this host's own
 * endpoint id. The core holds the key; this only passes the endpoint id in and checks the answer's shape. Null whenever
 * the host cannot bind: no running core, no bound endpoint, a core that failed or was replaced during the read.
 */
internal class CoreBindingReader(
    private val current: () -> CoreNodeHandle?,
    private val endpointId: () -> String,
) {
    suspend fun read(): NodeCoreBinding? {
        val node = current()?.takeIf { it.isRunning } ?: return null
        val endpoint = runCatching(endpointId).getOrNull()?.takeIf(HEX_64::matches) ?: return null
        val binding = sign(node, TransportPeerId(endpoint))?.takeIf { current() === node }
        return binding?.let { NodeCoreBinding(it.coreNodeId, it.signature) }?.takeIf(::isCanonical)
    }

    private suspend fun sign(node: CoreNodeHandle, endpoint: TransportPeerId): CoreBinding? = try {
        node.coreBinding(endpoint)
    } catch (_: CoreException) {
        null
    } catch (_: InternalException) {
        null
    }

    private fun isCanonical(binding: NodeCoreBinding): Boolean =
        HEX_64.matches(binding.coreNodeId) && HEX_128.matches(binding.signature)

    private companion object {
        val HEX_64 = Regex("[0-9a-f]{64}")
        val HEX_128 = Regex("[0-9a-f]{128}")
    }
}
