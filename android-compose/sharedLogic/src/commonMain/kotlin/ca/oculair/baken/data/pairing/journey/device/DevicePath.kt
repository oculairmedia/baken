package ca.oculair.baken.data.pairing.journey.device

import ca.oculair.baken.data.pairing.journey.SetUpModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Transfer progress, checking and failures are live catalog states within TRANSFER. */
enum class DeviceStage { OFFER, CHOICES, DATA, WAITING, TRANSFER }

/** One device selection, owned by a single setup screen on the UI thread. */
class DevicePath {
    private val current = MutableStateFlow(DeviceStage.OFFER)
    private var origin = DeviceStage.OFFER

    /** Current page. */
    val stage = current.asStateFlow()

    /** Model whose completion may advance setup. */
    var pending: SetUpModel? = null
        private set

    /** Browse all fitting models. */
    fun choose() {
        current.value = DeviceStage.CHOICES
    }

    /** Request consent before starting a metered transfer. */
    fun request(model: SetUpModel, metered: Boolean) {
        if (pending == null) origin = current.value
        pending = model
        current.value = if (metered && model.state != SetUpModel.State.Ready) DeviceStage.DATA else DeviceStage.TRANSFER
    }

    /** Keep the pending choice but defer transfer. */
    fun waitForWifi() {
        current.value = DeviceStage.WAITING
    }

    /** Return the transfer to cancel and remove its permission to advance. */
    fun back(): SetUpModel? {
        val cancel = pending.takeIf { current.value == DeviceStage.TRANSFER }
        current.value = if (pending == null) DeviceStage.OFFER else origin
        pending = null
        return cancel
    }

    /** Claim a verified selection exactly once. */
    fun consume(model: SetUpModel): Boolean {
        if (pending?.id != model.id || model.state != SetUpModel.State.Ready) return false
        pending = null
        current.value = DeviceStage.OFFER
        return true
    }
}
