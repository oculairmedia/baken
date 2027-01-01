package ca.oculair.baken.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.application.NucleusApplicationScope
import dev.nucleusframework.globalhotkey.GlobalHotKeyManager
import dev.nucleusframework.globalhotkey.HotKeyModifier
import dev.nucleusframework.media.control.MediaControlEvent
import dev.nucleusframework.media.control.MediaControlService
import dev.nucleusframework.media.control.MediaMetadata
import dev.nucleusframework.media.control.MediaPlaybackState
import dev.nucleusframework.media.control.MediaPlaybackStatus
import dev.nucleusframework.taskbarprogress.TaskbarProgress
import dev.nucleusframework.taskbarprogress.tao.NucleusTaskbarProgress
import dev.nucleusframework.tray.Tray
import dev.nucleusframework.application.NucleusWindow
import ca.oculair.baken.data.model.SubagentStatus
import ca.oculair.baken.ui.icons.BakenMark
import ca.oculair.baken.data.model.UiMessage
import java.awt.event.KeyEvent
import kotlinx.coroutines.flow.filter
import ca.oculair.baken.ui.launcher.DesktopLauncherIntegration
import ca.oculair.baken.ui.launcher.nucleusDesktopLauncherIntegration
import ca.oculair.baken.ui.window.DesktopWorkEnergy
import ca.oculair.baken.ui.window.desktop.rememberPresenceTrackedWindow
import ca.oculair.baken.ui.window.desktop.rememberDesktopQuit
import ca.oculair.baken.data.node.core.DesktopPlatformSignals
import androidx.compose.ui.platform.LocalClipboard
import ca.oculair.baken.data.smoke.UnattendedLaunch
import ca.oculair.baken.data.smoke.BindingProbes
import ca.oculair.baken.desktop.probes.DesktopDialogProbes
import ca.oculair.baken.desktop.probes.DesktopNativeProbes
import ca.oculair.baken.desktop.touch.DesktopWindowsInputPane
import kotlinx.coroutines.delay

/**
 * Runs an unattended launch ([UnattendedLaunch]) once the window is up: the desktop's native probes
 * plus this window's own Windows bindings, then the page walk through [openLink], the quick query held
 * open for one dwell, and [exit]. A launch that asks for none of it does nothing.
 */
@Composable
internal fun DesktopUnattendedLaunchEffect(quickQuery: DesktopQuickQueryCoordinator, exit: () -> Unit, openLink: (String) -> Unit) {
    if (remember { System.getProperty("letta.desktop.popupSmoke") == "1" }) PopupSmokeMenu()
    val clipboard = LocalClipboard.current
    LaunchedEffect(Unit) {
        val windowProbes: Map<String, suspend () -> String> = if (Platform.Current != Platform.Windows) emptyMap() else mapOf(
            "touch-keyboard-pane" to suspend { "hide answered ${DesktopWindowsInputPane.hide()}" },
            "foreground-window" to suspend { "title ${foregroundWindowTitleOrThrow()?.length ?: 0} chars" },
        )
        val probes = listOf(DesktopNativeProbes(clipboard), BindingProbes, DesktopDialogProbes)
        UnattendedLaunch.run(probes, windowProbes, openLink, exit = exit, afterWalk = { dwell ->
            quickQuery.open()
            delay(dwell)
            quickQuery.close()
        })
    }
}

/**
 * Owns the Nucleus controller for the composition, closing the superseded
 * instance so its native toast listener is unregistered rather than left
 * duplicating deliveries.
 */
@Composable
internal fun rememberDesktopNucleusController(scope: CoroutineScope): DesktopNucleusController {
    val controller = remember(scope) { DesktopNucleusController(scope) }
    DisposableEffect(controller) {
        onDispose { controller.close() }
    }
    return controller
}

/**
 * The main window as everything that shows or hides it sees it: [nucleusWindow] tracked for the
 * core's foreground ([rememberPresenceTrackedWindow]; [visible] is its `visible` parameter) and
 * driven by [activationHandler], so the tray's hide and restore change what [platform] reports. The
 * shell gets the returned window, never [nucleusWindow].
 */
@Composable
internal fun rememberDesktopMainWindow(
    nucleusWindow: NucleusWindow,
    visible: Boolean,
    platform: DesktopPlatformSignals,
    activationHandler: DesktopWindowActivationHandler,
): NucleusWindow {
    val window = rememberPresenceTrackedWindow(nucleusWindow, visible, platform)
    LaunchedEffect(window) {
        activationHandler.attach(window)
        activationHandler.completeHides(window)
    }
    return window
}

@Immutable
internal data class DesktopNucleusEffectBindings(
    val applicationScope: NucleusApplicationScope,
    val window: NucleusWindow,
    val controller: DesktopNucleusController,
    /** Latest assistant reply preview for a conversation, for the toast body. */
    val replyPreviewFor: (String) -> String?,
    /** Bring the given conversation on screen (toast body click / Reply button). */
    val onOpenConversation: (String) -> Unit,
    /** Send inline-typed toast text into the conversation without activating. */
    val onReplyToConversation: (String, String) -> Unit,
    /** letta-mobile-bzvro.27: approval notifications and per-agent mutes. */
    val attention: DesktopAttentionBindings,
)

@Immutable
internal data class DesktopNucleusEffectState(
    val isAgentWorking: Boolean,
    val agentName: String,
    val errorMessage: String?,
    /** Conversation the in-flight agent work belongs to, when known. */
    val workingConversationId: String?,
    /** Determinate work progress (0..1) when subagent steps are countable. */
    val workProgress: Double? = null,
)

/**
 * Deterministic taskbar progress from subagent steps: once at least one
 * subagent of the active batch has finished, expose completed/total; while
 * everything is still running (or there are no subagents) return null so the
 * taskbar shows the indeterminate pulse instead. Statuses are the wire
 * strings from [SubagentStatus].
 */
internal fun subagentWorkProgress(statuses: List<String>): Double? {
    if (statuses.isEmpty()) return null
    val done = statuses.count { it != SubagentStatus.RUNNING }
    if (done == 0) return null
    return done.toDouble() / statuses.size
}

@Immutable
internal data class DesktopNucleusEffectActions(
    val onOpenCommandPalette: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onQuickQuery: () -> Unit,
    val onNewConversation: () -> Unit,
    val prepareQuit: suspend () -> Boolean = { true },
)

internal data class DesktopNucleusRuntimeState(
    val thinkingConversationId: String?,
    val isStreamingReply: Boolean,
    val selectedConversationId: String?,
    val agentName: String,
    val errorMessage: String?,
    val workProgress: Double? = null,
)

internal fun desktopNucleusEffectState(
    runtime: DesktopNucleusRuntimeState,
): DesktopNucleusEffectState = DesktopNucleusEffectState(
    isAgentWorking = runtime.thinkingConversationId != null || runtime.isStreamingReply,
    agentName = runtime.agentName,
    errorMessage = runtime.errorMessage,
    // A streaming reply without a thinking marker belongs to the selected
    // conversation (streaming presence is selected-conversation scoped).
    workingConversationId = runtime.thinkingConversationId
        ?: runtime.selectedConversationId.takeIf { runtime.isStreamingReply },
    workProgress = runtime.workProgress,
)

private data class AgentCompletionBindings(
    val window: NucleusWindow,
    val controller: DesktopNucleusController,
    val onActivate: () -> Unit,
    val replyPreviewFor: (String) -> String?,
    val onOpenConversation: (String) -> Unit,
    val onReplyToConversation: (String, String) -> Unit,
    /** Mute and dedup for the finished toast of a conversation (shared attention gate). */
    val allowsTurnDone: (String?) -> Boolean,
)

private data class AgentFailureBindings(
    val window: NucleusWindow,
    val controller: DesktopNucleusController,
    val onActivate: () -> Unit,
)

private data class DesktopTrayActions(
    val onShow: () -> Unit,
    val onQuickQuery: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onCheckForUpdates: () -> Unit,
    val onQuit: () -> Unit,
)

internal fun destinationNucleusActions(
    controller: DesktopNucleusController,
    window: NucleusWindow,
): DestinationNucleusActions = DestinationNucleusActions(
    onCheckForUpdates = controller::checkForUpdates,
    onDownloadUpdate = controller::downloadUpdate,
    onInstallUpdate = controller::installUpdateAndRestart,
    onRefreshSystemInfo = controller::refreshSystemInfo,
    login = ca.oculair.baken.data.desktop.lifecycle.DesktopLoginActions(
        controller::setAutoLaunch, controller::setStartHiddenAtLogin, controller::openAutoLaunchSettings,
    ),
    onTestNotification = {
        controller.sendTestNotification { activateDesktopWindow(window) }
    },
)

@Composable
internal fun DesktopNucleusEffects(
    bindings: DesktopNucleusEffectBindings,
    state: DesktopNucleusEffectState,
    actions: DesktopNucleusEffectActions,
) {
    val window = bindings.window
    val activate = remember(window) { { activateDesktopWindow(window) } }
    val attention = rememberDesktopAttention(bindings.attention, window)
    val launcher = remember(window, bindings.controller) {
        nucleusDesktopLauncherIntegration(DESKTOP_APP_NAME, LETTA_WINDOWS_AUMID) { window.unsafe.taoWindow?.nativeHandle ?: 0L }
    }

    // Notifications surviving a restart still activate the window.
    DisposableEffect(bindings.controller, window) {
        bindings.controller.notifications.onActivationFallback = activate
        onDispose { bindings.controller.notifications.onActivationFallback = null }
    }

    val trayActions = DesktopTrayActions(
        onShow = activate,
        onQuickQuery = actions.onQuickQuery,
        onOpenSettings = { activate(); actions.onOpenSettings() },
        onCheckForUpdates = bindings.controller::checkForUpdates,
        onQuit = rememberDesktopQuit(actions.prepareQuit, exit = bindings.applicationScope::exitApplication) { message ->
            bindings.controller.notifyFailure(message, activate)
            activate()
        },
    )
    DesktopTray(isAgentWorking = state.isAgentWorking, actions = trayActions)
    ca.oculair.baken.ui.window.BindDesktopApplicationMenu(ca.oculair.baken.ui.window.DesktopApplicationMenuActions(
        trayActions.onOpenSettings, trayActions.onCheckForUpdates, { activate(); actions.onNewConversation() },
        actions.onQuickQuery, trayActions.onQuit,
    ))

    DesktopIntegrationLifecycleEffect(bindings, state.agentName, actions, launcher)
    AgentWorkEffect(window, state)
    ApprovalAttentionEffect(attention, bindings.controller.notifications, launcher) { conversationId ->
        activate()
        bindings.onOpenConversation(conversationId)
    }
    AgentCompletionEffect(
        bindings = AgentCompletionBindings(
            window = window,
            controller = bindings.controller,
            onActivate = activate,
            replyPreviewFor = bindings.replyPreviewFor,
            onOpenConversation = bindings.onOpenConversation,
            onReplyToConversation = bindings.onReplyToConversation,
            allowsTurnDone = attention::allowsTurnDone,
        ),
        state = state,
        launcher = launcher,
    )
    AgentFailureEffect(
        bindings = AgentFailureBindings(window, bindings.controller, activate),
        state = state,
    )
}

@Composable
private fun DesktopIntegrationLifecycleEffect(
    bindings: DesktopNucleusEffectBindings,
    agentName: String,
    actions: DesktopNucleusEffectActions,
    launcher: DesktopLauncherIntegration,
) {
    val window = bindings.window
    val latestQuery = rememberUpdatedState(actions.onQuickQuery)
    val scope = rememberCoroutineScope()
    DisposableEffect(window, launcher) {
        val hotKey = quickQueryHandle(GlobalHotKeyManager.initialize()) {
            registerQuickSwitcher { latestQuery.value() }
        }
        val registration = scope.launch {
            val available = quickQueryAvailable(hotKey) { withContext(Dispatchers.IO) { GlobalHotKeyManager.commitRegistrations() } }
            bindings.controller.reportQuickQueryShortcut(available)
        }
        val activate = { activateDesktopWindow(window) }
        launcher.start(onShow = activate, onOpenSettings = actions.onOpenSettings)
        configureMediaControls(agentName = agentName, onActivate = activate)

        onDispose {
            registration.cancel()
            launcher.close()
            disposeDesktopIntegrations(window, hotKey)
        }
    }
    // Focus clears the taskbar attention and the badge a background toast set.
    LaunchedEffect(window, launcher) {
        window.focusFlow.filter { it }.collect {
            NucleusTaskbarProgress.stopAttention(window)
            launcher.clearAttention()
        }
    }
    // Explorer's Jump List registration can block first paint when run on the UI thread.
    LaunchedEffect(launcher) { withContext(Dispatchers.IO) { launcher.installJumpList() } }
}

@Composable
private fun AgentWorkEffect(window: NucleusWindow, state: DesktopNucleusEffectState) {
    DesktopWorkEnergy(state.isAgentWorking)
    LaunchedEffect(state.isAgentWorking, state.agentName, state.workProgress) {
        if (state.isAgentWorking) {
            // Countable subagent steps → precise taskbar progress; otherwise
            // the indeterminate pulse.
            val progress = state.workProgress
            if (progress != null) {
                NucleusTaskbarProgress.showProgress(window, progress)
            } else {
                NucleusTaskbarProgress.showIndeterminate(window)
            }
            MediaControlService.setMetadata(
                MediaMetadata(title = "${state.agentName} is working", artist = DESKTOP_APP_NAME),
            )
            MediaControlService.setPlaybackState(MediaPlaybackState(MediaPlaybackStatus.PLAYING))
        } else {
            NucleusTaskbarProgress.hideProgress(window)
            MediaControlService.setMetadata(
                MediaMetadata(title = state.agentName, artist = DESKTOP_APP_NAME),
            )
            MediaControlService.setPlaybackState(MediaPlaybackState(MediaPlaybackStatus.PAUSED))
        }
    }
}

@Composable
private fun AgentCompletionEffect(
    bindings: AgentCompletionBindings,
    state: DesktopNucleusEffectState,
    launcher: DesktopLauncherIntegration,
) {
    var wasWorking by remember { mutableStateOf(false) }
    // The working conversation clears from state before the completion
    // transition is observed, so remember the last one seen while working.
    var lastWorkingConversationId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.isAgentWorking, state.workingConversationId) {
        state.workingConversationId?.let { lastWorkingConversationId = it }
        val conversationId = lastWorkingConversationId
        if (shouldNotifyCompletion(wasWorking, state, bindings.window) && bindings.allowsTurnDone(conversationId)) {
            bindings.controller.notifyAgentFinished(
                agentName = state.agentName,
                replyPreview = conversationId?.let(bindings.replyPreviewFor),
                onReply = { typedText ->
                    if (typedText != null && conversationId != null) {
                        // Inline toast reply: send in the background without
                        // stealing focus, like Google Messages.
                        bindings.onReplyToConversation(conversationId, typedText)
                    } else {
                        bindings.onActivate()
                        conversationId?.let(bindings.onOpenConversation)
                    }
                },
            )
            NucleusTaskbarProgress.requestAttention(bindings.window)
            launcher.showAttention()
        }
        wasWorking = state.isAgentWorking
    }
}

/**
 * Body text for the completion toast: the last substantive assistant reply,
 * whitespace-collapsed and truncated to toast size.
 */
internal fun notificationReplyPreview(messages: List<UiMessage>?): String? =
    messages
        ?.lastOrNull { it.role == "assistant" && !it.isReasoning && !it.isError && !it.isPending && it.content.isNotBlank() }
        ?.content
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.let { if (it.length > NOTIFICATION_PREVIEW_MAX_CHARS) it.take(NOTIFICATION_PREVIEW_MAX_CHARS - 1) + "…" else it }

private const val NOTIFICATION_PREVIEW_MAX_CHARS = 180

private fun shouldNotifyCompletion(wasWorking: Boolean, state: DesktopNucleusEffectState, window: NucleusWindow): Boolean {
    if (!wasWorking) return false
    if (state.isAgentWorking) return false
    return !window.isFocused
}

@Composable
private fun AgentFailureEffect(
    bindings: AgentFailureBindings,
    state: DesktopNucleusEffectState,
) {
    var previousError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.errorMessage) {
        when (failureProgressAction(state, previousError, bindings.window)) {
            FailureProgressAction.Notify -> {
                bindings.controller.notifyFailure(state.errorMessage.orEmpty(), bindings.onActivate)
                NucleusTaskbarProgress.showError(bindings.window)
                NucleusTaskbarProgress.requestAttention(bindings.window, TaskbarProgress.AttentionType.CRITICAL)
            }
            FailureProgressAction.ClearProgress -> NucleusTaskbarProgress.hideProgress(bindings.window)
            FailureProgressAction.None -> Unit
        }
        previousError = state.errorMessage
    }
}

private enum class FailureProgressAction { Notify, ClearProgress, None }

/**
 * Notify on a fresh background error; clear the red error progress once the
 * error state resolves (the focus listener only clears attention/badge, and
 * active agent work owns its own progress indicator).
 */
private fun failureProgressAction(
    state: DesktopNucleusEffectState,
    previousError: String?,
    window: NucleusWindow,
): FailureProgressAction {
    val current = state.errorMessage
    if (current != null) {
        if (current == previousError) return FailureProgressAction.None
        return if (window.isFocused) FailureProgressAction.None else FailureProgressAction.Notify
    }
    if (previousError == null) return FailureProgressAction.None
    return if (state.isAgentWorking) FailureProgressAction.None else FailureProgressAction.ClearProgress
}

private fun registerQuickSwitcher(onQuickQuery: () -> Unit): Long =
    GlobalHotKeyManager.register(
        keyCode = KeyEvent.VK_SPACE,
        modifiers = HotKeyModifier.CONTROL + HotKeyModifier.SHIFT,
        description = "Open ${ca.oculair.baken.data.model.DisplayNames.PRODUCT} quick query",
    ) { _, _ ->
        // Deliberately does NOT activate the main window: the quick-query bar
        // floats over the user's current context (which it also captures —
        // the foreground app must still be frontmost at this point).
        onQuickQuery()
    }

/** A refused binding must never be unregistered. Zero is a valid handle. */
internal fun quickQueryHandle(initialized: Boolean, register: () -> Long): Long? =
    if (initialized) register().takeIf { it >= 0 } else null

private fun disposeDesktopIntegrations(window: NucleusWindow, hotKey: Long?) {
    hotKey?.let(GlobalHotKeyManager::unregister)
    GlobalHotKeyManager.shutdown()
    MediaControlService.detach()
    NucleusTaskbarProgress.stopAttention(window)
    NucleusTaskbarProgress.hideProgress(window)
}

@Composable
private fun DesktopTray(
    isAgentWorking: Boolean,
    actions: DesktopTrayActions,
) {
    Tray(
        // The Baken mark in one ink: the tray tints it to the system's light or dark taskbar.
        icon = BakenMark.mono,
        tooltip = if (isAgentWorking) "$DESKTOP_APP_NAME — agent working" else DESKTOP_APP_NAME,
        primaryAction = actions.onShow,
    ) {
        Item(label = "Show $DESKTOP_APP_NAME", onClick = actions.onShow)
        Item(label = "Quick Query", onClick = actions.onQuickQuery)
        Item(label = "Settings", onClick = actions.onOpenSettings)
        Item(label = "Check for updates", onClick = actions.onCheckForUpdates)
        Divider()
        Item(label = "Quit", onClick = actions.onQuit)
    }
}

private fun configureMediaControls(agentName: String, onActivate: () -> Unit) {
    if (!MediaControlService.isAvailable()) return
    MediaControlService.configure(displayName = DESKTOP_APP_NAME)
    MediaControlService.setMetadata(MediaMetadata(title = agentName, artist = DESKTOP_APP_NAME))
    MediaControlService.attach { event ->
        when (event) {
            MediaControlEvent.Play,
            MediaControlEvent.Toggle,
            MediaControlEvent.Raise,
            -> onActivate()
            else -> Unit
        }
    }
}

/** The Linux native smoke checks the composited output, not merely that composition succeeded. */
@Composable
private fun PopupSmokeMenu() {
    DropdownMenu(expanded = true, onDismissRequest = {}) {
        Box(Modifier.size(64.dp).background(Color.Magenta))
    }
}
