package ca.oculair.baken.web.clientstore

import ca.oculair.baken.data.clientstore.hostAppearanceOver
import ca.oculair.baken.data.session.graph.HostSessionGraphProvider
import ca.oculair.baken.data.settings.AppearanceSettings
import ca.oculair.baken.data.settings.hostAppearanceSettings
import ca.oculair.baken.data.shellstate.HostAppearance
import ca.oculair.baken.data.storage.SecureSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The browser's appearance: the person's choice on the host, the same shared client Android and the desktop run, over the
 * live session's channel (rebound with every session) and mirrored in the browser's [store] so a reload while the host is
 * out of reach still draws the last choice. It follows the host on [scope], and [settings] are the rows Settings draws.
 */
internal class WebHostAppearance(
    sessions: HostSessionGraphProvider,
    store: SecureSettingsStore,
    scope: CoroutineScope,
) : HostAppearance by hostAppearanceOver(sessions, store) {
    init {
        scope.launch { run() }
    }

    /** Theme and colour preset; the browser has no wallpaper colours, so no dynamic colour row. */
    val settings: AppearanceSettings = hostAppearanceSettings(this, scope)
}
