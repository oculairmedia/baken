package ca.oculair.baken.ui.shell.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.desktopshell.ShellLayoutEvent
import ca.oculair.baken.data.desktopshell.ShellLayoutReducer
import ca.oculair.baken.data.desktopshell.ShellLayoutStore
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.shell.layout.ShellLayoutConfigStore
import ca.oculair.baken.data.shell.layout.edit.ShellLayoutAgentPort
import ca.oculair.baken.data.storage.SecureSettingsStore

/**
 * The shell's layout for one backend config: the sidebar as Compose state (the shared
 * [ShellLayoutReducer]'s rules over the shared [ShellLayoutStore], so every host keeps the same
 * sidebar the same way) and what the shell's lanes hold ([lanes], the stored layout config).
 */
class ShellLayoutController(private val store: ShellLayoutStore, val lanes: ShellLayoutConfigStore) {
    var state by mutableStateOf(store.load())
        private set

    fun dispatch(event: ShellLayoutEvent) {
        val previous = state
        state = ShellLayoutReducer.reduce(previous, event)
        store.record(previous, state)
    }

    /**
     * The workspace's layout as this controller now has it: the stored lanes, collected so a saved
     * layout redraws the shell at once, and the person's sidebar choice.
     */
    @Composable
    fun workspaceLayout(reducedMotion: Boolean = false, forceCompact: Boolean = false): ShellWorkspaceLayout =
        ShellWorkspaceLayout(lanes.config.collectAsState().value, state.isSidebarVisible, reducedMotion, forceCompact, lanesStore = lanes)
}

/** The layout store for [backend] in [preferences]: one record per backend config. */
internal fun shellLayoutStore(backend: LettaConfig?, preferences: SecureSettingsStore): ShellLayoutStore =
    ShellLayoutStore(preferences, key = "shell.${backend?.id.orEmpty()}.layout")

/**
 * The port an agent's layout tool changes the on-screen shell through: the process-wide
 * [ShellLayoutAgentPort.Shared] unless a test provides its own.
 */
internal val LocalShellLayoutAgentPort = staticCompositionLocalOf { ShellLayoutAgentPort.Shared }

/**
 * The [ShellLayoutController] for [backend] (null before one is configured), kept while the backend
 * config is the same: its sidebar and its lanes are both that backend's. While it is in composition
 * its lanes are attached to [LocalShellLayoutAgentPort], so an agent's layout tool changes this shell.
 */
@Composable
fun rememberShellLayoutController(backend: LettaConfig?, preferences: SecureSettingsStore): ShellLayoutController {
    val controller = remember(backend?.id, preferences) {
        ShellLayoutController(shellLayoutStore(backend, preferences), ShellLayoutConfigStore.forBackend(preferences, backend))
    }
    val port = LocalShellLayoutAgentPort.current
    DisposableEffect(controller, port) {
        port.attach(controller.lanes)
        onDispose { port.detach(controller.lanes) }
    }
    return controller
}
