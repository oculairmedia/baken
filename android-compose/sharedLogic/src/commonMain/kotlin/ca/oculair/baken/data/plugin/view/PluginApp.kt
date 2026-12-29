package ca.oculair.baken.data.plugin.view

import ca.oculair.baken.data.plugin.InstalledPlugin
import ca.oculair.baken.data.plugin.PluginState
import kotlinx.serialization.Serializable

@Serializable
data class PluginApp(val page: String, val title: String, val icon: String)

data class AppDocument(val id: PluginViewPageRef, val html: String, val csp: String)

suspend fun InstalledPlugin.appDocument(transport: PluginViewTransport): AppDocument? {
    if (state != PluginState.Active) return null
    val app = manifest.app ?: return null
    val page = manifest.pages[app.page] ?: return null
    val ref = PluginViewPageRef(id, version, app.page)
    return AppDocument(ref, transport.readPage(ref).decodeToString(), PluginViewCsp.header(page))
}
