package ca.oculair.baken.pluginview

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.intl.Locale
import ca.oculair.baken.data.plugin.PluginDisplayMode
import ca.oculair.baken.data.plugin.view.PluginViewSpec
import ca.oculair.baken.data.plugin.view.ViewBridge
import ca.oculair.baken.data.plugin.view.ViewBridgeServices
import ca.oculair.baken.data.plugin.view.ViewElement
import ca.oculair.baken.data.plugin.view.ViewHostContext
import ca.oculair.baken.ui.canvas.plugin.PluginElementChrome
import ca.oculair.baken.ui.canvas.plugin.PluginElementView
import ca.oculair.baken.ui.canvas.plugin.PluginFallbackCard
import ca.oculair.baken.ui.canvas.plugin.PluginLiveCard
import ca.oculair.baken.ui.canvas.plugin.PluginPageChannel
import ca.oculair.baken.ui.canvas.plugin.PluginViewHost
import ca.oculair.baken.ui.canvas.plugin.PluginViewSession
import ca.oculair.baken.ui.canvas.plugin.PluginViewSlot

/** The page one element kind of one installed plugin version is shown live with. */
@Immutable
internal data class LivePage(val plugin: PluginViewPlugin, val kind: String, val pageId: String) {
    val elementType: String get() = plugin.manifest.elementType(kind)
}

/** One live renderer's inputs: the [page] it shows and the board's [environment]. */
@Immutable
internal data class LiveBinding(val page: LivePage, val environment: PluginViewEnvironment)

/**
 * The live renderer of every plugin element kind with a page (letta-mobile-s416w.13): the element
 * drawn by the provided [PluginViewHost] inside the card's frame, or by its fallback card when no
 * host is provided, the host is offline, or the element is not of this exact kind (a registered
 * prefix also matches longer kind names).
 */
@Composable
internal fun LivePluginElement(binding: LiveBinding, view: PluginElementView, chrome: PluginElementChrome) {
    if (view.element.type != binding.page.elementType || !binding.environment.online) {
        PluginFallbackCard(view, chrome)
        return
    }
    PluginViewSlot(view, chrome) { host -> HostedPluginElement(host, binding, view, chrome) }
}

@Composable
private fun HostedPluginElement(host: PluginViewHost, binding: LiveBinding, view: PluginElementView, chrome: PluginElementChrome) {
    val (page, environment) = binding
    val element = ViewElement.of(view.element)
    val context = rememberViewContext(page, environment, element)
    val uriHandler = LocalUriHandler.current
    val spec = remember(page, environment.canvasId, element.id) {
        PluginViewSpec.of(page.plugin.manifest, page.pageId, environment.canvasId, element)
    }
    if (spec == null) {
        PluginFallbackCard(view, chrome)
        return
    }
    val bridgeHost = remember(spec) { CanvasViewBridgeHost(context, uriHandler::openUri) }
    val session = remember(spec, environment) { sessionOf(spec, bridgeHost, environment) }
    SideEffect { bridgeHost.current = context }
    LaunchedEffect(session, element) { session.bridge.elementChanged(element) }
    LaunchedEffect(session, context.theme, context.cssVariables, context.locale) { session.bridge.pushContext() }
    PluginLiveCard(view, chrome) { modifier -> host.View(session, modifier, chrome.fail) }
}

private fun sessionOf(spec: PluginViewSpec, bridgeHost: CanvasViewBridgeHost, environment: PluginViewEnvironment): PluginViewSession {
    val channel = PluginPageChannel()
    val services = ViewBridgeServices(bridgeHost, environment.transport, environment.links, environment.consent)
    val granted = environment.granted[spec.pluginId].orEmpty()
    return PluginViewSession(ViewBridge(spec, channel, services), channel, environment.transport, granted)
}

/** What `host.context` says right now: the board's theme and colours, the element, the plugin's public settings. */
@Composable
private fun rememberViewContext(page: LivePage, environment: PluginViewEnvironment, element: ViewElement): ViewHostContext {
    val colors = MaterialTheme.colorScheme
    val locale = Locale.current.toLanguageTag()
    return remember(colors, locale, element, page, environment.platform) {
        ViewHostContext(
            theme = ViewCssVariables.theme(colors),
            cssVariables = ViewCssVariables.of(colors),
            element = element,
            settingsPublic = page.plugin.publicSettings,
            displayMode = PluginDisplayMode.INLINE,
            locale = locale,
            platform = environment.platform,
        )
    }
}
