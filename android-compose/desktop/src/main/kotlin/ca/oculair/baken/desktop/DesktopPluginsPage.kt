package ca.oculair.baken.desktop

import ca.oculair.baken.data.plugin.catalog.UnavailablePluginCatalog
import ca.oculair.baken.data.plugin.view.PluginViewsModel
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.ui.shell.ShellPageContent
import ca.oculair.baken.ui.shell.pages.plugins.PluginsPageBinding
import ca.oculair.baken.ui.shell.pages.plugins.shellPluginsPage
import ca.oculair.baken.ui.window.DesktopFileDialogs
import ca.oculair.baken.ui.window.desktop.pickDesktopPluginPackage

/**
 * letta-mobile-cdgpr.9/.8: the desktop's binding of the shared Plugins page: the platform file
 * dialog for a package, and the window's [PluginViewsModel]. The model supplies the admin_rpc
 * catalog while the host runs plugins, and the persisted live-views switch. Without a model, the
 * page lists nothing and refuses every call. No UI here.
 */
internal fun desktopPluginsPage(
    pluginViews: PluginViewsModel?,
    dialogs: DesktopFileDialogs,
): ShellPageContent<ShellDestination.Plugins> =
    if (pluginViews != null) {
        shellPluginsPage(pluginViews, dialogs::pickDesktopPluginPackage)
    } else {
        shellPluginsPage(PluginsPageBinding(UnavailablePluginCatalog(), dialogs::pickDesktopPluginPackage))
    }
