package ca.oculair.baken.data.pairing.journey.device

import ca.oculair.baken.data.pairing.journey.SetUpModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Transfer progress, checking and failures are live catalog states within TRANSFER. */
enum class DeviceStage { OFFER, CHOICES, DATA, WAITING, TRANSFER }

/** One device selection, owned by a single setup screen on the UI thread. */
class DevicePath {
    private val current = MutableStateFlow<Pair<DeviceStage, SetUpModel?>>(DeviceStage.OFFER to null)
    private var origin = DeviceStage.OFFER

    /** Current page. */
    val stage = current.asStateFlow()

    /** Model whose completion may advance setup. */
    val pending: SetUpModel? get() = current.value.second

    /** Browse all fitting models. */
    fun choose() {
        current.value = DeviceStage.CHOICES to null
    }

    /** Request consent before starting a metered transfer. */
    fun request(model: SetUpModel, metered: Boolean) {
        if (pending == null) origin = current.value.first
        val next = if (metered && model.state != SetUpModel.State.Ready) DeviceStage.DATA else DeviceStage.TRANSFER
        current.value = next to model
    }

    /** Keep the pending choice but defer transfer. */
    fun waitForWifi() {
        current.value = DeviceStage.WAITING to pending
    }

    /** Return the transfer to cancel and remove its permission to advance. */
    fun back(): SetUpModel? {
        val cancel = pending.takeIf { current.value.first == DeviceStage.TRANSFER }
        current.value = (if (pending == null || current.value.first == DeviceStage.WAITING) DeviceStage.OFFER else origin) to null
        return cancel
    }

    /** Claim a verified selection exactly once. */
    fun consume(model: SetUpModel): Boolean {
        if (pending?.id != model.id || model.state != SetUpModel.State.Ready) return false
        current.value = DeviceStage.OFFER to null
        return true
    }
}
