package ca.oculair.baken.data.pairing.journey

import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceOfferTest {
    private val small = SetUpModel("s", "Gemma 4 E2B", 2_500_000_000, SetUpModel.State.NotDownloaded)
    private val large = small.copy(name = "Gemma 4 E4B", id = "l")
    private val ram = mapOf("s" to 7_000_000_000L, "l" to 11_000_000_000L)

    @Test
    fun smallFirstEvenOnLargePhone() {
        val phone = DeviceCapacity(16_000_000_000, 10_000_000_000, ram)
        assertEquals(small, phone.options(listOf(large, small)).first())
        assertEquals(emptyList(), phone.copy(memory = 4_000_000_000).options(listOf(small)))
        assertEquals(536_870_912L, phone.copy(free = 5_000_000_000).missing(small))
        val installed = large.copy(state = SetUpModel.State.Ready)
        assertEquals(listOf(installed), phone.copy(free = 0).options(listOf(small, installed)))
    }
}
