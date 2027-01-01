package ca.oculair.baken.ui.settings.engine

import ca.oculair.baken.data.voice.plugin.SpeechPlugins

internal fun SpeechPlugins.rows(): EngineCatalog {
    val plugins = this
    return object : EngineCatalog {
        override fun entries() = buildList {
            plugins.catalog { id, languages, license, size, installed ->
                add(EngineEntry(id, languages, license, size, installed, plugins.displayName(id), hint = " / ${plugins.details(id)}"))
            }
            plugins.speakers { id, languages, license, size, installed, presets ->
                add(EngineEntry(id, languages, license, size, installed, plugins.displayName(id), presets,
                    plugins.speakerDetails(id), plugins.adjustableSpeed(id)))
            }
        }
        override fun chooseSpeaker(id: String?) = plugins.chooseSpeaker(id)
        override fun choose(id: String?) = plugins.choose(id)
        override suspend fun restore() = plugins.restore()
        override suspend fun install(id: String, progress: (Long) -> Unit) = plugins.install(id, progress)
        override suspend fun remove(id: String) = plugins.remove(id)
    }
}
