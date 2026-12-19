package com.letta.mobile.desktop

import com.letta.mobile.data.clientstore.LoginWindowPreference
import com.letta.mobile.ui.window.rememberDesktopWindowState
import com.letta.mobile.ui.components.beam.telemetry.installBeamShaderTelemetry
import com.letta.mobile.data.canvas.bubble.CanvasBubbleLayout
import com.letta.mobile.desktop.avatar.rive.DesktopMascotHost
import com.letta.mobile.desktop.data.DesktopPreferences
import com.letta.mobile.desktop.data.DesktopFileSecureSettingsStore
import com.letta.mobile.desktop.runtime.DesktopLocalBackendDirectorySettings
import com.letta.mobile.data.desktop.lifecycle.DesktopNodeLaunch
import com.letta.mobile.ui.chat.surface.CanvasBubbleLayoutHost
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
import com.letta.mobile.data.desktop.lifecycle.DesktopStallMonitor
import com.letta.mobile.data.desktop.lifecycle.NativeDesktopLifecycle
import com.letta.mobile.data.memory.graph.MemoryGraphTunings
import com.letta.mobile.data.node.core.CoreIdentityProcess
import com.letta.mobile.data.node.core.DesktopPlatformSignals
import com.letta.mobile.data.node.core.withCoreIdentity
import com.letta.mobile.data.node.control.executionPickers
import com.letta.mobile.data.node.control.replication
import com.letta.mobile.data.node.membership.memberSections
import com.letta.mobile.desktop.markdown.DesktopMermaidDiagramRenderer
import com.letta.mobile.desktop.security.DesktopIrohIdentity
import com.letta.mobile.desktop.touch.DesktopTouchKeyboardHost
import com.letta.mobile.ui.markdown.LocalMermaidDiagramRenderer
import com.letta.mobile.ui.mascot.LocalMascotHost
import com.letta.mobile.ui.mascot.LocalMascotRegistry
import com.letta.mobile.ui.mascot.LocalMascotTransport
import com.letta.mobile.ui.mascot.MascotCursorCapture
import com.letta.mobile.ui.mascot.MascotIdentityRegistry
import com.letta.mobile.ui.mascot.MascotTransport
import com.letta.mobile.ui.memory.LocalMemoryGraphTunings
import com.letta.mobile.ui.shell.workspace.LocalShellMembers
import com.letta.mobile.ui.shell.workspace.ShellWorkspaceHeaderState
import com.letta.mobile.ui.theme.HighContrastPreference
import com.letta.mobile.ui.theme.LocalHighContrastPreference
import com.letta.mobile.ui.window.DesktopApplicationMenu
import com.letta.mobile.ui.window.LocalSecondaryWindowHost
import com.letta.mobile.ui.window.desktopWindowExceptionHandlerFactory
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.application.SingleInstanceRestoreEffect
import dev.nucleusframework.application.aotTraining
import dev.nucleusframework.application.nucleusApplication
import com.letta.mobile.desktop.hidpi.LinuxAwtScale
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.launcher.windows.WindowsJumpListManager
import dev.nucleusframework.window.tao.LocalWindowExceptionHandlerFactory
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration.Companion.seconds
import com.letta.mobile.ui.theme.tokens.desktop.DesktopWindowTokens
/** Scale shared UI for desktop. The letta.desktop.density property accepts values from 0.5 to 1.0. */
private val DESKTOP_DENSITY_SCALE: Float =
    System.getProperty("letta.desktop.density")?.toFloatOrNull()?.takeIf { it in 0.5f..1.0f } ?: 0.8f

internal const val LETTA_WINDOWS_AUMID = "com.letta.desktop"
@OptIn(ExperimentalComposeUiApi::class)
internal val CrashReportingExceptionHandlerFactory = desktopWindowExceptionHandlerFactory(
    logCrash = DesktopCrashReporter::logCrash,
    userMessage = DesktopCrashReporter::userMessage,
    crashLogPath = DesktopCrashReporter::crashLogPath,
)

private const val LINUX_APP_ID = "ca.oculair.meridian.desktop"
internal const val DESKTOP_APP_NAME = com.letta.mobile.data.model.DisplayNames.PRODUCT

/** How long packaging's AOT training run keeps the app open, so startup's loads finish too. */
private val AOT_TRAINING_SETTLE = 15.seconds
internal val LocalDesktopCoreIdentity = staticCompositionLocalOf<CoreIdentityProcess?> { null }

fun main(args: Array<String>) = kotlinx.coroutines.runBlocking { // owns the process scope; returns once the record is flushed
    if (dev.nucleusframework.core.runtime.ExecutableRuntime.isGraalVmNativeImage) {
        keepWindowsAwtHeadful()
        dev.nucleusframework.graalvm.GraalVmInitializer.initialize()
    }
    if (Platform.Current == Platform.Linux) System.getProperty("nucleus.app.id") ?: System.setProperty("nucleus.app.id", LINUX_APP_ID)
    com.letta.mobile.data.bakenhome.BakenHomeMigration.runAtStartup() // older data moves into ~/.baken first
    val backend = DesktopLocalBackendDirectorySettings.readEffectiveDirectory(DesktopFileSecureSettingsStore())
    if (!DesktopNodeLaunch.claim(backend, args)) return@runBlocking
    com.letta.mobile.util.flight.installDesktopTelemetry(DESKTOP_APP_NAME, this).use {
        installBeamShaderTelemetry()
        LinuxAwtScale().run()
        DesktopCrashReporter.installGlobalHandler()
        // JDK connections (the updater, HttpURLConnection) follow the operating system's proxy, PAC included.
        com.letta.mobile.data.transport.http.JvmHttpClients.installOsProxy()
        // An Iroh host relays an agent's shell_layout calls here; they change the shell on screen.
        com.letta.mobile.data.shell.layout.edit.ShellLayoutRelay.install()
        val platform = DesktopPlatformSignals(NativeDesktopLifecycle.connectivity())
        try {
            withCoreIdentity(
                DesktopIrohIdentity::loadOrCreate, platform.signals, com.letta.mobile.desktop.core.DesktopCoreRuntime::activate,
            ) { coreIdentity ->
                com.letta.mobile.desktop.startup.DesktopStartupPrewarm(
                    this, platform.signals, { desktopConfigStore }, { com.letta.mobile.desktop.runtime.DesktopLocalRuntimeHost.appServer },
                    { com.letta.mobile.desktop.canvas.DesktopNotebookCanvasStore.documents },
                    { if (Platform.Current == Platform.Windows) com.letta.mobile.desktop.touch.DesktopWindowsTouchKeyboard },
                    coreIdentity = coreIdentity,
                ).start()
                com.letta.mobile.data.observability.startKotzillaMonitoring()
                if (com.letta.mobile.desktop.phone.desktopPhoneModeRequested()) {
                    com.letta.mobile.desktop.phone.runDesktopPhoneApplication(args, platform)
                    return@withCoreIdentity
                }
                if (Platform.Current == Platform.Windows) {
                    System.setProperty("nucleus.app.aumid", LETTA_WINDOWS_AUMID)
                    WindowsJumpListManager.setProcessAppId(LETTA_WINDOWS_AUMID)
                }
                runDesktopApplication(args, DesktopWindowActivationHandler(), coreIdentity, platform)
            }
        } finally {
            com.letta.mobile.desktop.runtime.DesktopBundledRuntimeNode.stopAndJoin()
            com.letta.mobile.desktop.runtime.DesktopLocalRuntimeHost.appServer.close()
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
            com.letta.mobile.ui.shell.execution.LocalExecutionPickers provides remember(coreIdentity) { coreIdentity?.executionPickers() },
            com.letta.mobile.ui.shell.placement.LocalAgentReplicationSource provides remember(coreIdentity) { coreIdentity?.replication() },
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
    com.letta.mobile.ui.text.WarmDesktopSpellcheck()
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
private fun DebugWindows(graphTunings: com.letta.mobile.data.memory.graph.MemoryGraphTunings) {
    // Realtime shader lookdev, for tuning the ambient glow against the real app theme and backend state.
    if (System.getenv("LETTA_SHADER_LOOKDEV") == "1") {
        com.letta.mobile.desktop.lookdev.ShaderLookdevWindow()
    }
    // Canvas Workspace verification host.
    if (System.getenv("MERIDIAN_CANVAS_DEBUG") == "1") {
        com.letta.mobile.desktop.canvas.CanvasDebugWindow()
    }
    if (System.getenv("MERIDIAN_GRAPH_LOOKDEV") == "1") {
        val store = com.letta.mobile.desktop.data.defaultDesktopStateDirectory().resolve("dev/memory-graph-tuning.json")
        com.letta.mobile.ui.memory.MemoryGraphTuningWindow(store, graphTunings)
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
