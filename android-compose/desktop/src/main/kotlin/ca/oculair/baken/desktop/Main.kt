package ca.oculair.baken.desktop

import ca.oculair.baken.data.clientstore.LoginWindowPreference
import ca.oculair.baken.ui.window.rememberDesktopWindowState
import ca.oculair.baken.ui.components.beam.telemetry.installBeamShaderTelemetry
import ca.oculair.baken.data.canvas.bubble.CanvasBubbleLayout
import ca.oculair.baken.desktop.avatar.rive.DesktopMascotHost
import ca.oculair.baken.desktop.data.DesktopPreferences
import ca.oculair.baken.desktop.data.DesktopFileSecureSettingsStore
import ca.oculair.baken.desktop.runtime.DesktopLocalBackendDirectorySettings
import ca.oculair.baken.data.desktop.lifecycle.DesktopNodeLaunch
import ca.oculair.baken.ui.chat.surface.CanvasBubbleLayoutHost
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.runtime.collectAsState
import ca.oculair.baken.data.desktop.lifecycle.DesktopStallMonitor
import ca.oculair.baken.data.desktop.lifecycle.NativeDesktopLifecycle
import ca.oculair.baken.data.memory.graph.MemoryGraphTunings
import ca.oculair.baken.data.node.core.CoreIdentityProcess
import ca.oculair.baken.data.node.core.DesktopPlatformSignals
import ca.oculair.baken.data.node.core.withCoreIdentity
import ca.oculair.baken.data.node.control.executionPickers
import ca.oculair.baken.data.node.control.replication
import ca.oculair.baken.data.node.membership.memberSections
import ca.oculair.baken.desktop.markdown.DesktopMermaidDiagramRenderer
import ca.oculair.baken.desktop.security.DesktopIrohIdentity
import ca.oculair.baken.desktop.touch.DesktopTouchKeyboardHost
import ca.oculair.baken.ui.markdown.LocalMermaidDiagramRenderer
import ca.oculair.baken.ui.mascot.LocalMascotHost
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.mascot.LocalMascotTransport
import ca.oculair.baken.ui.mascot.MascotCursorCapture
import ca.oculair.baken.ui.mascot.MascotIdentityRegistry
import ca.oculair.baken.ui.mascot.MascotTransport
import ca.oculair.baken.ui.memory.LocalMemoryGraphTunings
import ca.oculair.baken.ui.shell.workspace.LocalShellMembers
import ca.oculair.baken.ui.shell.workspace.ShellWorkspaceHeaderState
import ca.oculair.baken.ui.theme.HighContrastPreference
import ca.oculair.baken.ui.theme.LocalHighContrastPreference
import ca.oculair.baken.ui.window.DesktopApplicationMenu
import ca.oculair.baken.ui.window.LocalSecondaryWindowHost
import ca.oculair.baken.ui.window.desktopWindowExceptionHandlerFactory
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.application.SingleInstanceRestoreEffect
import dev.nucleusframework.application.aotTraining
import dev.nucleusframework.application.nucleusApplication
import ca.oculair.baken.desktop.hidpi.LinuxAwtScale
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.launcher.windows.WindowsJumpListManager
import dev.nucleusframework.window.tao.LocalWindowExceptionHandlerFactory
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration.Companion.seconds
import ca.oculair.baken.ui.theme.tokens.desktop.DesktopWindowTokens
/** Scale shared UI for desktop. The letta.desktop.density property accepts values from 0.5 to 1.0. */
private val DESKTOP_DENSITY_SCALE: Float =
    System.getProperty("letta.desktop.density")?.toFloatOrNull()?.takeIf { it in 0.5f..1.0f } ?: 0.8f

internal const val LETTA_WINDOWS_AUMID = "com.letta.desktop"
private suspend fun startOptionalJoinedOwner(scope: kotlinx.coroutines.CoroutineScope): AutoCloseable? {
    val config = System.getProperty("baken.joinedOwner.config") ?: return null
    val runtime = ca.oculair.baken.desktop.runtime.DesktopLettaCodeRuntimeLocator.locate()
    val library = ca.oculair.baken.data.node.core.CoreSliceLaunch.fromSystem().library
    return ca.oculair.baken.data.node.joinwriter.startJoinedDesktopOwner(
        scope, java.io.File(config), runtime?.nodeExecutable, runtime?.lettaEntryPoint, library,
    ) { System.err.println("[JoinedOwner] $it") }
}

@OptIn(ExperimentalComposeUiApi::class)
internal val CrashReportingExceptionHandlerFactory = desktopWindowExceptionHandlerFactory(
    logCrash = DesktopCrashReporter::logCrash,
    userMessage = DesktopCrashReporter::userMessage,
    crashLogPath = DesktopCrashReporter::crashLogPath,
)

private const val LINUX_APP_ID = "ca.oculair.baken.desktop"
internal const val DESKTOP_APP_NAME = ca.oculair.baken.data.model.DisplayNames.PRODUCT

/** How long packaging's AOT training run keeps the app open, so startup's loads finish too. */
private val AOT_TRAINING_SETTLE = 15.seconds
internal val LocalDesktopCoreIdentity = staticCompositionLocalOf<CoreIdentityProcess?> { null }

fun main(args: Array<String>) = kotlinx.coroutines.runBlocking { // owns the process scope; returns once the record is flushed
    if (dev.nucleusframework.core.runtime.ExecutableRuntime.isGraalVmNativeImage) {
        keepWindowsAwtHeadful()
        dev.nucleusframework.graalvm.GraalVmInitializer.initialize()
    }
    if (Platform.Current == Platform.Linux) System.getProperty("nucleus.app.id") ?: System.setProperty("nucleus.app.id", LINUX_APP_ID)
    ca.oculair.baken.data.bakenhome.BakenHomeMigration.runAtStartup() // older data moves into ~/.baken first
    val backend = DesktopLocalBackendDirectorySettings.readEffectiveDirectory(DesktopFileSecureSettingsStore())
    if (!DesktopNodeLaunch.claim(backend, args)) return@runBlocking
    ca.oculair.baken.util.flight.installDesktopTelemetry(DESKTOP_APP_NAME, this).use {
        installBeamShaderTelemetry()
        LinuxAwtScale().run()
        DesktopCrashReporter.installGlobalHandler()
        // JDK connections (the updater, HttpURLConnection) follow the operating system's proxy, PAC included.
        ca.oculair.baken.data.transport.http.JvmHttpClients.installOsProxy()
        // An Iroh host relays an agent's shell_layout calls here; they change the shell on screen.
        ca.oculair.baken.data.shell.layout.edit.ShellLayoutRelay.install()
        val platform = DesktopPlatformSignals(NativeDesktopLifecycle.connectivity())
        val joined = startOptionalJoinedOwner(this)
        try {
            withCoreIdentity(
                DesktopIrohIdentity::loadOrCreate, platform.signals, ca.oculair.baken.desktop.core.DesktopCoreRuntime::activate,
            ) { coreIdentity ->
                ca.oculair.baken.desktop.startup.DesktopStartupPrewarm(
                    this, platform.signals, { desktopConfigStore }, { ca.oculair.baken.desktop.runtime.DesktopLocalRuntimeHost.appServer },
                    { ca.oculair.baken.desktop.canvas.DesktopNotebookCanvasStore.documents },
                    { if (Platform.Current == Platform.Windows) ca.oculair.baken.desktop.touch.DesktopWindowsTouchKeyboard },
                    coreIdentity = coreIdentity,
                ).start()
                ca.oculair.baken.data.observability.startKotzillaMonitoring()
                if (ca.oculair.baken.desktop.phone.desktopPhoneModeRequested()) {
                    ca.oculair.baken.desktop.phone.runDesktopPhoneApplication(args, platform)
                    return@withCoreIdentity
                }
                if (Platform.Current == Platform.Windows) {
                    System.setProperty("nucleus.app.aumid", LETTA_WINDOWS_AUMID)
                    WindowsJumpListManager.setProcessAppId(LETTA_WINDOWS_AUMID)
                }
                runDesktopApplication(args, DesktopWindowActivationHandler(), coreIdentity, platform)
            }
        } finally {
            joined?.close()
            ca.oculair.baken.desktop.runtime.DesktopBundledRuntimeNode.stopAndJoin()
            ca.oculair.baken.desktop.runtime.DesktopLocalRuntimeHost.appServer.close()
        }
    }
    // Nucleus normally exits immediately. Let the node, child process and telemetry finish first.
    kotlin.system.exitProcess(0)
}

@OptIn(ExperimentalComposeUiApi::class)
private fun runDesktopApplication(
    args: Array<String>,
    activationHandler: DesktopWindowActivationHandler,
    coreIdentity: CoreIdentityProcess?,
    platform: DesktopPlatformSignals,
) {
    val deepLinkSequence = AtomicLong()
    val deepLinks = MutableStateFlow<DesktopDeepLinkRequest?>(null)
    val quickQuery = DesktopQuickQueryCoordinator()
    nucleusApplication(args = args, exitProcessOnExit = false) {
        val nucleusScope = this
        DesktopStallReportingEffect(nucleusScope)
        val initiallyVisible = remember {
            LoginWindowPreference(DesktopPreferences.store).initiallyVisible(NativeDesktopLifecycle)
        }
        val restoreRequested by activationHandler.restoreRequested.collectAsState()
        val visible = initiallyVisible || restoreRequested
        val onDeepLink: (java.net.URI) -> Unit = { uri ->
            deepLinks.value = DesktopDeepLinkRequest(deepLinkSequence.incrementAndGet(), uri)
        }
        PrepareDesktopApplication(activationHandler, onDeepLink)
        var windowTitle by remember { mutableStateOf(DESKTOP_APP_NAME) }
        // The title bar reads the live identity and sidebar controls from its sibling shell.
        val headerChrome = remember { mutableStateOf<ShellWorkspaceHeaderState?>(null) }
        DesktopWindowContent(coreIdentity) { mascots, graphTunings ->
            DesktopJewelWindow(
                // Hide on close to keep background agents running. A system quit still exits.
                onCloseRequest = {
                    if (nucleusScope.isQuitting) nucleusScope.exitApplication() else activationHandler.hideWindow()
                },
                title = windowTitle,
                state = rememberDesktopWindowState(DesktopWindowTokens.mainWidth, DesktopWindowTokens.mainHeight),
                visible = visible,
                header = headerChrome,
            ) {
                val window = rememberDesktopMainWindow(nucleusWindow, visible, platform, activationHandler)
                // Unattended launches only (CI smoke, native metadata tracing).
                DesktopUnattendedLaunchEffect(quickQuery, nucleusScope::exitApplication) { link ->
                    onDeepLink(java.net.URI(link))
                }
                DesktopMainShell(
                    shell = {
                        remember(nucleusScope, window, deepLinks, quickQuery) {
                            DesktopAppShellBindings(nucleusScope, window, deepLinks, quickQuery)
                        }
                    },
                    mascots = mascots,
                    onActiveTitleChange = { windowTitle = it },
                    onHeaderChromeChange = { headerChrome.value = it },
                )
            }
            DesktopQuickQueryWindow(quickQuery)
            DebugWindows(graphTunings)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DesktopWindowContent(
    coreIdentity: CoreIdentityProcess?,
    content: @Composable (MascotIdentityRegistry, MemoryGraphTunings) -> Unit,
) {
    val mascots = remember { MascotIdentityRegistry() }
    // One mascot per agent, moved between the seats the surfaces declare.
    val mascotTransport = remember { MascotTransport() }
    val graphTunings = remember { MemoryGraphTunings() }
    val members = remember(coreIdentity) { coreIdentity?.memberSections(DesktopIrohIdentity::loadOrCreate) }
    DesktopApplicationMenu(DESKTOP_APP_NAME) {
        val highContrast = remember { HighContrastPreference(DesktopPreferences.store) }
        CompositionLocalProvider(
            LocalDensity provides rememberDesktopDensity(),
            LocalDesktopCoreIdentity provides coreIdentity,
            LocalShellMembers provides members?.collectAsState(initial = null)?.value,
            ca.oculair.baken.ui.shell.execution.LocalExecutionPickers provides remember(coreIdentity) { coreIdentity?.executionPickers() },
            ca.oculair.baken.ui.shell.placement.LocalAgentReplicationSource provides remember(coreIdentity) { coreIdentity?.replication() },
            LocalMemoryGraphTunings provides graphTunings,
            LocalWindowExceptionHandlerFactory provides CrashReportingExceptionHandlerFactory,
            LocalMermaidDiagramRenderer provides DesktopMermaidDiagramRenderer,
            LocalHighContrastPreference provides highContrast,
            LocalMascotHost provides DesktopMascotHost,
            LocalMascotRegistry provides mascots,
            LocalMascotTransport provides mascotTransport,
            LocalSecondaryWindowHost provides DesktopSecondaryWindows,
        ) {
            // Raise the OS keyboard when a Windows text session starts from touch.
            DesktopTouchKeyboardHost { content(mascots, graphTunings) }
        }
    }
}

@Composable
private fun DesktopMainShell(
    shell: @Composable () -> DesktopAppShellBindings,
    mascots: MascotIdentityRegistry,
    onActiveTitleChange: (String) -> Unit,
    onHeaderChromeChange: (ShellWorkspaceHeaderState) -> Unit,
) {
    // Ctrl+scroll scales the shell and leaves the sibling title bar at its fixed size.
    DesktopChatFontScaleHost {
        MascotCursorCapture(mascots) {
            CanvasBubbleLayoutHost(CanvasBubbleLayout.Desktop, DesktopPreferences.bubbleLayout) {
                LettaDesktopApp(
                    shell = shell(),
                    onActiveTitleChange = onActiveTitleChange,
                    onHeaderChromeChange = onHeaderChromeChange,
                )
            }
        }
    }
}

@Composable
private fun DesktopStallReportingEffect(scope: NucleusApplicationScope) {
    val watchdog = remember { DesktopStallMonitor(DesktopCrashReporter::logDiagnostic) }
    DisposableEffect(scope, watchdog) {
        scope.onUnresponsive(watchdog::onUnresponsive)
        scope.onResponsive(watchdog::onResponsive)
        onDispose {
            scope.onUnresponsive {}
            scope.onResponsive {}
        }
    }
}

@Composable
private fun NucleusApplicationScope.PrepareDesktopApplication(
    activation: DesktopWindowActivationHandler, onLink: (java.net.URI) -> Unit,
) {
    ca.oculair.baken.ui.text.WarmDesktopSpellcheck()
    aotTraining(AOT_TRAINING_SETTLE)
    onDeepLink { uri ->
        onLink(uri)
        activation.showUserThatAppIsRunning()
    }
    SingleInstanceRestoreEffect { activation.showUserThatAppIsRunning() }
    androidx.compose.runtime.LaunchedEffect(activation) { DesktopNodeLaunch.collectRestores(activation::showUserThatAppIsRunning) }
}

@Composable
private fun rememberDesktopDensity(): Density {
    val platformDensity = LocalDensity.current
    return remember(platformDensity) {
        Density(density = platformDensity.density * DESKTOP_DENSITY_SCALE, fontScale = platformDensity.fontScale)
    }
}

/**
 * The extra windows that only open when their environment variable is set. They are kept together, and out of
 * [runDesktopApplication], because each one is a whole verification surface that has nothing to do with bringing up
 * the app - and because appending the next one to the startup path is how that function grows without anyone deciding it should.
 */
@Composable
private fun DebugWindows(graphTunings: ca.oculair.baken.data.memory.graph.MemoryGraphTunings) {
    // Realtime shader lookdev, for tuning the ambient glow against the real app theme and backend state.
    if (System.getenv("LETTA_SHADER_LOOKDEV") == "1") {
        ca.oculair.baken.desktop.lookdev.ShaderLookdevWindow()
    }
    // Canvas Workspace verification host.
    if (System.getenv("MERIDIAN_CANVAS_DEBUG") == "1") {
        ca.oculair.baken.desktop.canvas.CanvasDebugWindow()
    }
    if (System.getenv("MERIDIAN_GRAPH_LOOKDEV") == "1") {
        val store = ca.oculair.baken.desktop.data.defaultDesktopStateDirectory().resolve("dev/memory-graph-tuning.json")
        ca.oculair.baken.ui.memory.MemoryGraphTuningWindow(store, graphTunings)
    }
}

/**
 * Nucleus' GraalVmInitializer makes AWT headless whenever the native-image builder ran headless,
 * which it always does, so every native image would start headless. Text fields copy and paste
 * through the AWT system clipboard (Compose's desktop Clipboard), which a headless toolkit refuses
 * with a HeadlessException that Compose swallows: paste did nothing. On Windows a native image asks
 * for the real toolkit first (no AWT window opens; the clipboard, Robot and image ingress need it),
 * and the initializer only sets the property when it is absent. Linux text fields use Nucleus' own
 * clipboard instead.
 */
private fun keepWindowsAwtHeadful() {
    if (Platform.Current == Platform.Windows) System.getProperties().putIfAbsent("java.awt.headless", "false")
}
