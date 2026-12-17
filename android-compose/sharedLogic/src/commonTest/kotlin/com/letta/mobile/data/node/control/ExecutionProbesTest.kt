package com.letta.mobile.data.node.control

import com.letta.mobile.data.node.core.CoreNodeId
import kotlin.test.Test
import kotlin.test.assertEquals

class ExecutionProbesTest {
    private val up = "a".repeat(HEX)
    private val noTakeover = "b".repeat(HEX)
    private val down = "c".repeat(HEX)

    private fun answer(supported: Boolean) = TeleportTargetAnswer(supported, true, true, true)

    @Test
    fun aRowIsReachableAndMovableOnlyWhenTheHolderConfirmedASupportedProbe() {
        val result = TeleportTargetsResult(
            listOf(
                TeleportTargetRow(up, "up", reachable = true, probe = answer(supported = true)),
                TeleportTargetRow(noTakeover, null, reachable = true, probe = answer(supported = false)),
                TeleportTargetRow(down, null, reachable = false, probe = null),
            ),
        )
        assertEquals(
            mapOf(
                CoreNodeId(up) to ExecutionProbe(reachable = true, moveSupported = true),
                CoreNodeId(noTakeover) to ExecutionProbe(reachable = true, moveSupported = false),
                CoreNodeId(down) to ExecutionProbe(reachable = false, moveSupported = false),
            ),
            result.toExecutionProbes(),
        )
    }

    private companion object {
        const val HEX = 64
    }
}
