package ca.oculair.baken.web.data

import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.storage.SecureSettingsStore

/** Browser backend configuration. Credentials and proof of pairing never survive a reload. */
class WebSettingsStore(private val store: SecureSettingsStore) {
    /** The saved backend without a token, or the default one when nothing (or nothing readable) is stored. */
    fun load(): LettaConfig {
        val paired = store.getString(KEY_PAIRED_URL)
        val storedMode = if (paired == null) store.getString(KEY_MODE) else null
        return LettaConfig(
            id = CONFIG_ID,
            mode = LettaConfig.Mode.entries.firstOrNull { it.name == storedMode } ?: LettaConfig.Mode.SELF_HOSTED,
            serverUrl = paired ?: store.getString(KEY_SERVER_URL).orEmpty(),
            accessToken = null,
        )
    }

    /** Keeps the backend address and mode of [config]; its token is dropped. */
    fun saveBackend(config: LettaConfig) {
        store.putString(KEY_SERVER_URL, config.serverUrl)
        store.putString(KEY_MODE, config.mode.name)
        store.remove(KEY_PAIRED_URL)
    }

    /** The fixed remote mode needs just one atomic write. A failed pairing leaves the previous selection intact. */
    internal fun savePairedBackend(config: LettaConfig) {
        require(config.mode == LettaConfig.Mode.SELF_HOSTED && config.accessToken == null)
        store.putDurableString(KEY_PAIRED_URL, config.serverUrl)
    }

    private companion object {
        const val CONFIG_ID = "default"
        const val KEY_SERVER_URL = "backend.server_url"
        const val KEY_MODE = "backend.mode"
        const val KEY_PAIRED_URL = "backend.paired_url"
    }
}
