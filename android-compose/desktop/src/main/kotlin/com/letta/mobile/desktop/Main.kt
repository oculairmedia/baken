package com.letta.mobile.desktop

import com.letta.mobile.desktop.window.DesktopSecondaryWindows
import com.letta.mobile.desktop.window.DesktopWindowActivationHandler
import com.letta.mobile.ui.components.beam.telemetry.installBeamShaderTelemetry
import com.letta.mobile.data.canvas.bubble.CanvasBubbleLayout
import com.letta.mobile.desktop.data.DesktopPreferences
import com.letta.mobile.ui.chat.surface.CanvasBubbleLayoutHost
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.rememberWindowState
import com.letta.mobile.desktop.markdown.DesktopMermaidDiagramRenderer
import com.letta.mobile.desktop.touch.DesktopTouchKeyboardHost
import com.letta.mobile.ui.markdown.LocalMermaidDiagramRenderer
import com.letta.mobile.ui.mascot.MascotCursorCapture
import com.letta.mobile.ui.window.LocalSecondaryWindowHost
import dev.nucleusframework.application.SingleInstanceRestoreEffect
import dev.nucleusframework.application.aotTraining
import dev.nucleusframework.application.nucleusApplication
import com.letta.mobile.desktop.hidpi.LinuxAwtScale
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.launcher.windows.WindowsJumpListManager
import dev.nucleusframework.window.tao.LocalWindowExceptionHandlerFactory
import dev.nucleusframework.window.tao.WindowExceptionHandlerFactory
import com.letta.mobile.data.shell.ShellRouteWalk
import com.letta.mobile.data.transport.iroh.readiness.IrohReadinessProbe
import com.letta.mobile.desktop.probes.DesktopDialogProbes
import com.letta.mobile.desktop.probes.DesktopNativeProbes
import com.letta.mobile.desktop.touch.DesktopWindowsInputPane
import androidx.compose.ui.platform.LocalClipboard
import java.net.URI
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration.Companion.seconds
import com.letta.mobile.ui.theme.tokens.desktop.DesktopWindowTokens

/**
 * How much smaller desktop draws than the shared Android-density UI.
 *
 * 0.8 was chosen against the Home dashboard, the recents list and the composer,
 * the three surfaces where the Android sizing was most obviously wrong on a
 * monitor. Override at runtime with `-Dletta.desktop.density=0.9` to compare
 * without a rebuild; values outside 0.5..1.0 are ignored.
 */
private val DESKTOP_DENSITY_SCALE: Float =
    System.getProperty("letta.desktop.density")?.toFloatOrNull()?.takeIf { it in 0.5f..1.0f } ?: 0.8f

internal const val LETTA_WINDOWS_AUMID = "com.letta.desktop"
private const val LINUX_APP_ID = "ca.oculair.meridian.desktop"
internal const val DESKTOP_APP_NAME = com.letta.mobile.data.model.DisplayNames.PRODUCT

/** How long packaging's AOT training run keeps the app open, so startup's loads finish too. */
private val AOT_TRAINING_SETTLE = 15.seconds

fun main(args: Array<String>) = kotlinx.coroutines.runBlocking { // owns the process scope; returns once the record is flushed
    // A native image needs its resources dir, encodings and AWT setup before the prewarm below touches them.
    if (dev.nucleusframework.core.runtime.ExecutableRuntime.isGraalVmNativeImage) {
        keepWindowsAwtHeadful()
        dev.nucleusframework.graalvm.GraalVmInitializer.initialize()
    }
    // No launcher passes a native image jvmArgs: Linux gets the app id they carry (MPRIS registration) here.
    if (Platform.Current == Platform.Linux && System.getProperty("nucleus.app.id") == null) System.setProperty("nucleus.app.id", LINUX_APP_ID)
    com.letta.mobile.util.flight.installDesktopTelemetry(DESKTOP_APP_NAME, this).use {
        installBeamShaderTelemetry()
        LinuxAwtScale().run()
        DesktopCrashReporter.installGlobalHandler()
        // An Iroh host relays an agent's shell_layout calls here; they change the shell on screen.
        com.letta.mobile.data.shell.layout.edit.ShellLayoutRelay.install()
        com.letta.mobile.desktop.startup.DesktopStartupPrewarm(
            this, { desktopConfigStore }, { com.letta.mobile.desktop.runtime.DesktopLocalRuntimeHost.appServer },
            { com.letta.mobile.desktop.canvas.DesktopNotebookCanvasStore.documents },
            { if (Platform.Current == Platform.Windows) com.letta.mobile.desktop.touch.DesktopWindowsTouchKeyboard },
        ).start()
        // Kotzilla observability: before any UI composition, so the SDK captures startup too. Android boots it
        // via ContentProvider; Desktop (and any future WasmJS) call this wrapper. See KotzillaKmpMonitoring.kt.
        com.letta.mobile.data.observability.startKotzillaMonitoring()
        // Phone preview (`:desktop:runPhone`, docs/development/phone-preview.md): the same app in a
        // phone-sized window. Off unless the launch asks for it; the normal launch below is untouched.
        if (com.letta.mobile.desktop.phone.desktopPhoneModeRequested()) {
            com.letta.mobile.desktop.phone.runDesktopPhoneApplication(args)
            return@runBlocking
        }
        if (Platform.Current == Platform.Windows) {
            System.setProperty("nucleus.app.aumid", LETTA_WINDOWS_AUMID)
            WindowsJumpListManager.setProcessAppId(LETTA_WINDOWS_AUMID)
        }
        val activationHandler = DesktopWindowActivationHandler()
        runDesktopApplication(args, activationHandler)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun runDesktopApplication(
    args: Array<String>,
    activationHandler: DesktopWindowActivationHandler,
) {
    val deepLinkSequence = AtomicLong()
    val deepLinks = MutableStateFlow<DesktopDeepLinkRequest?>(null)
    val quickQuery = DesktopQuickQueryCoordinator()
    // Single instance in packaged builds (Nucleus's default); a `:desktop:run` starts beside an
    // installed copy instead of forwarding to it and exiting.
    nucleusApplication(args = args) {
            val nucleusScope = this
            // Packaging's AOT training run opens the window, lets startup settle, and exits itself.
            aotTraining(AOT_TRAINING_SETTLE)
            onDeepLink { uri ->
                deepLinks.value = DesktopDeepLinkRequest(deepLinkSequence.incrementAndGet(), uri)
                activationHandler.showUserThatAppIsRunning()
            }
            // A second launch with no deep link (desktop/Start Menu icon while
            // the primary is hidden to the tray) must still restore the window.
            SingleInstanceRestoreEffect {
                activationHandler.showUserThatAppIsRunning()
            }
            var windowTitle by remember { mutableStateOf(DESKTOP_APP_NAME) }
            // Lifted the same way as windowTitle: LettaDesktopApp owns the live
            // chat/shell state the header needs (identity block + sidebar
            // toggle), but the header itself renders in the custom title bar,
            // which is a composition sibling — not a descendant — of
            // LettaDesktopApp. See letta-mobile-3arhe.1.
            val headerChrome = remember { mutableStateOf<com.letta.mobile.ui.shell.workspace.ShellWorkspaceHeaderState?>(null) }
            val mascots = remember { com.letta.mobile.ui.mascot.MascotIdentityRegistry() }
            // The transport verb: one mascot per agent, moved between the seats the surfaces declare.
            val mascotTransport = remember { com.letta.mobile.ui.mascot.MascotTransport() }
            val graphTunings = remember { com.letta.mobile.data.memory.graph.MemoryGraphTunings() }
            val desktopDensity = rememberDesktopDensity() // pointer preference; the window owns platform density
            val highContrastPref = remember { com.letta.mobile.ui.theme.HighContrastPreference(DesktopPreferences.store) }
            CompositionLocalProvider(
                LocalDensity provides desktopDensity,
                com.letta.mobile.ui.memory.LocalMemoryGraphTunings provides graphTunings,
                LocalWindowExceptionHandlerFactory provides CrashReportingExceptionHandlerFactory,
                LocalMermaidDiagramRenderer provides DesktopMermaidDiagramRenderer,
                com.letta.mobile.ui.theme.LocalHighContrastPreference provides highContrastPref,
                // The native Rive bridge draws every live mascot; the shared MascotAvatar reads it here,
                // with the window-owned registry of identities, presence and the pointer.
                com.letta.mobile.ui.mascot.LocalMascotHost provides com.letta.mobile.desktop.avatar.rive.DesktopMascotHost,
                com.letta.mobile.ui.mascot.LocalMascotRegistry provides mascots,
                com.letta.mobile.ui.mascot.LocalMascotTransport provides mascotTransport,
                // Pop-out alerts and the dev windows open as Nucleus windows.
                LocalSecondaryWindowHost provides DesktopSecondaryWindows,
            ) {
                // Windows touchscreens: every text field that starts an input
                // session while the last pointer input came from a finger gets
                // the OS touch keyboard raised (and dismissed with the session).
                DesktopTouchKeyboardHost {
                    DesktopJewelWindow(
                        // Keep background agents and schedules alive; Quit remains available from the
                        // native tray menu. A system quit (macOS Cmd+Q, logout) closes every window,
                        // so this one lets it through instead of hiding.
                        onCloseRequest = {
                            if (nucleusScope.isQuitting) nucleusScope.exitApplication() else activationHandler.hideWindow()
                        },
                        title = windowTitle,
                        state = rememberWindowState(width = DesktopWindowTokens.mainWidth, height = DesktopWindowTokens.mainHeight),
                        header = headerChrome,
                    ) {
                        LaunchedEffect(nucleusWindow) {
                            activationHandler.attach(nucleusWindow)
                            // Windows 11 standard rounded corners + outline on the
                            // undecorated frame.
                            DesktopWindowsChrome.applyStandardChrome(nucleusWindow)
                            activationHandler.completeHides(nucleusWindow)
                        }
                        // Unattended launches only (CI smoke, native metadata tracing): probe the native paths
                        // user actions reach, prove Iroh is up, walk every page, quit.
                        val clipboard = LocalClipboard.current
                        LaunchedEffect(Unit) {
                            val probeReport = DesktopNativeProbes.requestedReport()
                            if (probeReport != null || ShellRouteWalk.requestedDwell() != null) {
                                val results = DesktopNativeProbes.runAll(clipboard, windowNativeProbes())
                                probeReport?.let { DesktopNativeProbes.report(it, results) }
                            }
                            IrohReadinessProbe.requestedMarker()?.let { IrohReadinessProbe.report(it, timeout = 60.seconds) }
                            val dwell = ShellRouteWalk.requestedDwell() ?: return@LaunchedEffect
                            ShellRouteWalk.walk(dwell) { deepLinks.value = DesktopDeepLinkRequest(deepLinkSequence.incrementAndGet(), URI(it)) }
                            quickQuery.open()
                            delay(dwell)
                            quickQuery.close()
                            nucleusScope.exitApplication()
                        }
                        // Ctrl+scroll scales app type, persisted across
                        // launches. Wraps the shell only, so the custom title
                        // bar (a composition sibling) keeps its fixed chrome
                        // metrics the way browser zoom leaves the browser's own
                        // chrome alone.
                        DesktopChatFontScaleHost {
                            // Every mascot in the app looks toward the cursor; capture it once, at the root.
                            MascotCursorCapture(mascots) {
                            // The minimised chat's mascot size, bar width and reply hold (letta-mobile-zxk2n.29).
                            CanvasBubbleLayoutHost(CanvasBubbleLayout.Desktop, DesktopPreferences.bubbleLayout) {
                            LettaDesktopApp(
                                shell = remember(nucleusScope, nucleusWindow, deepLinks, quickQuery) {
                                    DesktopAppShellBindings(nucleusScope, nucleusWindow, deepLinks, quickQuery)
                                },
                                onActiveTitleChange = { windowTitle = it },
                                onHeaderChromeChange = { headerChrome.value = it },
                            )
                            }
                            }
                        }
                    }
                    // Spotlight-style floating query bar, summoned by the global
                    // hotkey without raising the main window.
                    DesktopQuickQueryWindow(quickQuery)
                    DebugWindows(graphTunings)
                }
            }
        }
}

@Composable
private fun rememberDesktopDensity(): Density {
    val platformDensity = LocalDensity.current
    return remember(platformDensity) {
        Density(
            density = platformDensity.density * DESKTOP_DENSITY_SCALE,
            fontScale = platformDensity.fontScale,
        )
    }
}

/**
 * The extra windows that only open when their environment variable is set. They are kept together,
 * and out of [runDesktopApplication], because each one is a whole verification surface that has
 * nothing to do with bringing up the app - and because appending the next one to the startup path
 * is how that function grows without anyone deciding it should.
 */
@Composable
private fun DebugWindows(graphTunings: com.letta.mobile.data.memory.graph.MemoryGraphTunings) {
    // Realtime shader lookdev, for tuning the ambient glow against the real app theme and
    // backend state.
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
 * Replaces the default window exception handler with one that writes the full stack trace to the
 * crash log and survives the render races Compose can recover from. Anything else is rethrown with
 * a readable message and the crash log's path, and Nucleus's fatal path shows it in a native error
 * dialog before the app exits.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal val CrashReportingExceptionHandlerFactory = WindowExceptionHandlerFactory { _ ->
    WindowExceptionHandler { throwable ->
        if (isRecoverableRenderError(throwable)) {
            // Not fatal, and not ours to die over: the frame was drawn against a scene layer - a
            // menu, a tooltip, a dialog - that was disposed between the frame being scheduled and
            // being drawn. Compose draws the next frame against a live scene.
            //
            // Counted, not just noticed. Logging once per session answers "did it happen" and
            // nothing else - not how often, not whether a flash is one dropped frame or twenty in
            // a row. The count and the gap since the previous drop are what say how bad it is.
            val dropped = recoverableRenderFrames.incrementAndGet()
            val now = System.nanoTime()
            val previous = lastRecoverableRenderFrame.getAndSet(now)
            val sincePrevious = if (previous == 0L) -1L else (now - previous) / NANOS_PER_MILLI
            println("RENDER: dropped frame #$dropped" + if (sincePrevious < 0) " (first)" else " (+${sincePrevious}ms)")
            if (dropped == 1L) {
                DesktopCrashReporter.logCrash(throwable, context = "recoverable render frame")
            }
            return@WindowExceptionHandler
        }
        DesktopCrashReporter.logCrash(throwable, context = "window composition")
        val message = buildString {
            append(DesktopCrashReporter.userMessage(throwable))
            append("\n\nA crash log was written to:\n")
            append(DesktopCrashReporter.crashLogPath())
        }
        throw DesktopFatalError(message, throwable)
    }
}

/** A window failure the app cannot survive, carrying the message the fatal-error dialog shows. */
private class DesktopFatalError(message: String, cause: Throwable) : RuntimeException(message, cause)

/** How many frames this session has lost to the disposed-layer race. */
private val recoverableRenderFrames = java.util.concurrent.atomic.AtomicLong(0)

/** When the last one was, so the gap between drops says whether they cascade. */
private val lastRecoverableRenderFrame = java.util.concurrent.atomic.AtomicLong(0)

private const val NANOS_PER_MILLI = 1_000_000L

/**
 * True for the render errors the app should survive rather than exit on.
 *
 * Compose throws when it measures a scene layer whose root node was disposed after the frame was
 * scheduled - closing a menu while the screen behind it is replaced is enough. The frame is lost
 * either way; the only question is whether the app goes with it.
 *
 * Deliberately narrow: the owner Compose names, on the one exception type. "is already disposed"
 * on its own was too broad - a session, a transport or any other object reporting the same phrase
 * would have been swallowed with it, and an app that hides the faults that matter is worse than
 * one that exits on a frame it could have survived.
 */
internal fun isRecoverableRenderError(throwable: Throwable): Boolean =
    throwable is IllegalArgumentException &&
        throwable.message?.contains(DISPOSED_SCENE_OWNER, ignoreCase = true) == true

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

/**
 * The native probes of this window's own Windows bindings (the touch keyboard pane, the quick query's
 * title read) and of the platform file dialogs and folder opener.
 */
private fun windowNativeProbes(): Map<String, suspend () -> String> =
    if (Platform.Current != Platform.Windows) {
        emptyMap()
    } else {
        mapOf(
            "touch-keyboard-pane" to suspend { "hide answered ${DesktopWindowsInputPane.hide()}" },
            "foreground-window" to suspend { "title ${foregroundWindowTitleOrThrow()?.length ?: 0} chars" },
        ) + DesktopDialogProbes.all()
    }

/** What Compose throws when it measures a scene layer whose root node has gone. */
private const val DISPOSED_SCENE_OWNER = "RootNodeOwner is already disposed"
