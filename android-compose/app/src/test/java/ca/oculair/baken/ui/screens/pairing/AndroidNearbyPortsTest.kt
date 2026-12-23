package ca.oculair.baken.ui.screens.pairing

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoverySubscription
import ca.oculair.baken.data.repository.SettingsRepository
import ca.oculair.baken.testutil.InMemorySecureSettingsStore
import ca.oculair.baken.testutil.createTestPreferencesDataStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidNearbyPortsTest {
    private class Fixture {
        val nsd = mockk<NsdManager>()
        val lock = mockk<WifiManager.MulticastLock>()
        val wifi = mockk<WifiManager>()
        val context = mockk<Context>()
        val handler = mockk<Handler>()
        val port = AndroidJoinDiscovery(context, handler)
        var held = false
        var listener: NsdManager.DiscoveryListener? = null
        val heldOnStart = mutableListOf<Boolean>()
        var startFailure: Exception? = null
        var stopFailure: Exception? = null
        var expiry: Runnable? = null
        var delayMs = 0L

        init {
            every { context.getSystemService(NsdManager::class.java) } returns nsd
            every { context.getSystemService(WifiManager::class.java) } returns wifi
            every { wifi.createMulticastLock(any()) } returns lock
            every { lock.setReferenceCounted(false) } returns Unit
            every { lock.acquire() } answers { check(!held); held = true }
            every { lock.isHeld } answers { held }
            every { lock.release() } answers { check(held); held = false }
            every { handler.postDelayed(any(), any<Long>()) } answers {
                check(expiry == null)
                expiry = firstArg()
                delayMs = secondArg()
                true
            }
            every { handler.removeCallbacks(any()) } answers {
                if (expiry === firstArg<Runnable>()) expiry = null
            }
            every { nsd.discoverServices("_baken-join._udp", NsdManager.PROTOCOL_DNS_SD, any()) } answers {
                check(listener == null)
                heldOnStart.add(held)
                startFailure?.let { throw it }
                listener = thirdArg()
            }
            every { nsd.stopServiceDiscovery(any()) } answers {
                check(listener === firstArg<NsdManager.DiscoveryListener>())
                listener = null
                stopFailure?.let { throw it }
            }
        }

        fun assertReleased(count: Int = 1) {
            assertFalse(held)
            assertNull(expiry)
            verify(exactly = count) { lock.release() }
        }
    }

    @Test
    fun firstAndSubsequentBrowsesAcquireBeforeNsdAndReleaseEvenOnStopException() = runTest {
        val f = Fixture()
        f.port.startSearch(10_000).close()
        f.assertReleased()
        val active = f.port.startSearch(5_000)
        assertTrue(f.held)
        f.stopFailure = IllegalStateException()
        active.close()
        f.assertReleased(2)
        f.stopFailure = null
        f.port.startSearch(10_000).close()
        assertEquals(listOf(true, true, true), f.heldOnStart)
        verify(exactly = 3) { f.wifi.createMulticastLock(any()) }
        verify(exactly = 3) { f.lock.setReferenceCounted(false) }
        f.assertReleased(3)
    }

    @Test
    fun releaseAfterDiscoverThrowsBeforeReturningSubscription() = runTest {
        val f = Fixture()
        f.startFailure = IllegalArgumentException()
        assertSame(f.startFailure, runCatching { f.port.startSearch(10_000) }.exceptionOrNull())
        assertEquals(listOf(true), f.heldOnStart)
        f.assertReleased()
    }

    @Test
    fun startFailureCallbackReleasesEvenBeforeCallerCloses() = runTest {
        val f = Fixture()
        val active = f.port.startSearch(10_000)
        assertTrue(f.held)
        checkNotNull(f.listener).onStartDiscoveryFailed("_baken-join._udp", NsdManager.FAILURE_INTERNAL_ERROR)
        f.assertReleased()
        assertNull(active.next())
        active.close()
        f.assertReleased()
    }

    @Test
    fun deadlineDoesNotRequireNextOrKeepStartingCoroutineAlive() = runTest {
        for (duration in listOf(5_000, 10_000)) {
            val f = Fixture()
            val starting = async(start = CoroutineStart.UNDISPATCHED) { f.port.startSearch(duration) }
            assertTrue(starting.isCompleted)
            val active = starting.await()
            assertTrue(f.held)
            assertTrue(f.delayMs in (duration - 1_000L)..duration.toLong())
            val timer = checkNotNull(f.expiry)
            timer.run()
            f.assertReleased()
            active.close()
            timer.run()
            f.assertReleased()
        }
    }

    @Test
    fun timeoutWhileWaitingForServiceReleasesBeforeClose() = runTest {
        val f = Fixture()
        val active = f.port.startSearch(5_000)
        assertNull(active.next())
        f.assertReleased()
        active.close()
        f.assertReleased()
    }

    @Test
    fun cancellationWhileWaitingOrBetweenCallsReleasesLock() = runTest {
        for (waiting in listOf(true, false)) {
            val f = Fixture()
            lateinit var active: NearbyHostDiscoverySubscription
            val owner = launch(start = CoroutineStart.UNDISPATCHED) {
                active = f.port.startSearch(10_000)
                if (waiting) active.next() else awaitCancellation()
            }
            assertTrue(f.held)
            owner.cancelAndJoin()
            assertTrue(owner.isCancelled)
            f.assertReleased()
            active.close()
            f.assertReleased()
        }
    }

    @Test
    fun resolveExceptionReleasesLockAndPropagates() = runTest {
        val f = Fixture()
        val service = mockk<NsdServiceInfo>()
        val failure = IllegalStateException()
        every { f.nsd.resolveService(service, any()) } throws failure
        val active = f.port.startSearch(5_000)
        checkNotNull(f.listener).onServiceFound(service)
        val thrown = runCatching { active.next() }.exceptionOrNull()
        // Coroutine stack-trace recovery may wrap the original failure.
        assertSame(failure, thrown?.cause ?: thrown)
        f.assertReleased()
        active.close()
        f.assertReleased()
    }

    @Test
    fun noWifiOrDeniedLockStillBrowsesWithoutReleasingUnheldLock() = runTest {
        val f = Fixture()
        every { f.context.getSystemService(WifiManager::class.java) } returnsMany listOf(null, f.wifi)
        every { f.lock.acquire() } throws SecurityException()
        repeat(2) { f.port.startSearch(5_000).close() }
        assertEquals(listOf(false, false), f.heldOnStart)
        verify(exactly = 1) { f.lock.acquire() }
        verify(exactly = 2) { f.nsd.stopServiceDiscovery(any()) }
        f.assertReleased(0)
    }

    @Test
    fun androidPairingStartsAndStopsJoinServiceBrowse() = runTest {
        val nsd = mockk<NsdManager>(relaxUnitFun = true)
        val context = mockk<Context>()
        every { context.getSystemService(NsdManager::class.java) } returns nsd
        every { context.getSystemService(WifiManager::class.java) } returns null
        val settings = SettingsRepository(createTestPreferencesDataStore(), InMemorySecureSettingsStore())
        val ports: PairingPorts = AndroidPairingPorts(context, settings, mockk(), mockk())
        assertNotNull(ports.nearbyHostDiscovery)
        val search = checkNotNull(ports.nearbyHostDiscovery).startSearch(10_000)
        verify { nsd.discoverServices("_baken-join._udp", NsdManager.PROTOCOL_DNS_SD, any()) }
        search.close()
        verify(exactly = 1) { nsd.stopServiceDiscovery(any()) }
    }
}
