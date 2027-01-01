package ca.oculair.baken.ui.settings.engine

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.voice.session.VoiceSetupStore

import ca.oculair.baken.data.voice.plugin.desktopPlugins
import androidx.compose.runtime.remember

@Composable
internal actual fun rememberEngineCatalog(store: VoiceSetupStore): EngineCatalog? =
    remember(store) { desktopPlugins(store).asEngineCatalog() }
