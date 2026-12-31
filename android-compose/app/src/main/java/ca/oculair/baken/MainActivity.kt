package ca.oculair.baken
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.Modifier
import ca.oculair.meridian.BuildConfig
import android.Manifest
import android.os.Bundle
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ca.oculair.baken.ui.mascot.MascotTransportLayer
import ca.oculair.baken.ui.mascot.ProvideMascotShell
import ca.oculair.baken.ui.notify.LocalAttentionPrefs
import ca.oculair.baken.ui.runtime.LocalAgentDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import ca.oculair.baken.platform.push.backgroundPushController
import ca.oculair.baken.data.model.AppTheme
import ca.oculair.baken.data.model.ThemePreset
import ca.oculair.baken.data.push.activePushHost
import ca.oculair.baken.data.runtime.forBackend
import ca.oculair.baken.debug.AutomationAuthBootstrap
import ca.oculair.baken.debug.ScriptedMicrophoneHook
import ca.oculair.baken.debug.TouchDispatchDiagnostics
import ca.oculair.baken.debug.debugRootPointerObserver
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import android.content.Intent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.navigation.compose.rememberNavController
import ca.oculair.baken.ui.shell.workspace.LocalShellTaskRegistry
import ca.oculair.baken.ui.common.LocalSnackbarDispatcher
import ca.oculair.baken.ui.common.SnackbarDispatcher
import ca.oculair.baken.ui.common.toOverlay
import ca.oculair.baken.ui.haptics.HapticEffects
import ca.oculair.baken.ui.host.Overlay
import ca.oculair.baken.ui.host.OverlayAction
import ca.oculair.baken.ui.host.OverlayHost
import ca.oculair.baken.ui.host.OverlayHostRoot
import ca.oculair.baken.ui.host.OverlayPresentation
import ca.oculair.baken.ui.host.OverlayResponse
import ca.oculair.baken.ui.host.rememberOverlayHost
import ca.oculair.baken.ui.navigation.AppNavGraph
import ca.oculair.baken.ui.pairing.journey.FirstOpenGate
import ca.oculair.baken.ui.screens.pairing.rememberAndroidScanCamera
import ca.oculair.baken.ui.theme.HighContrastPreference
import ca.oculair.baken.ui.theme.LocalHighContrastPreference
import ca.oculair.baken.ui.theme.LocalWindowSizeClass
import ca.oculair.baken.ui.theme.LettaTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject
    lateinit var deps: MainActivityDependencies

    @Inject lateinit var firstOpen: dagger.Lazy<ca.oculair.baken.ui.screens.pairing.AndroidFirstOpenPorts>

    private val settingsRepository get() = deps.settingsRepository
    private val crashReporter get() = deps.crashReporter
    private val rootModifier get() = debugRootPointerObserver().then(rootDebugSemantics())
    private val launchTarget = mutableStateOf<AppLaunchTarget?>(null)

    init {
        TouchDispatchDiagnostics.enableForDebugBuild()
    }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        ProfileCaptureKeyguardHelper.allowProfileCaptureLaunch(this)
        importAutomationPayloadFromLaunchIntent()
        launchTarget.value = PairLinkLaunchTarget.consume(intent, this, settingsRepository::activePushHost)
        enableEdgeToEdge()
        setContent {
            val windowSizeClass = calculateWindowSizeClass(this@MainActivity)
            val canvasOwner = settingsRepository.activeConfig.collectAsStateWithLifecycle().value
            val snackbarDispatcher = remember { SnackbarDispatcher() }
            val overlays = rememberOverlayHost()
            val appThemeState = settingsRepository.getTheme().collectAsStateWithLifecycle(initialValue = AppTheme.SYSTEM)
            val themePresetState = settingsRepository.getThemePreset().collectAsStateWithLifecycle(initialValue = ThemePreset.DEFAULT)
            val dynamicColorState = settingsRepository.getDynamicColor().collectAsStateWithLifecycle(initialValue = false)
            SnackbarForwardingEffect(snackbarDispatcher, overlays)
            LastCrashSnackbarEffect(overlays)
            ChatPushServiceStartEffect()

            CompositionLocalProvider(
                LocalHighContrastPreference provides remember { HighContrastPreference(deps.secureSettingsStore) },
                LocalSnackbarDispatcher provides snackbarDispatcher,
                LocalWindowSizeClass provides windowSizeClass,
                LocalAttentionPrefs provides deps.attentionPrefs,
                ca.oculair.baken.ui.host.LocalPaneWindowSemantics provides rootDebugSemantics(),
                LocalAgentDefaults provides remember(canvasOwner) { deps.agentDefaults.forBackend(canvasOwner) },
                ca.oculair.baken.ui.chat.voice.LocalMicrophoneDecorator provides ScriptedMicrophoneHook.decorator,
                LocalShellTaskRegistry provides deps.subagentRepository,
                ca.oculair.baken.ui.shell.workspace.LocalSharedNotebooks provides deps.sharedNotebooks,
                ca.oculair.baken.ui.shell.execution.LocalExecutionPickers provides deps.executionPickers,
                ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource provides deps.agentReplication,
            ) {
                LettaTheme(appTheme = appThemeState.value, themePreset = themePresetState.value, dynamicColor = dynamicColorState.value) {
                    ProvideMascotShell(
                        agents = deps.agentRepository.agents,
                        settings = deps.secureSettingsStore,
                        runs = deps.conversationRunRegistry,
                    ) {
                        Surface(modifier = rootModifier, color = MaterialTheme.colorScheme.background) {
                            OverlayHostRoot(overlays) {
                                MascotTransportLayer {
                                    ca.oculair.baken.ui.screens.canvas.AndroidCanvasHost(deps, canvasOwner) {
                                        val navController = rememberNavController()
                                        // Journey 1 (letta-mobile-fdkd9): a phone never set up opens on Welcome.
                                        FirstOpenGate(firstOpen.get(), { rememberAndroidScanCamera() }) { AppNavGraph(
                                            navController = navController,
                                            notificationTarget = firstOpen.get().chat.value?.let { (agent, chat) ->
                                                NotificationNavigationTarget(agent.value, chat.value)
                                            } ?: launchTarget.value,
                                            onNotificationTargetConsumed = {
                                                consumeLaunch(firstOpen.get().chat, launchTarget)
                                            },
                                        ) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // No reportFullyDrawn() here: it would fire before anything usable is drawn. The shell's
        // ReportFirstUsableContent feeds the activity's FullyDrawnReporter once its content is there (letta-mobile-1hzkq).
    }

    @Composable
    private fun SnackbarForwardingEffect(snackbarDispatcher: SnackbarDispatcher, overlays: OverlayHost) {
        val haptic = LocalHapticFeedback.current
        val view = LocalView.current
        LaunchedEffect(Unit) {
            // letta-mobile-ckmub.3.15: app screens' messages join the activity's one overlay queue.
            snackbarDispatcher.messages.collect { message ->
                HapticEffects.reject(haptic, view)
                overlays.show(message.toOverlay())
            }
        }
    }

    /** Surface the previous crash briefly without blocking the composer; copy/dismiss keeps the record on disk. */
    @Composable
    private fun LastCrashSnackbarEffect(overlays: OverlayHost) {
        val haptic = LocalHapticFeedback.current
        val view = LocalView.current
        val lastCrashState = crashReporter.lastCrash.collectAsStateWithLifecycle()
        LaunchedEffect(lastCrashState.value) {
            val crash = lastCrashState.value ?: return@LaunchedEffect
            HapticEffects.reject(haptic, view)
            val summary = "App crashed last run (${crash.type.substringAfterLast('.')}). Tap to copy."
            val copy = OverlayAction("Details") {
                val payload = "${crash.type}: ${crash.message}\n${crash.stackHead}"
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("Baken crash", payload))
                Toast.makeText(this@MainActivity, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            }
            overlays.show(Overlay.Snackbar(summary, presentation = OverlayPresentation.Long, response = OverlayResponse(copy)))
            crashReporter.dismiss()
        }
    }

    @Composable
    private fun ChatPushServiceStartEffect() {
        androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
            backgroundPushController().reconcile(activityResumed = true)
        }
        val notificationPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
            onResult = { granted ->
                backgroundPushController().reconcile(activityResumed = granted)
            },
        )
        LaunchedEffect(Unit) {
            val delivery = backgroundPushController()
            if (delivery.preference.value == ca.oculair.baken.data.push.policy.BackgroundPushPreference.Disabled) return@LaunchedEffect
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return@LaunchedEffect
            }
        }
    }

    /** letta-mobile-erx7m: logs DOWN/UP/CANCEL reaching the window and whether it was handled. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(ev)
        TouchDispatchDiagnostics.onDispatched(ev, handled)
        return handled
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        importAutomationPayloadFromLaunchIntent()
        launchTarget.value = PairLinkLaunchTarget.consume(intent, this, settingsRepository::activePushHost)
    }

    private fun importAutomationPayloadFromLaunchIntent() {
        val encodedPayload = intent.getStringExtra(AutomationAuthBootstrap.EXTRA_PAYLOAD_BASE64)
            ?.trim()
            .orEmpty()
        if (encodedPayload.isBlank()) {
            return
        }
        // letta-mobile-by4vm.1: exported activity — release builds never stage the extra.
        if (!AutomationAuthBootstrap.acceptsLaunchPayload) {
            intent.removeExtra(AutomationAuthBootstrap.EXTRA_PAYLOAD_BASE64)
            return
        }
        getSharedPreferences(AutomationAuthBootstrap.PREFS_NAME, MODE_PRIVATE)
            .edit(commit = true) {
                putString(AutomationAuthBootstrap.KEY_PAYLOAD_BASE64, encodedPayload)
            }
        AutomationAuthBootstrap.importPendingConfig(this, settingsRepository)
        intent.removeExtra(AutomationAuthBootstrap.EXTRA_PAYLOAD_BASE64)
    }
    companion object {
        /** Android accessibility binding for root-debug capture diagnostics. */
        internal fun rootDebugSemantics(debug: Boolean = BuildConfig.DEBUG, flavor: String = BuildConfig.FLAVOR): Modifier =
            if (debug && flavor == "root") Modifier.semantics { testTagsAsResourceId = true } else Modifier
    }
}

/** A setup conversation precedes a pending share. Only consume the displayed launch. */
internal fun <T> consumeLaunch(setup: MutableState<T?>, pending: MutableState<AppLaunchTarget?>) {
    if (setup.value != null) setup.value = null else pending.value = null
}
