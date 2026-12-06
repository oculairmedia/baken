package com.letta.mobile.desktop

import com.letta.mobile.data.plugin.catalog.UnavailablePluginCatalog
import com.letta.mobile.data.plugin.view.PluginViewsModel
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.ui.shell.ShellPageContent
import com.letta.mobile.ui.shell.pages.plugins.PluginsPageBinding
import com.letta.mobile.ui.shell.pages.plugins.shellPluginsPage
import com.letta.mobile.ui.window.DesktopFileDialogs
import com.letta.mobile.ui.window.desktop.pickDesktopPluginPackage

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
