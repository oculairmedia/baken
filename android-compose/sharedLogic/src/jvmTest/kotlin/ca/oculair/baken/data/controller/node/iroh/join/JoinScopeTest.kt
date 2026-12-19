package ca.oculair.baken.data.controller.node.iroh.join

import ca.oculair.baken.data.controller.node.iroh.InMemoryPairedPeerStore
import ca.oculair.baken.data.controller.node.iroh.IrohPairingService
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.PairedPeer
import ca.oculair.baken.data.controller.node.iroh.PairedPeerStore
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.transport.identity.TransportPeerId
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

        @Synchronized override fun saveIfAbsent(device: TransportPeerId, create: () -> PairedPeer): PairedPeer =
            delegate.saveIfAbsent(device) { create().also { inside() } }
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
                    JoinScope.narrow(pairing, JoinFixtures.browser, picked)
                    done.countDown()
                }
            }
            done.await()
            // Both picks applied: only the agent in both remains, whatever order they ran in.
            assertEquals(setOf("a2"), pairing.peer(JoinFixtures.browser.hex)?.agentIds)
        }
    }

    @Test
    fun twoConcurrentAdmissionsOfOneDeviceStoreOneRecordAndNeverOverwrite() {
        repeat(ROUNDS) {
            val store = SlowStore().apply { inside = { Thread.sleep(1) } }
            val pairing = IrohPairingService(store)
            val start = CyclicBarrier(2)
            val done = CountDownLatch(2)
            val results = java.util.Collections.synchronizedList(mutableListOf<Pair<PairedPeer, Boolean>>())
            listOf(setOf("a1"), setOf("a2")).forEach { scope ->
                thread {
                    start.await()
                    results += pairing.admitIfAbsent(JoinFixtures.browser, "Phone") { IrohPeerCapabilities.CHAT_ROLE to scope }
                    done.countDown()
                }
            }
            done.await()
            // Exactly one admission stored it; the other saw that record, and the stored record is the winner's.
            assertEquals(1, results.count { it.second })
            val winner = results.single { it.second }.first
            assertEquals(winner, pairing.peer(JoinFixtures.browser.hex))
            assertEquals(winner, results.single { !it.second }.first)
        }
    }

    private companion object {
        const val ROUNDS = 50
    }
}
