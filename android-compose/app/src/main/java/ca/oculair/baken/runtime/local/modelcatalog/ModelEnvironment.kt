package ca.oculair.baken.runtime.local.modelcatalog

import android.content.Context
import android.net.ConnectivityManager
import ca.oculair.baken.data.pairing.journey.device.DeviceCapacity

/** Device conditions exposed by a catalog. */
interface ModelEnvironment {
    /** Hardware snapshot for setup. */
    val capacity: DeviceCapacity? get() = null

    /** Whether starting a transfer requires user consent. */
    fun metered(): Boolean = false
}

internal fun Context.requiresDataConsent(): Boolean {
    val network = getSystemService(ConnectivityManager::class.java) ?: return true
    return network.activeNetwork != null && network.isActiveNetworkMetered
}
