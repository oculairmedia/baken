package ca.oculair.baken.data.pairing.join

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What every join transport ([JoinDialer] + [JoinListener] + [JoinChannel]) must do, whatever carries it:
 * the dialled browser accepts a channel whose remote is the host, the host's channel names the browser,
 * frames arrive in order both ways, and closing one end ends the other's [JoinChannel.receive] with null.
 */
abstract class JoinTransportContract {
    /** A browser listening as itself, and a dialer for the host; [dispose] releases what they hold. */
    class Rig(val host: JoinNodeId, val listener: JoinListener, val dialer: JoinDialer, val dispose: suspend () -> Unit)

    protected abstract suspend fun rig(): Rig

    protected abstract fun run(block: suspend () -> Unit): TestResult

    @Test
    fun aDialledBrowserAndTheHostEachSeeTheOthersProvenId() = run {
        val rig = rig()
        try {
            coroutineScope {
                val accepted = async { rig.listener.accept() }
                val hostEnd = rig.dialer.dial(rig.listener.self)
                hostEnd.send(WELCOME)
                val browserEnd = accepted.await()
                assertEquals(rig.listener.self, hostEnd.remote)
                assertEquals(rig.host, browserEnd.remote)
                hostEnd.close()
                browserEnd.close()
            }
        } finally {
            rig.dispose()
        }
    }

    @Test
    fun framesArriveInOrderBothWaysAndCloseEndsTheOtherSide() = run {
        val rig = rig()
        try {
            coroutineScope {
                val accepted = async { rig.listener.accept() }
                val hostEnd = rig.dialer.dial(rig.listener.self)
                hostEnd.send(WELCOME)
                hostEnd.send(JoinFrame.encode(JoinFrame.Admitted()))
                val browserEnd = accepted.await()
                assertEquals(WELCOME, browserEnd.receive())
                assertEquals(JoinFrame.Admitted(), browserEnd.receive()?.let(JoinFrame::decode))
                browserEnd.send(JoinFrame.encode(JoinFrame.Mismatch))
                assertEquals(JoinFrame.Mismatch, hostEnd.receive()?.let(JoinFrame::decode))
                hostEnd.close()
                assertNull(browserEnd.receive())
                browserEnd.close()
            }
        } finally {
            rig.dispose()
        }
    }

    private companion object {
        val WELCOME = JoinFrame.encode(JoinFrame.Welcome(JoinFixtures.nonce.text, JoinFixtures.hostNonce.text))
    }
}

/** The in-memory transport the flow tests use meets the same contract as the Iroh one. */
class InMemoryJoinTransportContractTest : JoinTransportContract() {
    override suspend fun rig(): Rig {
        val network = InMemoryJoinNetwork()
        val listener = network.listen(JoinFixtures.browser)
        return Rig(JoinFixtures.host, listener, network.dialer(JoinFixtures.host)) { listener.close() }
    }

    override fun run(block: suspend () -> Unit): TestResult = runTest { block() }
}
