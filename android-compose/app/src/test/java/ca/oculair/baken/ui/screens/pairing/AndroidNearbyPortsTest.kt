package ca.oculair.baken.ui.screens.pairing

import android.content.Context
import android.net.nsd.NsdManager
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.repository.SettingsRepository
import ca.oculair.baken.testutil.InMemorySecureSettingsStore
import ca.oculair.baken.testutil.createTestPreferencesDataStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Test

class AndroidNearbyPortsTest {
    @Test
    fun androidPairingStartsAndStopsJoinServiceBrowse() = runTest {
        val nsd = mockk<NsdManager>(relaxUnitFun = true)
        val context = mockk<Context>()
        every { context.getSystemService(NsdManager::class.java) } returns nsd
        val settings = SettingsRepository(createTestPreferencesDataStore(), InMemorySecureSettingsStore())
        val ports: PairingPorts = AndroidPairingPorts(context, settings, mockk(), mockk())
        assertNotNull(ports.nearbyHostDiscovery)
        val search = checkNotNull(ports.nearbyHostDiscovery).startSearch(10_000)
        verify { nsd.discoverServices("_baken-join._udp", NsdManager.PROTOCOL_DNS_SD, any()) }
        search.close()
        verify(exactly = 1) { nsd.stopServiceDiscovery(any()) }
    }
}
