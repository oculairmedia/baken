package ca.oculair.baken.desktop.pairing

import ca.oculair.baken.data.chat.runtime.BackendConfigPolicy
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.pairing.journey.provision.LocalFirstAgent
import ca.oculair.baken.desktop.runtime.DesktopLettaCodeRuntimeLocator
import ca.oculair.baken.desktop.runtime.DesktopLocalRuntimeHost
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.pairing.journey.FirstOpenPorts
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.shell.ShellRouteWalk
import ca.oculair.baken.data.smoke.NativeProbeRun
import ca.oculair.baken.data.transport.iroh.readiness.IrohReadinessProbe
import ca.oculair.baken.ui.perf.UnattendedPerfRun

/**
 * What the desktop gives the first-open journey: a desktop that has never chosen a backend ([hasChosen] false) opens
 * on Welcome, unless the launch is automated ([skipsFirstOpenForAutomation]). It joins through [DesktopPairingPorts],
 * becomes the first device with [firstDevice] (the bundled Baken
 * runtime), or uses its own server; [save] stores whichever it picked. The screens and the journey are shared.
 */
internal class DesktopFirstOpenPorts(
    hasChosen: Boolean,
    private val save: (LettaConfig) -> Unit,
    private val firstDevice: LettaConfig,
) : FirstOpenPorts {
    override val firstOpen: Boolean = !hasChosen && !skipsFirstOpenForAutomation()

    override val pairing = DesktopPairingPorts(ConfirmedHostSession(), save, adminRpc = null)

    override val canSetUpHere by lazy { DesktopLettaCodeRuntimeLocator.locate() != null }
    var conversation: ConversationId? = null
        private set
    override val firstAgent by lazy {
        LocalFirstAgent(
            host = DesktopLocalRuntimeHost.appServer,
            directory = { DesktopLocalRuntimeHost.backendDirectory() },
            checkpoint = DesktopLocalRuntimeHost.backendDirectory().resolve("setup-provider"),
            prepare = { model, _ -> model.id },
            finish = { _, chat ->
                save(firstDevice)
                conversation = chat
            },
        )
    }

    override suspend fun setUpHere(model: SetUpModel?) = save(firstDevice)

    override suspend fun connect(address: String) {
        val url = address.trim()
        save(LettaConfig(BackendConfigPolicy.stableConfigId(CONFIG_ID_PREFIX, url), LettaConfig.Mode.SELF_HOSTED, url))
    }

    companion object {
        private const val CONFIG_ID_PREFIX = "desktop"

        /** The system properties a launch nobody drives by hand sets: the perf run, the native probes, the page walk, Iroh readiness. */
        private val AUTOMATION_PROPERTIES = listOf(
            UnattendedPerfRun.PROPERTY,
            NativeProbeRun.PROPERTY,
            ShellRouteWalk.PROPERTY,
            IrohReadinessProbe.PROPERTY,
        )

        /**
         * True when an automated launch (CI perf run, native smoke) set any of [AUTOMATION_PROPERTIES]: it skips the
         * first-open journey and opens the shell on the default desktop config, as before journey 1, so its in-shell steps run.
         */
        internal fun skipsFirstOpenForAutomation(property: (String) -> String? = System::getProperty): Boolean =
            AUTOMATION_PROPERTIES.any { !property(it).isNullOrBlank() }
    }
}
