package ca.oculair.baken.ui.screens.pairing

import android.content.Context
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.pairing.journey.provision.LocalFirstAgent
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.pairing.journey.provision.FirstModelLaunch
import dagger.hilt.android.qualifiers.ApplicationContext
import ca.oculair.baken.data.pairing.journey.FirstOpenPorts
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.pairing.journey.SetUpModels
import ca.oculair.baken.data.repository.SettingsRepository
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelDownloadState
import ca.oculair.baken.runtime.local.modelcatalog.EmbeddedModelRepository
import ca.oculair.meridian.BuildConfig
import ca.oculair.baken.data.session.ProcessScope
import kotlinx.coroutines.CoroutineScope
import javax.inject.Inject

/**
 * What Android gives the first-open journey: a phone with no saved backend opens on Welcome; it joins through
 * [AndroidPairingPorts], becomes the first device by running Baken on the phone (the full APK's embedded runtime, the
 * same local config Settings saves), or uses its own server. The screens and the journey are shared.
 */
class AndroidFirstOpenPorts @Inject constructor(
    private val settings: SettingsRepository,
    override val pairing: AndroidPairingPorts,
    catalog: EmbeddedModelRepository,
    @ApplicationContext context: Context,
    host: dagger.Lazy<LocalAppServerHost>,
    launch: dagger.Lazy<FirstModelLaunch>,
    @ProcessScope scope: CoroutineScope,
) : FirstOpenPorts {
    var chat: Pair<AgentId, ConversationId>? = null
    private var pending: LettaConfig? = null
    override val firstAgent by lazy {
        LocalFirstAgent(
            host = host.get(),
            directory = { launch.get().prepare(null).first },
            checkpoint = context.filesDir.resolve("setup-provider"),
            prepare = { model, local ->
                if (local) {
                    if (onDevice.itemOf(model) == null) onDevice.refresh()
                    val config = downloaded(model)
                    pending = config
                    checkNotNull(launch.get().prepare(config).second)
                } else {
                    pending = providerConfig()
                    model.id
                }
            },
            finish = { agent, conversation ->
                settings.saveConfig(pending ?: providerConfig())
                chat = conversation?.let { agent to it }
            },
        )
    }
    private val onDevice = AndroidSetUpModels(catalog, scope)

    /** The phone runs its agents on a model it holds, so setting up here first needs one from the catalog. */
    override val models: SetUpModels = onDevice

    override val firstOpen: Boolean = settings.activeConfig.value == null && settings.configs.value.isEmpty()

    override val canSetUpHere: Boolean = BuildConfig.EMBEDDED_LETTACODE_NATIVE_ENABLED && BuildConfig.EMBEDDED_LETTACODE_ASSETS_ENABLED

    /**
     * The same local config Settings saves for a downloaded catalog model (ConfigViewModel.selectEmbeddedModel): its
     * file, handle, accelerator and token limit, and no custom provider. Without a downloaded model nothing is saved.
     */
    override suspend fun setUpHere(model: SetUpModel?) = settings.saveConfig(downloaded(model))

    private fun downloaded(model: SetUpModel?): LettaConfig {
        val item = model?.let(onDevice::itemOf) ?: error("Choose a model to finish")
        val path = (item.state as? EmbeddedModelDownloadState.Downloaded)?.localPath ?: error("The model is not downloaded")
        return LettaConfig(
            id = FIRST_DEVICE_CONFIG_ID,
            mode = LettaConfig.Mode.LOCAL,
            serverUrl = LOCAL_RUNTIME_URL,
            localModelPath = path,
            localModelHandle = item.entry.modelId,
            localModelRuntime = LOCAL_MODEL_RUNTIME,
            localModelAccelerator = item.entry.primaryAccelerator,
            localModelMaxTokens = item.entry.defaultConfig.maxTokens,
        )
    }

    /** A baken://pair link that opened the app before it was set up (staged in memory by the launch intent). */
    override fun takePendingLink(): String? = PendingPairLink.take()

    override val linkArrivals = PendingPairLink.arrivals

    override suspend fun connect(address: String) {
        val url = if (address.contains("://")) address else "https://$address"
        settings.saveConfig(LettaConfig(id = OWN_SERVER_CONFIG_ID, mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = url))
    }

    internal companion object {
        /** A provider handle belongs on the agent. A device handle starts the file-backed bridge. */
        fun providerConfig() = LettaConfig(FIRST_DEVICE_CONFIG_ID, LettaConfig.Mode.LOCAL, LOCAL_RUNTIME_URL)

        const val FIRST_DEVICE_CONFIG_ID = "this-device"
        const val OWN_SERVER_CONFIG_ID = "own-server"

        // The on-device runtime's config, as Settings' local mode saves it (ConfigViewModel's defaults).
        const val LOCAL_RUNTIME_URL = "local-lettacode://device"
        const val LOCAL_MODEL_RUNTIME = "litert-lm"
    }
}
