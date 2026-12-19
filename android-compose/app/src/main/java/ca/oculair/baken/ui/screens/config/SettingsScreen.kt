package ca.oculair.baken.ui.screens.config

import ca.oculair.baken.util.attr
import ca.oculair.baken.platform.push.backgroundPushController
import ca.oculair.baken.ui.settings.push.pushSettingsContributions
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ca.oculair.meridian.R
import ca.oculair.baken.data.settings.NotificationSettings
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.platform.BatteryOptimizationHelper
import ca.oculair.baken.runtime.local.copyRuntimeLifecycleLog
import ca.oculair.baken.ui.common.LocalSnackbarDispatcher
import ca.oculair.baken.ui.notify.LocalAttentionPrefs
import ca.oculair.baken.ui.screens.pairing.PairingViewModel
import ca.oculair.baken.ui.settings.BackendSettingsActions
import ca.oculair.baken.ui.settings.SavedBackends
import ca.oculair.baken.ui.settings.SettingsConnectionContext
import ca.oculair.baken.ui.settings.SettingsPageServices
import ca.oculair.baken.ui.settings.SettingsPageState
import ca.oculair.baken.ui.settings.rememberCoreNodeSettings
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.shellSettingsPage
import ca.oculair.baken.util.Telemetry

/** Binds Android's services to the shared Settings page. */
internal fun androidSettingsPage(
    onBack: () -> Unit,
    destinations: SettingsDestinations,
    connection: () -> ca.oculair.baken.data.model.BackendConnectionStatus,
) = ShellPageContent<ShellDestination.Settings> { destination, modifier ->
    val viewModel: ConfigViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val config by viewModel.backendConfig.collectAsStateWithLifecycle()
    val snackbar = LocalSnackbarDispatcher.current
    val context = LocalContext.current
    val pairing: PairingViewModel = hiltViewModel()
    val importModel = rememberLocalModelImportLauncher(viewModel, context)
    val inputs = AndroidSettingsInputs(
        viewModel = viewModel,
        destinations = destinations,
        battery = rememberBatteryOptimizationState(context),
        onImportModel = { importModel.launch(arrayOf("application/octet-stream", "*/*")) },
        onSaveModel = { viewModel.saveConfig(onSuccess = { snackbar.dispatch(CONFIG_SAVED) }, onError = snackbar::dispatch) },
        onCopyRuntimeLog = { snackbar.dispatch(copyRuntimeLifecycleLog(context)) },
        onStopRuntime = viewModel::stopLocalRuntime,
    )
    val services = SettingsPageServices(
        backend = BackendSettingsActions(
            onConfigSaved = { saved ->
                viewModel.saveBackend(saved, onSuccess = { snackbar.dispatch(CONFIG_SAVED); onBack() }, onError = snackbar::dispatch)
            },
            onTokenCleared = { viewModel.clearToken(snackbar::dispatch) },
            testConnection = viewModel.connectionTester,
            onScanToConnect = destinations.onScanToConnect,
        ),
        pairing = pairing.installAndPair(context, pairing.agents.collectAsStateWithLifecycle().value, onOpenChat = onBack),
        appearance = viewModel.appearance,
        chat = viewModel.chat,
        notifications = NotificationSettings(LocalAttentionPrefs.current),
        onOpenProviders = destinations.onProviders,
        contributions = androidSettingsContributions(uiState, inputs) + pushSettingsContributions(context.backgroundPushController()) {
            backgroundDeliverySection(inputs.battery.exempt, inputs.battery.requestExemption)
        } + rememberCoreNodeSettings(viewModel.coreNodeSettings),
    )
    val backends by viewModel.backends.collectAsStateWithLifecycle()
    val saved = SavedBackends(
        configs = backends, activeId = config.id,
        onSwitch = viewModel::switchBackend,
        onAdd = { added -> viewModel.addBackend(added, onSaved = { snackbar.dispatch(CONFIG_SAVED) }, onError = snackbar::dispatch) },
        onRemove = viewModel::removeBackend,
    )
    val activeConfig by viewModel.activeConfig.collectAsStateWithLifecycle()
    val hosts = SettingsConnectionContext(activeConfig, backends)
    val state = SettingsPageState(config, connection(), saved = saved, connectionContext = hosts)
    shellSettingsPage(state, services, onBack = onBack).Content(destination, modifier)
}

@Composable
private fun rememberLocalModelImportLauncher(viewModel: ConfigViewModel, context: Context): ActivityResultLauncher<Array<String>> {
    val snackbar = LocalSnackbarDispatcher.current
    return rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            viewModel.importLocalModel(
                uri = uri,
                onSuccess = { fileName -> snackbar.dispatch(context.getString(R.string.screen_config_local_model_import_success, fileName)) },
                onError = snackbar::dispatch,
            )
        }
    }
}
/** Battery optimization, re-read whenever the app resumes (the system dialog returns to it). */
@Composable
private fun rememberBatteryOptimizationState(context: Context): BatteryOptimizationState {
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbar = LocalSnackbarDispatcher.current
    var exempt by remember { mutableStateOf(BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)) }
    fun refresh(source: String) {
        exempt = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
        Telemetry.event("BatteryOptimization", "status", "source" attr source, "exempt" attr exempt)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh("requestReturned") }
    DisposableEffect(context, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh("resume") }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return BatteryOptimizationState(exempt) {
        requestBatteryOptimizationExemption(context, launcher, exempt) { snackbar.dispatch(it) }
    }
}
private const val CONFIG_SAVED = "Configuration saved"
