package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.controller.node.iroh.PairedPeerStore
import ca.oculair.baken.data.pairing.join.JoinFixtures
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Narrowing an already-paired device to picked agents is one locked read-intersect-write in the pairing store, so two
 * approvals at once can only both narrow: neither writes back a scope it read before the other changed it.
 */
class JoinScopeTest {
    /** A store whose read-modify-write holds its lock while [inside] runs, so two narrows overlap where they can. */
    private class SlowStore(private val delegate: InMemoryPairedPeerStore = InMemoryPairedPeerStore()) :
        PairedPeerStore by delegate {
        @Volatile var inside: () -> Unit = {}

        @Synchronized override fun updateEach(change: (PairedPeer) -> PairedPeer): Int =
            delegate.updateEach { peer -> change(peer).also { inside() } }

        @Synchronized override fun get(nodeId: String): PairedPeer? = delegate.get(nodeId)
    }

    @Test
    fun twoConcurrentNarrowsOnlyEverNarrow() {
        repeat(ROUNDS) {
            val store = SlowStore()
            val pairing = IrohPairingService(store)
            val all = setOf("a1", "a2", "a3")
            pairing.admit(JoinFixtures.browser, "Phone", IrohPeerCapabilities.CHAT_ROLE, all)
            val start = CyclicBarrier(2)
            val done = CountDownLatch(2)
            store.inside = { Thread.sleep(1) }
            val picks = listOf(setOf("a1", "a2"), setOf("a2", "a3"))
            picks.forEach { picked ->
                thread {
                    start.await()
                    JoinScope.narrow(pairing, checkNotNull(pairing.peer(JoinFixtures.browser.hex)), picked)
                    done.countDown()
                }
            }
            done.await()
            // Both picks applied: only the agent in both remains, whatever order they ran in.
            assertEquals(setOf("a2"), pairing.peer(JoinFixtures.browser.hex)?.agentIds)
        }
    }

    private companion object {
        const val ROUNDS = 50
    }
}
