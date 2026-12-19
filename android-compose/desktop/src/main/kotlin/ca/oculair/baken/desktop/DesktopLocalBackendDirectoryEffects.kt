package ca.oculair.baken.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.runtime.LocalBackendDirectoryValidation
import ca.oculair.baken.data.storage.SecureSettingsStore
import ca.oculair.baken.desktop.runtime.DesktopLocalBackendDirectorySettings
import ca.oculair.baken.desktop.runtime.DesktopLocalRuntimeHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** State for the "Local backend data directory" settings card. */
internal data class DesktopLocalBackendDirectoryState(
    val currentPath: String?,
    val defaultPath: String,
    val isSaving: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
) {
    /** True when the user has not overridden the default location. */
    val isDefault: Boolean get() = currentPath == null

    /** The path actually in effect, for display. */
    val effectivePath: String get() = currentPath ?: defaultPath
}

internal data class DesktopLocalBackendDirectoryActions(
    val onLoad: () -> Unit,
    val onChangeDirectory: (path: String) -> Unit,
    val onResetToDefault: () -> Unit,
)

/**
 * Owns the (state, actions) pair for [DesktopLocalBackendDirectorySettingsCard].
 * File IO runs on [Dispatchers.IO]; [onSaved] is invoked after a successful
 * change/reset so the caller can restart the bundled runtime — same pattern
 * as [rememberDesktopLocalRuntimeProviderState] (see `LettaDesktopApp.kt`,
 * which routes this to `chatController.retryConnection()` only when the
 * active backend is the local runtime).
 */
@Composable
internal fun rememberDesktopLocalBackendDirectoryState(
    scope: CoroutineScope,
    secureSettingsStore: SecureSettingsStore,
    onSaved: () -> Unit,
): Pair<DesktopLocalBackendDirectoryState, DesktopLocalBackendDirectoryActions> {
    var state by remember {
        mutableStateOf(
            DesktopLocalBackendDirectoryState(
                currentPath = null,
                defaultPath = DesktopLocalRuntimeHost.defaultBackendDirectory().absolutePath,
            ),
        )
    }

    fun changeDirectory(path: String?) {
        if (state.isSaving) return
        state = state.copy(isSaving = true, message = null, isError = false)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                if (path != null) DesktopLocalBackendDirectorySettings.save(secureSettingsStore, path)
                else DesktopLocalBackendDirectorySettings.resetToDefault(secureSettingsStore)
            }
            when (result) {
                is LocalBackendDirectoryValidation.Result.Valid -> {
                    state = state.copy(
                        currentPath = path?.trim(),
                        isSaving = false,
                        message = if (path == null) "Reset to default. Restarting the bundled runtime…"
                        else "Saved. Restarting the bundled runtime…",
                    )
                    onSaved()
                }
                is LocalBackendDirectoryValidation.Result.Invalid ->
                    state = state.copy(isSaving = false, message = result.reason, isError = true)
            }
        }
    }

    val actions = remember(scope, secureSettingsStore, onSaved) {
        DesktopLocalBackendDirectoryActions(
            onLoad = {
                val stored = DesktopLocalBackendDirectorySettings.readStoredPath(secureSettingsStore)
                state = state.copy(currentPath = stored)
            },
            onChangeDirectory = { changeDirectory(it) },
            onResetToDefault = { changeDirectory(null) },
        )
    }

    return state to actions
}

internal data class DesktopLocalConfigState(
    val providerState: DesktopLocalRuntimeProviderState,
    val providerActions: DesktopLocalRuntimeProviderActions,
    val directoryState: DesktopLocalBackendDirectoryState,
    val directoryActions: DesktopLocalBackendDirectoryActions,
    /** Health, Force restart and launch settings of the bundled runtime (F03, F05). */
    val runtime: DesktopLocalRuntimeController,
)

@Composable
internal fun rememberDesktopLocalConfigState(
    scope: CoroutineScope,
    secureSettingsStore: SecureSettingsStore,
    isLocalMode: Boolean,
    onRestartRequested: () -> Unit,
): DesktopLocalConfigState {
    val (providerState, providerActions) = rememberDesktopLocalRuntimeProviderState(
        scope = scope,
        onSaved = {
            if (isLocalMode) onRestartRequested()
        },
    )
    val (directoryState, directoryActions) = rememberDesktopLocalBackendDirectoryState(
        scope = scope,
        secureSettingsStore = secureSettingsStore,
        onSaved = {
            if (isLocalMode) onRestartRequested()
        },
    )
    val restartIfLocal by rememberUpdatedState { if (isLocalMode) onRestartRequested() }
    val runtime = remember(scope, secureSettingsStore) {
        DesktopLocalRuntimeController(
            store = secureSettingsStore,
            scope = scope,
            onRestartRequested = { restartIfLocal() },
        )
    }
    return DesktopLocalConfigState(
        providerState = providerState,
        providerActions = providerActions,
        directoryState = directoryState,
        directoryActions = directoryActions,
        runtime = runtime,
    )
}
