package ca.oculair.baken.ui.settings

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import ca.oculair.baken.data.voice.plugin.AndroidSpeechPlugins

@Composable
internal actual fun rememberEngineCatalog(store: VoiceSetupStore): EngineCatalog? {
    val context = LocalContext.current.applicationContext
    return remember(context, store) {
        val plugins = AndroidSpeechPlugins(context.noBackupFilesDir.resolve("speech"), store) {}
        object : EngineCatalog {
            override fun entries() = buildList {
                plugins.catalog { id, languages, license, size, installed ->
                    add(EngineEntry(id, languages, license, size, installed))
                }
            }
            override fun choose(id: String?) = plugins.choose(id)
            override suspend fun restore() = plugins.restore()
            override suspend fun install(id: String, progress: (Long) -> Unit) = plugins.install(id, progress)
            override suspend fun remove(id: String) = plugins.remove(id)
        }
    }
}
