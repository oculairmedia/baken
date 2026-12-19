package ca.oculair.baken.desktop

import ca.oculair.baken.data.commands.api.SlashCommandQuery
import ca.oculair.baken.data.objectverbs.binding.withDevicePins
import ca.oculair.baken.data.storage.SecureSettingsStore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.commands.AgentSlashCommand
import ca.oculair.baken.data.commands.SlashCommandsApi
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.session.backendConnectionKey
import ca.oculair.baken.desktop.chat.DesktopChatController
import ca.oculair.baken.desktop.data.DesktopDataBindings
import ca.oculair.baken.desktop.data.DesktopFileSecureSettingsStore
import ca.oculair.baken.desktop.data.DesktopLettaConfigStore
import ca.oculair.baken.desktop.data.defaultDesktopStateDirectory
import ca.oculair.baken.desktop.data.createDefaultDesktopDataBindings
import ca.oculair.baken.desktop.runtime.DesktopLocalBackendDirectorySettings
import ca.oculair.baken.desktop.runtime.DesktopRuntimeLaunchSettings
import ca.oculair.baken.desktop.security.DesktopSecretVaults
import ca.oculair.baken.desktop.security.EncryptingSecureSettingsStore

/** One window's config and graph. Only the connection generation that owns a channel may publish it. */
internal class DesktopConfigBootstrap(
    val secureSettingsStore: SecureSettingsStore,
    private val configStore: DesktopLettaConfigStore,
) {
    private var selection by mutableStateOf((configStore.activeConfig.value ?: configStore.load()) to 0L)
    val activeConfig: LettaConfig get() = selection.first
    val generation: Long get() = selection.second
    @Volatile private var link: DesktopIrohLink<*>? = null

    val dataBindings: DesktopDataBindings = createDefaultDesktopDataBindings(
        secureSettingsStore = secureSettingsStore,
        configProvider = { activeConfig },
        irohAgentDirectoryProvider = { link?.agentDirectory },
        channelTransportProvider = { link?.transport },
    )
    var bootstrapState by mutableStateOf(defaultDesktopBootstrapState(dataBindings, activeConfig))
        private set
    val applyConfig: (LettaConfig) -> Unit = ::select

    @Synchronized
    private fun select(config: LettaConfig) {
        configStore.save(config)
        val next = configStore.load()
        val changed = next.backendConnectionKey() != activeConfig.backendConnectionKey()
        if (changed) link = null
        selection = next to if (changed) generation + 1 else generation
        rebuild()
    }

    @Synchronized
    fun publish(expected: Long, next: DesktopIrohLink<*>): Boolean {
        if (generation != expected) return false
        if (link?.transport !== next.transport) {
            link = next
            rebuild()
        }
        return true
    }

    private fun rebuild() {
        dataBindings.sessionGraphProvider.rebuild()
        bootstrapState = defaultDesktopBootstrapState(dataBindings, activeConfig)
    }
}

/** The vault-encrypted settings, read once per process by whichever thread asks first. */
internal val desktopSecureSettingsStore: SecureSettingsStore by lazy {
    EncryptingSecureSettingsStore(
        delegate = DesktopFileSecureSettingsStore(),
        vault = DesktopSecretVaults.forCurrentOs(defaultDesktopStateDirectory()),
    ).withDevicePins().also { store ->
        DesktopLocalBackendDirectorySettings.applyStoredOverride(store)
        DesktopRuntimeLaunchSettings.applyStored(store)
    }
}

/** The backend config store over [desktopSecureSettingsStore]; constructing it reads the config. */
internal val desktopConfigStore: DesktopLettaConfigStore by lazy { DesktopLettaConfigStore(desktopSecureSettingsStore) }

@Composable
internal fun rememberDesktopConfigBootstrap(): DesktopConfigBootstrap =
    remember { DesktopConfigBootstrap(desktopSecureSettingsStore, desktopConfigStore) }

/**
 * The chat controller's lifecycle. The library controllers' lifecycles and their following of the
 * focused agent are the shared shell's (letta-mobile-ckmub.17.5: rememberShellLibraryControllers).
 */
@Composable
internal fun DesktopChatControllerLifecycle(chatController: DesktopChatController) {
    LaunchedEffect(chatController) { chatController.start() }
    DisposableEffect(chatController) {
        onDispose { chatController.close() }
    }
}

/** Typed agent id for desktop library/panel operations. */
@JvmInline
internal value class DesktopAgentId(val value: String)
/** The focused agent's server slash commands for the composer palette. */
internal suspend fun loadAgentSlashCommands(
    api: SlashCommandsApi?,
    agentId: DesktopAgentId?,
): List<AgentSlashCommand> = if (api != null && agentId != null) {
    runCatching { api.listAgentSlashCommands(SlashCommandQuery(agentId.value)) }.getOrDefault(emptyList())
} else {
    emptyList()
}
