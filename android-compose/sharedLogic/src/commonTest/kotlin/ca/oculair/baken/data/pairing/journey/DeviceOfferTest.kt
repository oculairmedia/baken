package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.device.DevicePath
import ca.oculair.baken.data.pairing.journey.device.DeviceStage
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceOfferTest {
    private val small = SetUpModel("s", "Gemma 4 E2B", 2_500_000_000, SetUpModel.State.NotDownloaded)
    private val large = small.copy(name = "Gemma 4 E4B", id = "l", sizeBytes = 3_486_040_064)
    private val ram = mapOf("s" to 7_000_000_000L, "l" to 11_000_000_000L)

    @Test
    fun spaceDoesNotHideRunnableChoicesOrActiveFiles() {
        val phone = DeviceCapacity(16_000_000_000, 6_000_000_000, ram)
        assertEquals(listOf(small, large), phone.options(listOf(large, small)))
        assertEquals(1_508_951_040L, phone.missing(large))
        assertEquals(5_536_870_912L, phone.needed(small))
        assertEquals(0L, phone.missing(large.copy(state = SetUpModel.State.Downloading(0.8f))))
    }

    @Test
    fun smallFirstEvenOnLargePhone() {
        val phone = DeviceCapacity(16_000_000_000, 10_000_000_000, ram)
        assertEquals(small, phone.options(listOf(large, small)).first())
        assertEquals(emptyList(), phone.copy(memory = 4_000_000_000).options(listOf(small)))
        assertEquals(536_870_912L, phone.copy(free = 5_000_000_000).missing(small))
        val installed = large.copy(state = SetUpModel.State.Ready)
        assertEquals(listOf(installed, small), phone.copy(free = 0).options(listOf(small, installed)))
    }

    @Test
    fun backAndCompletionConsumeOnlyCurrentRequest() {
        val path = DevicePath()
        path.choose()
        path.request(small, true)
        assertEquals(DeviceStage.DATA, path.stage.value.first)
        path.waitForWifi()
        assertEquals(DeviceStage.WAITING to small, path.stage.value)
        assertEquals(null, path.back())
        assertEquals(DeviceStage.CHOICES to null, path.stage.value)
        path.request(small, false)
        assertEquals(small, path.back())
        val ready = small.copy(state = SetUpModel.State.Ready)
        assertEquals(false, path.consume(ready))
        path.request(ready, true)
        assertEquals(true, path.consume(ready))
        assertEquals(false, path.consume(ready))
    }
}
