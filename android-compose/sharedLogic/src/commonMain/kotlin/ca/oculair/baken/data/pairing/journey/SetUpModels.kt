package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.device.DeviceCapacity
import kotlinx.coroutines.flow.StateFlow

/** One on-device model "Set up Baken here" can run, and whether it is on this device yet. */
data class SetUpModel(val id: String, val name: String, val sizeBytes: Long, val state: State) {
    /** Where the model stands on this device. */
    sealed interface State {
        data object NotDownloaded : State
        data class Downloading(val fraction: Float?) : State
        data class Failed(val message: String) : State

        /** On the device and usable; setup can finish on it. */
        data object Ready : State
    }
}

/**
 * The on-device models a device that runs its agents itself can be set up with (the platform's own model catalog):
 * the list as it stands, and getting one onto the device.
 */
interface SetUpModels {
    /** Latest hardware snapshot, when the platform provides one. */
    val capacity: DeviceCapacity? get() = null

    /** True if this connection requires explicit download permission. */
    fun metered(): Boolean = false

    val models: StateFlow<List<SetUpModel>>

    /** Loads the catalog (called when the model step shows). */
    suspend fun refresh() {}

    fun download(model: SetUpModel)

    fun cancel(model: SetUpModel)
}
