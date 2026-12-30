package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.scratch.unusedCore
import java.nio.file.Files
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ManagedTurnStatusTest {
    @Test fun statusAndStopWhileAskAndFetchRun() = runTest {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run managed host contracts")
        val dir = Files.createTempDirectory("managed-turn-status").toFile()
        val key = ByteArray(32) { 7 }
        val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        val owner = DevicePins("aa".repeat(32), nodeIdOfSecretKey(key))
        val host = GenerationHost(dir, owner, genesis, { key }, { 0L }, { genesis.opId }) { _, _ -> }
        try {
            val control = ManagedDeviceControl(host, waitingCore(), { emptyList() }, jobs = ManagedTurnJobs(this))
            assertEquals("started 1\nok", control.answer("ask ask-agent hello"))
            assertEquals("started 2\nok", control.answer("fetch fetch-agent"))
            testScheduler.runCurrent()
            assertEquals("refused: busy", control.answer("ask ask-agent again"))
            assertTrue(control.answer("status").endsWith("\nok"))
            assertEquals("running\nok", control.answer("result 1"))
            assertEquals("running\nok", control.answer("result 2"))
            assertEquals("stopped waiting; remote requests are not cancelled\nok", control.answer("stop"))
        } finally { dir.deleteRecursively() }
    }

    private fun waitingCore() = object : CoreNodeHandle by unusedCore() {
        override suspend fun placement(agent: AgentId): ca.oculair.baken.core.ffi.PlacementStatus? {
            if (agent.value == "ask-agent") awaitCancellation()
            return null
        }
        override suspend fun requestMove(agent: AgentId, target: CoreNodeId): ULong = awaitCancellation()
        override suspend fun localPlacements() = emptyList<ca.oculair.baken.core.ffi.LocalPlacement>()
        override fun presenceViews() = flowOf(emptyList<ca.oculair.baken.core.ffi.PeerPresence>())
    }
}
