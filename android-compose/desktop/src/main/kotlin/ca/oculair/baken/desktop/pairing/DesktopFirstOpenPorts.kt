package ca.oculair.baken.desktop.pairing

import ca.oculair.baken.data.chat.runtime.BackendConfigPolicy
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.pairing.journey.FirstOpenPorts
import ca.oculair.baken.data.pairing.journey.SetUpModel

/**
 * What the desktop gives the first-open journey: a desktop that has never chosen a backend ([hasChosen] false) opens
 * on Welcome. It joins through [DesktopPairingPorts], becomes the first device with [firstDevice] (the bundled Baken
 * runtime), or uses its own server; [save] stores whichever it picked. The screens and the journey are shared.
 */
internal class DesktopFirstOpenPorts(
    hasChosen: Boolean,
    private val save: (LettaConfig) -> Unit,
    private val firstDevice: LettaConfig,
) : FirstOpenPorts {
    override val firstOpen: Boolean = !hasChosen

    override val pairing = DesktopPairingPorts(ConfirmedHostSession(), save, adminRpc = null)

    override val canSetUpHere: Boolean = true

    override suspend fun setUpHere(model: SetUpModel?) = save(firstDevice)

    override suspend fun connect(address: String) {
        val url = address.trim()
        save(LettaConfig(BackendConfigPolicy.stableConfigId(CONFIG_ID_PREFIX, url), LettaConfig.Mode.SELF_HOSTED, url))
    }

    private companion object {
        const val CONFIG_ID_PREFIX = "desktop"
    }
}
