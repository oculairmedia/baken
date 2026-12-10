package com.letta.mobile.data.voice.backend.registry

import com.letta.mobile.data.transport.http.platformCioHttpClient
import com.letta.mobile.data.voice.backend.legacy.LegacyRealtimeBackend
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.port.BackendCall
import com.letta.mobile.data.voice.backend.port.BackendName
import com.letta.mobile.data.voice.backend.port.ContractBackendPlugin
import com.letta.mobile.data.voice.backend.port.SessionOpen
import com.letta.mobile.data.voice.backend.port.VoiceBackendPlugin
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets

/**
 * The one backend this host uses, as the relay sees it: [open] a call, read the [manifest]. It remembers the manifest of the
 * last handshake, so the relay (and later the context budget) reads what the plugin said about itself, not a constant.
 * [close] releases the HTTP client the endpoint's sockets use; plugins built by tests close nothing.
 */
internal class ActiveVoiceBackend(
    private val plugin: VoiceBackendPlugin,
    private val release: () -> Unit = {},
) {
    @Volatile private var latest: PluginManifest? = null

    /** The configured name. */
    val name: BackendName get() = plugin.name

    /**
     * Whether the plugin is the legacy adapter behind the host's shim, which is told who the voice is by the silent
     * `baken.live_context.v1` handshake and ignores the contract's persona and context. Every other plugin is told by
     * `session.open`. Goes away with the shim.
     */
    val isLegacyRealtime: Boolean get() = plugin is LegacyRealtimeBackend

    /**
     * The active plugin's manifest: the one its last handshake returned, else a handshake made now (a preflight that opens no
     * call). Throws [com.letta.mobile.data.voice.backend.port.BackendFailure] when the plugin cannot be reached.
     */
    suspend fun manifest(): PluginManifest = latest ?: plugin.connect().let { connection ->
        try {
            connection.manifest.also { latest = it }
        } finally {
            connection.close()
        }
    }

    /** Handshakes, then opens the call for [request] on a fresh connection; the manifest is remembered on the way. */
    suspend fun open(request: SessionOpen): BackendCall {
        val connection = plugin.connect()
        latest = connection.manifest
        var opened = false
        try {
            return connection.open(request).also { opened = true }
        } finally {
            if (!opened) connection.close()
        }
    }

    /** Releases what the backend holds. */
    fun close() = release()

    companion object {
        /** The backend [config] selects, or null when its selection is not configured. */
        fun from(config: VoiceBackendConfig): ActiveVoiceBackend? {
            val entry = config.active() ?: return null
            val client = platformCioHttpClient(entry.endpoint) { install(WebSockets) }
            return ActiveVoiceBackend(plugin(entry, client)) { client.close() }
        }

        /** The existing adapter at [url] behind the port: what a host without backend configuration has always used. */
        fun legacy(url: String): ActiveVoiceBackend =
            from(VoiceBackendConfig(listOf(legacyEntry(url)), BackendName(VoiceBackendConfig.DEFAULT_NAME)))
                ?: error("The default backend entry is always present.")

        private fun legacyEntry(url: String) = BackendEntry(VoiceBackendConfig.DEFAULT_NAME, url, BackendKind.LEGACY_REALTIME)

        private fun plugin(entry: BackendEntry, client: HttpClient): VoiceBackendPlugin = when (entry.kind) {
            BackendKind.LEGACY_REALTIME -> LegacyRealtimeBackend(entry.backend, entry.endpoint, client)
            else -> ContractBackendPlugin(entry.backend, entry.endpoint, client)
        }
    }
}
