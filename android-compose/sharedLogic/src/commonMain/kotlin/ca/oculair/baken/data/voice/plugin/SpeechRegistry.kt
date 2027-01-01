package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Claims
import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest

import ca.oculair.baken.data.voice.session.VoiceSetupStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

internal interface InstallationIndex {
    val published: StateFlow<Set<SpeechManifest>>
    fun installed(engine: SpeechManifest) = engine in published.value
    suspend fun verify(engine: SpeechManifest): Boolean
}

/** One per platform catalog, used serially by the setup and session owners. */
internal class SpeechRegistry(
    val engines: List<SpeechManifest>,
    private val setup: VoiceSetupStore,
    val files: InstallationIndex,
    private val notice: (String) -> Unit,
) {
    private val warned = mutableSetOf<Role>()

    init {
        require(engines.distinctBy { it.id }.size == engines.size)
    }

    private fun preference(role: Role) = when (role) {
        Role.LISTENING -> setup::listeningEngineId
        Role.SPEAKING -> setup::speakingEngineId
    }

    private fun available(role: Role, id: String) = engines.find { it.kind == role && it.id == id && files.installed(it) }

    fun choose(role: Role, id: String?) {
        require(id == null || available(role, id) != null)
        preference(role).set(id)
        warned.remove(role)
    }

    fun chosen(role: Role) = preference(role).get()?.let { available(role, it) }

    fun controls(role: Role) = chosen(role)?.capabilities ?: Claims()

    suspend fun <T> resolve(role: Role, default: () -> T, open: suspend (SpeechManifest) -> T): T {
        val id = preference(role).get() ?: return default()
        val plugin = try {
            available(role, id)?.takeIf { files.verify(it) }?.let { open(it) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (plugin != null) return plugin
        if (warned.add(role)) notice("$id unavailable; using default $role.")
        return default()
    }
}
