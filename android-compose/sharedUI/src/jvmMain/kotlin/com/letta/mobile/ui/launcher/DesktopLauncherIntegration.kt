package com.letta.mobile.ui.launcher

import dev.nucleusframework.core.runtime.ExecutableRuntime
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.core.runtime.tools.LinuxDesktopFileDetector
import dev.nucleusframework.launcher.linux.DbusmenuItem
import dev.nucleusframework.launcher.linux.LauncherProperties
import dev.nucleusframework.launcher.linux.LinuxLauncherEntry
import dev.nucleusframework.launcher.linux.LinuxQuicklist
import dev.nucleusframework.launcher.macos.DockMenuItem
import dev.nucleusframework.launcher.macos.MacOsDockMenu
import dev.nucleusframework.launcher.windows.JumpListItem
import dev.nucleusframework.launcher.windows.StockIcon
import dev.nucleusframework.launcher.windows.TaskbarIconSource
import dev.nucleusframework.launcher.windows.WindowsBadgeManager
import dev.nucleusframework.launcher.windows.WindowsJumpListManager
import dev.nucleusframework.launcher.windows.WindowsOverlayIcon

/** Owns the launcher actions and attention marker for a desktop window. */
interface DesktopLauncherIntegration : AutoCloseable {
    /** Installs launcher lifecycle hooks and menu callbacks. */
    fun start(onShow: () -> Unit, onOpenSettings: () -> Unit)

    /** Creates the Windows Jump List off the UI thread. Other platforms already install their menu in [start]. */
    fun installJumpList()

    /** Marks a background window that needs the user's attention. */
    fun showAttention()

    /** Clears this window's attention marker on focus. */
    fun clearAttention()
}

/** Binds native launcher actions, using the live native window handle supplied by [windowHandle]. */
fun nucleusDesktopLauncherIntegration(
    appName: String,
    windowsAppId: String,
    windowHandle: () -> Long,
): DesktopLauncherIntegration = NucleusDesktopLauncherIntegration(appName, windowsAppId, windowHandle)

private class NucleusDesktopLauncherIntegration(
    private val appName: String,
    windowsAppId: String,
    windowHandle: () -> Long,
) : DesktopLauncherIntegration {
    private val platform = Platform.Current
    private val windows = if (platform == Platform.Windows) {
        WindowsLauncherAttention(ExecutableRuntime.isAppX(), windowsAppId, windowHandle, NucleusWindowsBadges)
    } else {
        null
    }
    private var linux: LinuxLauncherSession? = null

    override fun start(onShow: () -> Unit, onOpenSettings: () -> Unit) {
        val showSettings = {
            onShow()
            onOpenSettings()
        }
        when (platform) {
            Platform.Windows -> windows?.start()
            Platform.MacOS -> {
                MacOsDockMenu.listener = { item ->
                    if (item == SHOW) onShow()
                    if (item == SETTINGS) showSettings()
                }
                MacOsDockMenu.setDockMenu(listOf(DockMenuItem(SHOW, "Show $appName"), DockMenuItem(SETTINGS, "Settings")))
            }
            Platform.Linux -> startLinux(onShow, showSettings)
            else -> Unit
        }
    }

    private fun startLinux(onShow: () -> Unit, onOpenSettings: () -> Unit) {
        if (!LinuxLauncherEntry.isAvailable) return
        val file = LinuxDesktopFileDetector.desktopFilename ?: return
        val backend = NucleusLinuxLauncher(LinuxLauncherEntry.appUri(file), appName, onShow, onOpenSettings)
        linux = LinuxLauncherSession(backend).also { it.start() }
    }

    override fun installJumpList() {
        if (platform != Platform.Windows) return
        WindowsJumpListManager.setJumpList(
            tasks = listOf(
                JumpListItem("Open conversations", "meridian://conversations", "Show $appName conversations"),
                JumpListItem("Open settings", "meridian://settings", "Show $appName settings"),
            ),
        )
    }

    override fun showAttention() {
        windows?.show()
        linux?.setAttention(true)
    }

    override fun clearAttention() {
        windows?.clear()
        linux?.setAttention(false)
    }

    override fun close() {
        windows?.close()
        linux?.close()
        linux = null
        if (platform == Platform.MacOS) {
            MacOsDockMenu.clearDockMenu()
            MacOsDockMenu.listener = null
        }
    }
}

internal interface WindowsBadges {
    fun startPackaged(appId: String): Boolean
    fun showPackaged()
    fun clearPackaged()
    fun closePackaged()
    fun showOverlay(handle: Long): Boolean
    fun clearOverlay(handle: Long): Boolean
}

internal class WindowsLauncherAttention(
    private val packaged: Boolean,
    private val appId: String,
    private val windowHandle: () -> Long,
    private val badges: WindowsBadges,
) : AutoCloseable {
    private var packagedStarted = false
    private var overlayHandle = 0L

    fun start() {
        if (packaged) packagedStarted = badges.startPackaged(appId)
    }

    fun show() {
        if (packaged) {
            if (packagedStarted) badges.showPackaged()
            return
        }
        val handle = windowHandle()
        if (handle == 0L) return
        if (overlayHandle != 0L && overlayHandle != handle) clear()
        if (badges.showOverlay(handle)) overlayHandle = handle
    }

    fun clear() {
        if (packagedStarted) badges.clearPackaged()
        if (overlayHandle != 0L && badges.clearOverlay(overlayHandle)) overlayHandle = 0L
    }

    override fun close() {
        clear()
        if (packagedStarted) badges.closePackaged()
        packagedStarted = false
        overlayHandle = 0L
    }
}

private object NucleusWindowsBadges : WindowsBadges {
    override fun startPackaged(appId: String): Boolean = WindowsBadgeManager.initialize(appId)
    override fun showPackaged() { WindowsBadgeManager.setCount(1) }
    override fun clearPackaged() { WindowsBadgeManager.clear() }
    override fun closePackaged() = WindowsBadgeManager.uninitialize()

    override fun showOverlay(handle: Long): Boolean =
        WindowsOverlayIcon.isAvailable && WindowsOverlayIcon.setIcon(handle, TaskbarIconSource.FromStock(StockIcon.INFO), "Needs attention")

    override fun clearOverlay(handle: Long): Boolean = WindowsOverlayIcon.clearIcon(handle)
}

internal interface LinuxLauncherBackend {
    fun register(): Boolean
    fun installMenu(): Boolean
    fun publishMenu(visible: Boolean): Boolean
    fun setCount(visible: Boolean)
    fun disposeMenu()
    fun unregister()
}

internal class LinuxLauncherSession(private val backend: LinuxLauncherBackend) : AutoCloseable {
    private var registered = false
    private var menuInstalled = false
    private var menuPublished = false

    fun start() {
        registered = backend.register()
        if (!registered) return
        menuInstalled = backend.installMenu()
        if (!menuInstalled) return
        menuPublished = backend.publishMenu(visible = true)
        if (!menuPublished) {
            backend.disposeMenu()
            menuInstalled = false
        }
    }

    fun setAttention(visible: Boolean) {
        if (registered) backend.setCount(visible)
    }

    override fun close() {
        if (!registered) return
        backend.setCount(visible = false)
        if (menuPublished) backend.publishMenu(visible = false)
        if (menuInstalled) backend.disposeMenu()
        backend.unregister()
        registered = false
        menuInstalled = false
        menuPublished = false
    }
}

private class NucleusLinuxLauncher(
    private val appUri: String,
    private val appName: String,
    private val onShow: () -> Unit,
    private val onOpenSettings: () -> Unit,
) : LinuxLauncherBackend {
    private val quicklist = LinuxQuicklist("/ca/oculair/meridian/Menu")

    override fun register(): Boolean = LinuxLauncherEntry.registerQueryHandler(appUri)

    override fun installMenu(): Boolean {
        val installed = quicklist.setMenu(listOf(DbusmenuItem(SHOW, "Show $appName"), DbusmenuItem(SETTINGS, "Settings")))
        if (installed) {
            quicklist.listener = LinuxQuicklist.Listener { item ->
                if (item == SHOW) onShow()
                if (item == SETTINGS) onOpenSettings()
            }
        }
        return installed
    }

    override fun publishMenu(visible: Boolean): Boolean =
        LinuxLauncherEntry.update(appUri, LauncherProperties(quicklist = if (visible) quicklist.objectPath else ""))

    override fun setCount(visible: Boolean) {
        if (visible) LinuxLauncherEntry.setCount(appUri, 1) else LinuxLauncherEntry.clearCount(appUri)
    }

    override fun disposeMenu() {
        quicklist.listener = null
        quicklist.dispose()
    }

    override fun unregister() = LinuxLauncherEntry.unregister()
}

private const val SHOW = 1
private const val SETTINGS = 2
