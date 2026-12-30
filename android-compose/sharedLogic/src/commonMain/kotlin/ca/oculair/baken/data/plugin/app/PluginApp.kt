package ca.oculair.baken.data.plugin.app

import ca.oculair.baken.data.plugin.InstalledPlugin
import ca.oculair.baken.data.plugin.PluginState
import ca.oculair.baken.data.plugin.view.PluginViewCsp
import ca.oculair.baken.data.plugin.view.PluginViewPageRef
import ca.oculair.baken.data.plugin.view.PluginViewTransport
import ca.oculair.baken.data.plugin.view.PluginViewUnavailableException
import kotlinx.serialization.Serializable

@Serializable
data class PluginApp(val page: String, val title: String, val icon: String)

internal data class AppDocument(val id: PluginViewPageRef, val html: String, val csp: String)

internal suspend fun InstalledPlugin.appDocument(transport: PluginViewTransport): AppDocument? {
    if (state != PluginState.Active) return null
    val app = manifest.app ?: return null
    val page = manifest.pages[app.page] ?: return null
    val ref = PluginViewPageRef(id, version, app.page)
    return try {
        AppDocument(ref, transport.readPage(ref).decodeToString(), PluginViewCsp.header(page))
    } catch (_: PluginViewUnavailableException) {
        null
    }
}
