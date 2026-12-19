package ca.oculair.baken.data.pairing.nearby

import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NearbyHostDiscoveryTest {
    private fun host(id: String) = NearbyHost(TransportPeerId(id), "$id@192.0.2.1:7777")

    private class Subscription(events: List<NearbyHostDiscoveryEvent?> = emptyList()) : NearbyHostDiscoverySubscription {
        private val queued = ArrayDeque(events)
        var closed = false
        var pending: CompletableDeferred<NearbyHostDiscoveryEvent?>? = null

        override suspend fun next(): NearbyHostDiscoveryEvent? {
            if (queued.isNotEmpty()) return queued.removeFirst()
            check(!closed) { "next called after close" }
            check(pending == null) { "concurrent next calls are not supported" }
            return CompletableDeferred<NearbyHostDiscoveryEvent?>().also { pending = it }.await().also { pending = null }
        }

        override suspend fun close() {
            closed = true
            queued.clear()
            pending?.complete(null)
        }
    }

    private class Port(vararg val subscriptions: Subscription) : NearbyHostDiscoveryPort {
        var starts = 0
        val durations = mutableListOf<Int>()

        override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription {
            durations += durationMs
            return subscriptions[starts++]
        }
    }

    @Test
    fun searchIsExplicitBoundedAndDeduplicatesSpoofedPeerIds() = runTest {
        val duplicate = host("spoofed-peer")
        val port = Port(Subscription(listOf(
            NearbyHostDiscoveryEvent.Discovered(duplicate),
            NearbyHostDiscoveryEvent.Discovered(duplicate.copy(dialAddress = "spoofed-peer@198.51.100.7:7")),
        )))
        val discovery = NearbyHostDiscovery(port)

        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), discovery.search(1))
        assertEquals(listOf(1), port.durations)
        assertEquals(listOf(duplicate), assertIs<NearbyHostDiscoveryState.Searching>(discovery.next()).hosts)
        val state = assertIs<NearbyHostDiscoveryState.Searching>(discovery.next())
        assertEquals(listOf(duplicate), state.hosts)
        assertEquals(1, state.hosts.size)
        assertTrue(runCatching { discovery.search(30_001) }.isFailure)
    }

    @Test
    fun expiryAndStreamCompletionClearUntrustedCandidates() = runTest {
        val peer = TransportPeerId("peer")
        val discovery = NearbyHostDiscovery(Port(Subscription(listOf(
            NearbyHostDiscoveryEvent.Discovered(host(peer.value)),
            NearbyHostDiscoveryEvent.Expired(peer),
            null,
        ))))

        discovery.search(100)
        discovery.next()
        assertEquals(emptyList<NearbyHost>(), assertIs<NearbyHostDiscoveryState.Searching>(discovery.next()).hosts)
        assertEquals(NearbyHostDiscoveryState.Idle, discovery.next())
    }

    @Test
    fun supersessionAndCloseDiscardStaleEvents() = runTest {
        val old = Subscription()
        val fresh = Subscription(listOf(NearbyHostDiscoveryEvent.Discovered(host("fresh"))))
        val discovery = NearbyHostDiscovery(Port(old, fresh))
        discovery.search(100)
        val staleRead = async { discovery.next() }
        runCurrent()

        discovery.search(100)
        assertTrue(old.closed)
        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), staleRead.await())
        assertIs<NearbyHostDiscoveryState.Searching>(discovery.next())

        val readDuringClose = async { discovery.next() }
        runCurrent()
        discovery.close()
        assertEquals(NearbyHostDiscoveryState.Idle, readDuringClose.await())
        assertEquals(NearbyHostDiscoveryState.Idle, discovery.state.value)
        assertTrue(fresh.closed)
    }

    @Test
    fun closeDuringStartDisposesLateSubscriptionWithoutReopeningSearch() = runTest {
        val start = CompletableDeferred<NearbyHostDiscoverySubscription>()
        val late = Subscription()
        val discovery = NearbyHostDiscovery(object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription = start.await()
        })

        val search = async { discovery.search(100) }
        runCurrent()
        discovery.close()
        start.complete(late)

        assertEquals(NearbyHostDiscoveryState.Idle, search.await())
        assertEquals(NearbyHostDiscoveryState.Idle, discovery.state.value)
        assertTrue(late.closed)
    }

    @Test
    fun lateStartSuccessAndFailureCannotReplaceNewerSearch() = runTest {
        val firstStart = CompletableDeferred<NearbyHostDiscoverySubscription>()
        val fresh = Subscription(listOf(NearbyHostDiscoveryEvent.Discovered(host("fresh"))))
        var starts = 0
        val discovery = NearbyHostDiscovery(object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription = when (starts++) {
                0 -> firstStart.await()
                else -> fresh
            }
        })

        val oldSearch = async { discovery.search(100) }
        runCurrent()
        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), discovery.search(200))
        val stale = Subscription()
        firstStart.complete(stale)

        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), oldSearch.await())
        assertTrue(stale.closed)
        assertEquals(
            listOf(host("fresh")),
            assertIs<NearbyHostDiscoveryState.Searching>(discovery.next()).hosts,
        )

        val failingStart = CompletableDeferred<NearbyHostDiscoverySubscription>()
        val replacement = Subscription(listOf(NearbyHostDiscoveryEvent.Discovered(host("replacement"))))
        starts = 0
        val failureDiscovery = NearbyHostDiscovery(object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription = when (starts++) {
                0 -> failingStart.await()
                else -> replacement
            }
        })
        val failingSearch = async { failureDiscovery.search(100) }
        runCurrent()
        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), failureDiscovery.search(200))
        failingStart.completeExceptionally(IllegalStateException("late failure"))

        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), failingSearch.await())
        assertEquals(
            listOf(host("replacement")),
            assertIs<NearbyHostDiscoveryState.Searching>(failureDiscovery.next()).hosts,
        )
    }

    @Test
    fun delayedOldCloseCannotClearNewerSearchCandidates() = runTest {
        val allowClose = CompletableDeferred<Unit>()
        val old = object : NearbyHostDiscoverySubscription {
            override suspend fun next(): NearbyHostDiscoveryEvent? = null
            override suspend fun close() = allowClose.await()
        }
        var starts = 0
        val discovery = NearbyHostDiscovery(object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription {
                starts++
                return old
            }
        })

        discovery.search(100)
        val replacement = async { discovery.search(200) }
        runCurrent()
        val close = async { discovery.close() }
        runCurrent()
        allowClose.complete(Unit)

        replacement.await()
        close.await()
        assertEquals(NearbyHostDiscoveryState.Idle, discovery.state.value)
        assertEquals(1, starts)
    }

    @Test
    fun delayedCloseCannotEraseNewerPopulatedSearch() = runTest {
        val allowClose = CompletableDeferred<Unit>()
        val old = object : NearbyHostDiscoverySubscription {
            override suspend fun next(): NearbyHostDiscoveryEvent? = null
            override suspend fun close() = allowClose.await()
        }
        val freshHost = host("fresh")
        val fresh = Subscription(listOf(NearbyHostDiscoveryEvent.Discovered(freshHost)))
        var starts = 0
        val discovery = NearbyHostDiscovery(object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription =
                if (starts++ == 0) old else fresh
        })

        discovery.search(100)
        val close = async { discovery.close() }
        runCurrent()
        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), discovery.search(200))
        assertEquals(
            listOf(freshHost),
            assertIs<NearbyHostDiscoveryState.Searching>(discovery.next()).hosts,
        )
        allowClose.complete(Unit)

        close.await()
        assertEquals(
            listOf(freshHost),
            assertIs<NearbyHostDiscoveryState.Searching>(discovery.state.value).hosts,
        )
        assertTrue(!fresh.closed)
    }

    @Test
    fun selectionSurvivesDelayedDiscoveryExpiryAndCompletionUntilClose() = runTest {
        val selected = host("selected")
        val delayed = Subscription(listOf(NearbyHostDiscoveryEvent.Discovered(selected)))
        val discovery = NearbyHostDiscovery(Port(delayed))
        discovery.search(100)
        discovery.next()

        val pending = async { discovery.next() }
        runCurrent()
        assertEquals(NearbyHostDiscoveryState.Selected(selected), discovery.select(selected.peer))
        delayed.pending!!.complete(NearbyHostDiscoveryEvent.Discovered(host("other")))
        assertEquals(NearbyHostDiscoveryState.Selected(selected), pending.await())
        assertEquals(NearbyHostDiscoveryState.Selected(selected), discovery.state.value)

        val expiry = async { discovery.next() }
        runCurrent()
        delayed.pending!!.complete(NearbyHostDiscoveryEvent.Expired(selected.peer))
        assertEquals(NearbyHostDiscoveryState.Selected(selected), expiry.await())
        assertEquals(NearbyHostDiscoveryState.Selected(selected), discovery.state.value)

        val completion = async { discovery.next() }
        runCurrent()
        delayed.pending!!.complete(null)
        assertEquals(NearbyHostDiscoveryState.Selected(selected), completion.await())
        assertEquals(NearbyHostDiscoveryState.Selected(selected), discovery.state.value)
        assertTrue(delayed.closed)

        discovery.close()
        assertEquals(NearbyHostDiscoveryState.Idle, discovery.state.value)
    }

    @Test
    fun newSearchExplicitlyReplacesSelection() = runTest {
        val selected = host("selected")
        val first = Subscription(listOf(NearbyHostDiscoveryEvent.Discovered(selected)))
        val replacement = Subscription()
        val discovery = NearbyHostDiscovery(Port(first, replacement))
        discovery.search(100)
        discovery.next()
        assertEquals(NearbyHostDiscoveryState.Selected(selected), discovery.select(selected.peer))

        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), discovery.search(200))
        assertTrue(first.closed)
    }

    @Test
    fun readFailureIsUnavailableWhileOrdinaryCompletionIsIdle() = runTest {
        val failing = object : NearbyHostDiscoverySubscription {
            override suspend fun next(): NearbyHostDiscoveryEvent? = error("browse failed")
            override suspend fun close() = Unit
        }
        val failed = NearbyHostDiscovery(object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription = failing
        })
        failed.search(100)
        assertEquals(NearbyHostDiscoveryState.Unavailable, failed.next())

        val completed = NearbyHostDiscovery(Port(Subscription(listOf(null))))
        completed.search(100)
        assertEquals(NearbyHostDiscoveryState.Idle, completed.next())
    }

    @Test
    fun cancelledStartAndNextRemainCancellationAndDoNotLeakCandidates() = runTest {
        val cancelledStart = object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription =
                throw CancellationException("start cancelled")
        }
        assertIs<CancellationException>(
            runCatching { NearbyHostDiscovery(cancelledStart).search(100) }.exceptionOrNull(),
        )

        val subscription = object : NearbyHostDiscoverySubscription {
            override suspend fun next(): NearbyHostDiscoveryEvent? =
                throw CancellationException("next cancelled")

            override suspend fun close() = Unit
        }
        val discovery = NearbyHostDiscovery(object : NearbyHostDiscoveryPort {
            override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription = subscription
        })
        discovery.search(100)
        assertIs<CancellationException>(runCatching { discovery.next() }.exceptionOrNull())
        assertEquals(NearbyHostDiscoveryState.Searching(emptyList()), discovery.state.value)
    }

    @Test
    fun blockedMulticastAndSelectionNeverTrustOrPairAHost() = runTest {
        val blocked = NearbyHostDiscovery(null)
        assertEquals(NearbyHostDiscoveryState.Unavailable, blocked.search(100))

        val candidate = host("nearby")
        val discovery = NearbyHostDiscovery(Port(Subscription(listOf(NearbyHostDiscoveryEvent.Discovered(candidate)))))
        discovery.search(100)
        discovery.next()
        assertEquals(NearbyHostDiscoveryState.Selected(candidate), discovery.select(candidate.peer))
        // Selection only changes local discovery state; PairingFlow still needs an explicit invite and confirmation.
    }
}
