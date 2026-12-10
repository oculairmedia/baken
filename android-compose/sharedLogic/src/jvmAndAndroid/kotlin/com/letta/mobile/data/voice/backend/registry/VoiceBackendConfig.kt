package com.letta.mobile.data.voice.backend.registry

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.backend.port.BackendName
import com.letta.mobile.data.voice.host.v2.base.WireEnumSerializer
import java.net.URI
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** How the host talks to a configured backend. */
@Serializable(with = BackendKindSerializer::class)
internal enum class BackendKind(val wire: String) {
    /** The endpoint speaks Voice Backend Plugin v1. */
    CONTRACT("contract"),

    /** The endpoint is the existing Realtime-shaped adapter; the host translates (the stage 2 shim, retired in stage 3). */
    LEGACY_REALTIME("legacy_realtime"),

    /** A kind this reader does not know: the entry is refused at config time. */
    UNKNOWN("unknown"),
}

internal object BackendKindSerializer :
    WireEnumSerializer<BackendKind>("BackendKind", BackendKind.entries, { it.wire }, BackendKind.UNKNOWN)

/** One configured backend: [name], where it listens, how it is spoken to, and the contract version the host expects of it. */
@Serializable
internal data class BackendEntry(
    @SerialName("name") val name: String,
    @SerialName("endpoint") val endpoint: String,
    @SerialName("kind") val kind: BackendKind = BackendKind.CONTRACT,
    @SerialName("contract_version") val contractVersion: Int = 1,
) {
    /** The entry's name as the registry keys it. */
    val backend: BackendName get() = BackendName(name)

    /** Whether the entry is usable: a loopback (or, for the legacy adapter, `wss`) WebSocket, a known kind and version. */
    fun isValid(): Boolean = ENTRY_NAME.matches(name) && kind != BackendKind.UNKNOWN && versionOk() && endpointOk()

    private fun versionOk(): Boolean = kind == BackendKind.LEGACY_REALTIME || contractVersion == SUPPORTED_VERSION

    private fun endpointOk(): Boolean {
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: return false
        val loopback = uri.scheme == "ws" && uri.host in LOOPBACK
        return loopback || (kind == BackendKind.LEGACY_REALTIME && uri.scheme == "wss" && uri.host != null)
    }
}

private val ENTRY_NAME = Regex("[a-z0-9][a-z0-9_-]{0,63}")
private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
private const val SUPPORTED_VERSION = 1

/** The registry: which backends exist and which one this host uses. Swapping backends is this value changing, plus a restart. */
internal class VoiceBackendConfig(val backends: List<BackendEntry>, val selected: BackendName) {
    /** The entry [selected] names, or null when it is not configured. */
    fun active(): BackendEntry? = backends.firstOrNull { it.backend == selected }

    companion object {
        /** The backend this host used before backends were configurable, and still uses by default. */
        const val DEFAULT_NAME: String = "personaplex"

        /** Where the existing PersonaPlex adapter listens. */
        const val DEFAULT_ENDPOINT: String = "ws://127.0.0.1:8999/v1/realtime"

        /** Selects the active backend by name. Unset: [DEFAULT_NAME]. */
        const val SELECT_ENV: String = "BAKEN_VOICE_BACKEND"

        /** A JSON array of [BackendEntry] objects adding to (or replacing, by name) the built-in registry. */
        const val BACKENDS_ENV: String = "BAKEN_VOICE_BACKENDS"

        /** The existing adapter's URL, kept as the way to point the built-in `personaplex` entry elsewhere. */
        const val LEGACY_URL_ENV: String = "LETTA_VOICE_LIVE_URL"

        /**
         * The configuration [env] describes, or null when live voice is not configured on this host (neither a legacy URL nor a
         * selection is set, so nothing changes for a host that never had live voice) or what is configured is unusable.
         */
        fun from(env: (String) -> String?): VoiceBackendConfig? {
            val legacy = env(LEGACY_URL_ENV)
            val selection = env(SELECT_ENV)
            if (legacy == null && selection == null) return null
            val added = parse(env(BACKENDS_ENV)) ?: return null
            val builtIn = BackendEntry(DEFAULT_NAME, legacy ?: DEFAULT_ENDPOINT, BackendKind.LEGACY_REALTIME)
            val all = (listOf(builtIn) + added).associateBy { it.name }.values.toList()
            val config = VoiceBackendConfig(all, BackendName(selection ?: DEFAULT_NAME))
            return config.takeIf { config.active()?.isValid() == true }
        }

        private fun parse(text: String?): List<BackendEntry>? {
            if (text.isNullOrBlank()) return emptyList()
            return try {
                LettaJson.wire.decodeFromString<List<BackendEntry>>(text)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
