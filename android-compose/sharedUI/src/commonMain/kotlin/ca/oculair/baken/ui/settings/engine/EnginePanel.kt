package ca.oculair.baken.ui.settings.engine

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class EngineEntry(
    val id: String,
    val languages: String,
    val license: String,
    val bytes: Long,
    val installed: Boolean,
    val name: String = id,
    val presets: List<String> = emptyList(),
    val details: Map<String, String> = emptyMap(),
    val adjustableSpeed: Boolean = true,
    val hint: String = "",
)

internal interface EngineCatalog {
    fun entries(): List<EngineEntry>
    fun choose(id: String?)
    fun chooseSpeaker(id: String?) = Unit
    suspend fun restore()
    suspend fun install(id: String, progress: (Long) -> Unit)
    suspend fun remove(id: String)
}

@Composable
internal expect fun rememberEngineCatalog(store: VoiceSetupStore): EngineCatalog?

internal class EnginePanel(private val catalog: EngineCatalog, private val scope: CoroutineScope) {
    var entries by mutableStateOf(catalog.entries())
    var failed by mutableStateOf(false)
    var problem by mutableStateOf<String?>(null)
    var progress by mutableStateOf(0L)
    var busy by mutableStateOf<String?>(null)
    private var job: Job? = null

    fun missing(choice: String?) = choice != null && entries.none { it.id == choice && it.installed }
    fun cancel() { job?.cancel() }
    fun choose(id: String?): Boolean = try {
        catalog.choose(id)
        failed = false
        true
    } catch (failure: IllegalStateException) {
        problem = failure.message
        failed = true
        false
    }
    fun chooseSpeaker(id: String?) = catalog.chooseSpeaker(id)
    fun restore() = runAction("") { catalog.restore() }
    fun remove(id: String) = runAction(id) { catalog.remove(id) }
    fun install(id: String) = runAction(id) { catalog.install(id) { progress = it } }

    private fun runAction(id: String, action: suspend () -> Unit) {
        if (busy != null) return
        busy = id
        failed = false
        progress = 0L
        job = scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: IllegalStateException) {
                problem = failure.message
                failed = true
            } catch (_: Exception) {
                problem = null
                failed = true
            } finally {
                entries = catalog.entries()
                busy = null
            }
        }
    }
}
