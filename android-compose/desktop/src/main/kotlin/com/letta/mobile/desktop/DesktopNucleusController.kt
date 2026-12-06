package com.letta.mobile.desktop

import com.letta.mobile.ui.notify.DesktopNotifications
import com.letta.mobile.ui.notify.nucleusDesktopNotifications
import com.letta.mobile.data.desktop.lifecycle.NativeDesktopLifecycle
import com.letta.mobile.desktop.data.DesktopPreferences
import dev.nucleusframework.autolaunch.AutoLaunch
import com.letta.mobile.data.desktop.lifecycle.DesktopLoginStatus
import com.letta.mobile.data.desktop.lifecycle.LoginWindowPreference
import com.letta.mobile.data.update.DesktopUpdatePhase
import com.letta.mobile.data.update.DesktopUpdater
import dev.nucleusframework.systeminfo.SystemInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

internal data class DesktopSystemSnapshot(
    val available: Boolean = false,
    val cpuUsagePercent: Float? = null,
    val physicalCores: Int? = null,
    val memoryUsedBytes: Long? = null,
    val memoryTotalBytes: Long? = null,
    val gpuName: String? = null,
    val gpuUsagePercent: Float? = null,
    val gpuTemperatureCelsius: Float? = null,
    val cpuTemperatureCelsius: Float? = null,
    val receivedBytes: Long = 0,
    val transmittedBytes: Long = 0,
    val connected: Boolean? = null,
)

internal data class DesktopNucleusState(
    val updatePhase: DesktopUpdatePhase = DesktopUpdatePhase.Idle,
    val updateVersion: String? = null,
    val updateProgressPercent: Int = 0,
    val updateMessage: String? = null,
    val autoLaunchState: DesktopLoginStatus = DesktopLoginStatus.unavailable,
    val startHiddenAtLogin: Boolean = false,
    val notificationsAvailable: Boolean = false,
    val notificationMessage: String? = null,
    val system: DesktopSystemSnapshot = DesktopSystemSnapshot(),
    val justUpdatedMessage: String? = null,
)

/**
 * Owns Nucleus runtime state outside composition. The UI renders [state] and
 * forwards actions; native calls and update/network work stay in this class.
 */
internal class DesktopNucleusController(
    private val scope: CoroutineScope,
    val notifications: DesktopNotifications = nucleusDesktopNotifications(scope, DESKTOP_APP_NAME, LETTA_WINDOWS_AUMID),
) {
    private val updater = DesktopUpdater.create(scope)
    private val mutableState = MutableStateFlow(DesktopNucleusState())
    val state: StateFlow<DesktopNucleusState> = mutableState.asStateFlow()

    private val notificationStartup = scope.launch(Dispatchers.IO) {
        val available = withTimeoutOrNull(30.seconds) { notifications.initialize() } == true
        mutableState.update {
            it.copy(
                notificationsAvailable = available,
                notificationMessage = if (available) null else "Desktop notifications are unavailable.",
            )
        }
    }

    init {
        scope.launch {
            updater.state.collect { update ->
                mutableState.update {
                    it.copy(
                        updatePhase = update.phase,
                        updateVersion = update.version,
                        updateProgressPercent = update.progressPercent,
                        updateMessage = update.message,
                    )
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            NativeDesktopLifecycle.connectivity().collect { connected ->
                mutableState.update { it.copy(system = it.system.copy(connected = connected)) }
            }
        }
        scope.launch(Dispatchers.IO) {
            AutoLaunch.preload()
            val updateMessage = updater.consumeUpdateMessage()
            mutableState.update {
                it.copy(
                    autoLaunchState = DesktopLoginStatus.current(),
                    justUpdatedMessage = updateMessage,
                    startHiddenAtLogin = LoginWindowPreference(DesktopPreferences.store).startHidden,
                )
            }
            refreshSystemInfo()
        }
    }

    fun checkForUpdates() = updater.checkForUpdates()

    fun downloadUpdate() = updater.downloadUpdate()

    fun installUpdateAndRestart() = updater.installUpdateAndRestart()

    fun setAutoLaunch(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            if (enabled) AutoLaunch.enable() else AutoLaunch.disable()
            mutableState.update { it.copy(autoLaunchState = DesktopLoginStatus.current()) }
        }
    }

    fun setStartHiddenAtLogin(enabled: Boolean) {
        LoginWindowPreference(DesktopPreferences.store).startHidden = enabled
        mutableState.update { it.copy(startHiddenAtLogin = enabled) }
    }

    fun openAutoLaunchSettings() {
        AutoLaunch.openSystemSettings()
    }

    fun refreshSystemInfo() {
        scope.launch(Dispatchers.IO) {
            val cpu = SystemInfo.cpuInfo()
            val memory = SystemInfo.memoryInfo()
            val gpu = SystemInfo.gpus().firstOrNull()
            val components = SystemInfo.components()
            val cpuTemperature = components
                .filter { it.label.contains("cpu", ignoreCase = true) }
                .mapNotNull { it.temperature }
                .takeIf { it.isNotEmpty() }
                ?.average()
                ?.toFloat()
            val networks = SystemInfo.networks()
            mutableState.update {
                it.copy(
                    system = DesktopSystemSnapshot(
                        available = SystemInfo.isAvailable(),
                        cpuUsagePercent = cpu?.globalCpuUsage,
                        physicalCores = cpu?.physicalCoreCount,
                        memoryUsedBytes = memory?.usedMemory,
                        memoryTotalBytes = memory?.totalMemory,
                        gpuName = gpu?.name,
                        gpuUsagePercent = gpu?.gpuUsage,
                        gpuTemperatureCelsius = gpu?.temperature,
                        cpuTemperatureCelsius = cpuTemperature,
                        receivedBytes = networks.sumOf { network -> network.receivedBytes },
                        transmittedBytes = networks.sumOf { network -> network.transmittedBytes },
                        connected = it.system.connected,
                    ),
                )
            }
        }
    }

    // Native notification sends go through OS IPC; keep them off the
    // Compose/Swing main thread like the other native calls in this class.
    fun sendTestNotification(onActivated: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            mutableState.update { it.copy(notificationMessage = null) }
            val message = notifications.sendTest(onActivated) {
                mutableState.update { it.copy(notificationMessage = "The system rejected the test notification.") }
            }
            mutableState.update { it.copy(notificationMessage = it.notificationMessage ?: message) }
        }
    }

    fun notifyAgentFinished(agentName: String, replyPreview: String?, onReply: (String?) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val message = replyPreview?.takeIf { it.isNotBlank() } ?: "Your agent finished responding."
            notifications.sendCompletion(agentName, message, onReply)
        }
    }

    fun notifyFailure(message: String, onActivated: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            notifications.sendNotice("$DESKTOP_APP_NAME needs attention", message, onActivated)
        }
    }

    fun close() {
        notificationStartup.cancel()
        notifications.close()
    }
}
