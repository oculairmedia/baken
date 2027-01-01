package ca.oculair.baken.ui.settings.engine

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import ca.oculair.baken.data.voice.plugin.androidPlugins

@Composable
internal actual fun rememberEngineCatalog(store: VoiceSetupStore): EngineCatalog? {
    val context = LocalContext.current.applicationContext
    return remember(context, store) {
        androidPlugins(context, store).asEngineCatalog()
    }
}
