package com.letta.mobile.data.node.control

import com.letta.mobile.data.node.core.CoreNodeId

/**
 * One teleport target row as the execution picker reads it. A row is reachable only when this holder confirmed an
 * authenticated session and a matching probe reply, and it can take an agent over only when that reply said so.
 */
internal fun TeleportTargetRow.toExecutionProbe(): Pair<CoreNodeId, ExecutionProbe> =
    CoreNodeId(deviceId) to ExecutionProbe(reachable = reachable, moveSupported = probe?.supported == true)

/** The picker's probe answers for every row of one target list. */
internal fun TeleportTargetsResult.toExecutionProbes(): Map<CoreNodeId, ExecutionProbe> = targets.associate { it.toExecutionProbe() }
