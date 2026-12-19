package ca.oculair.baken.data.node

import ca.oculair.baken.core.ffi.CoreBinding
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.info.IrohEd25519Verifier
import ca.oculair.baken.data.node.info.NodeCoreBinding
import ca.oculair.baken.data.node.info.NodeCoreBindingVerifier
import ca.oculair.baken.data.node.info.NodeInfo
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

/**
 * The host's side of node.info's core binding: the running core signs for this host's own endpoint id, and the host
 * publishes nothing it cannot stand behind (no core, no endpoint, a failed or replaced core, a malformed answer).
 */
class CoreBindingReaderTest {
    private val endpoint = "e1".repeat(32)
    private val core = FakeCore()
    private var current: CoreNodeHandle? = core
    private var endpointId: () -> String = { endpoint }
    private val reader = CoreBindingReader({ current }, { endpointId() })

    @Test
    fun theRunningCoreBindsThisHostsOwnEndpoint() = runTest {
        assertEquals(NodeCoreBinding(CORE, SIGNATURE), reader.read())
        assertEquals(listOf(TransportPeerId(endpoint)), core.asked)
    }

    @Test
    fun noCoreOrAStoppedCoreBindsNothing() = runTest {
        current = null
        assertNull(reader.read())
        current = core
        core.running = false
        assertNull(reader.read())
        assertEquals(emptyList(), core.asked)
    }

    @Test
    fun anUnboundOrNonCanonicalEndpointBindsNothing() = runTest {
        for (bad in listOf({ error("IrohNodeEndpoint not created yet") }, { "local-node" }, { endpoint.uppercase() })) {
            endpointId = bad
            assertNull(reader.read())
        }
        assertEquals(emptyList(), core.asked)
    }

    @Test
    fun aFailingOrReplacedCoreBindsNothing() = runTest {
        core.failure = CoreException.Stopped()
        assertNull(reader.read())
        core.failure = null
        core.onSign = { current = FakeCore() }
        assertNull(reader.read(), "a binding from a core that is no longer current is not published")
    }

    @Test
    fun aMalformedAnswerIsNeverPublished() = runTest {
        for (answer in listOf(CoreBinding(CORE.uppercase(), SIGNATURE), CoreBinding(CORE, SIGNATURE.take(126)))) {
            core.answer = answer
            assertNull(reader.read())
        }
    }

    @Test
    fun theRealCoreKeyProducesABindingTheClientVerifies() = runTest {
        // The vector's real Ed25519 binding (core seed 0x07 for endpoint seed 0x09), as a core would return it.
        val shell = "fd1724385aa0c75b64fb78cd602fa1d991fdebf76b13c58ed702eac835e9f618"
        val real = CoreBinding(
            "ea4a6c63e29c520abef5507b132ec5f9954776aebebe7b92421eea691446d22c",
            "2740d784a627748776279b8e4df440b7e20a80a1f10a56a3ca160d8ee6166a97" +
                "34e142cf92c3f008260b32f031cdc3e5f638587361ca3eda9d64c4a23a631907",
        )
        core.answer = real
        endpointId = { shell }
        val info = NodeInfo(coreBinding = reader.read())
        val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)
        assertEquals(real.coreNodeId, verifier.verifiedCoreNodeId(TransportPeerId(shell), info))
        assertNull(verifier.verifiedCoreNodeId(TransportPeerId(endpoint), info), "bound to this host's endpoint only")
    }

    private class FakeCore : CoreNodeHandle by unused() {
        var running = true
        val asked = mutableListOf<TransportPeerId>()
        var answer = CoreBinding(CORE, SIGNATURE)
        var failure: CoreException? = null
        var onSign: () -> Unit = {}

        override val isRunning: Boolean get() = running

        override suspend fun coreBinding(endpoint: TransportPeerId): CoreBinding {
            asked += endpoint
            failure?.let { throw it }
            onSign()
            return answer
        }
    }

    private companion object {
        val CORE = "c0".repeat(32)
        val SIGNATURE = "5a".repeat(64)

        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader,
            arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle
    }
}
