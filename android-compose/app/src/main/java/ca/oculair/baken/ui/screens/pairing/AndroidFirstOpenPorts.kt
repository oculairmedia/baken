package ca.oculair.baken.ui.screens.pairing

import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.pairing.journey.FirstOpenPorts
import ca.oculair.baken.data.repository.SettingsRepository
import ca.oculair.meridian.BuildConfig
import javax.inject.Inject

/**
 * What Android gives the first-open journey: a phone with no saved backend opens on Welcome; it joins through
 * [AndroidPairingPorts], becomes the first device by running Baken on the phone (the full APK's embedded runtime, the
 * same local config Settings saves), or uses its own server. The screens and the journey are shared.
 */
class AndroidFirstOpenPorts @Inject constructor(
    private val settings: SettingsRepository,
    override val pairing: AndroidPairingPorts,
) : FirstOpenPorts {
    override val firstOpen: Boolean = settings.activeConfig.value == null && settings.configs.value.isEmpty()

    override val canSetUpHere: Boolean = BuildConfig.EMBEDDED_LETTACODE_NATIVE_ENABLED && BuildConfig.EMBEDDED_LETTACODE_ASSETS_ENABLED

    override suspend fun setUpHere() = settings.saveConfig(
        LettaConfig(
            id = FIRST_DEVICE_CONFIG_ID,
            mode = LettaConfig.Mode.LOCAL,
            serverUrl = LOCAL_RUNTIME_URL,
            localModelHandle = LOCAL_MODEL_HANDLE,
            localModelRuntime = LOCAL_MODEL_RUNTIME,
        ),
    )

    /** A baken://pair link that opened the app before it was set up (staged in memory by the launch intent). */
    override fun takePendingLink(): String? = PendingPairLink.take()

    override suspend fun connect(address: String) {
        val url = if (address.contains("://")) address else "https://$address"
        settings.saveConfig(LettaConfig(id = OWN_SERVER_CONFIG_ID, mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = url))
    }

    private companion object {
        const val FIRST_DEVICE_CONFIG_ID = "this-device"
        const val OWN_SERVER_CONFIG_ID = "own-server"

        // The on-device runtime's config, as Settings' local mode saves it (ConfigViewModel's defaults).
        const val LOCAL_RUNTIME_URL = "local-lettacode://device"
        const val LOCAL_MODEL_HANDLE = "local/model"
        const val LOCAL_MODEL_RUNTIME = "litert-lm"
    }
}
