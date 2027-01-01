package ca.oculair.baken.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsStatus
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.voice_engine_cancel
import ca.oculair.baken.sharedui.resources.voice_engine_default
import ca.oculair.baken.sharedui.resources.voice_engine_failed
import ca.oculair.baken.sharedui.resources.voice_engine_fallback
import ca.oculair.baken.sharedui.resources.voice_engine_install
import ca.oculair.baken.sharedui.resources.voice_engine_remove
import ca.oculair.baken.sharedui.resources.voice_engine_select
import ca.oculair.baken.sharedui.resources.voice_engine_selected
import ca.oculair.baken.sharedui.resources.voice_engine_title
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal data class EngineEntry(val id: String, val languages: String, val license: String, val bytes: Long, val installed: Boolean)

internal interface EngineCatalog {
    fun entries(): List<EngineEntry>
    fun choose(id: String?)
    suspend fun restore()
    suspend fun install(id: String, progress: (Long) -> Unit)
    suspend fun remove(id: String)
}

@Composable
internal expect fun rememberEngineCatalog(store: VoiceSetupStore): EngineCatalog?

internal class EnginePanel(private val catalog: EngineCatalog, private val scope: CoroutineScope) {
    var entries by mutableStateOf(catalog.entries())
    var failed by mutableStateOf(false)
    var progress by mutableStateOf(0L)
    var busy by mutableStateOf<String?>(null)
    private var job: Job? = null

    fun cancel() { job?.cancel() }
    fun choose(id: String?) = catalog.choose(id)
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
            } catch (_: Exception) {
                failed = true
            } finally {
                entries = catalog.entries()
                busy = null
            }
        }
    }
}

@Composable
internal fun SettingsScope.SpeechEngineRows(store: VoiceSetupStore) {
    val catalog = rememberEngineCatalog(store) ?: return
    val scope = rememberCoroutineScope()
    val panel = remember(catalog) { EnginePanel(catalog, scope) }
    if (panel.entries.isEmpty()) return
    LaunchedEffect(panel) { panel.restore() }
    var choice by remember(panel) { mutableStateOf(store.listeningEngineId) }
    val select: (String?) -> Unit = { panel.choose(it); choice = it }
    val title = stringResource(Res.string.voice_engine_title)
    NoteRow(SettingsRow.Note("engine-title", SettingsStatus(title)))
    val default = stringResource(Res.string.voice_engine_default)
    val reset = ActionButton("engine-default", default, { select(null) }, enabled = choice != null)
    ActionRow("engine-default-row", listOf(reset))
    panel.entries.forEach { EngineRow(it, panel, it.id == choice, select) }
    val missing = choice != null && panel.entries.none { it.id == choice && it.installed }
    if (panel.failed || missing) {
        val message = stringResource(if (panel.failed) Res.string.voice_engine_failed else Res.string.voice_engine_fallback)
        NoteRow(SettingsRow.Note("engine-error", SettingsStatus(message)))
    }
}

@Composable
private fun SettingsScope.EngineRow(entry: EngineEntry, panel: EnginePanel, selected: Boolean, select: (String?) -> Unit) {
    val id = entry.id
    val busy = panel.busy == id
    val percent = if (busy) " ${panel.progress * 100 / entry.bytes}%" else ""
    val detail = "$id / ${entry.languages} / ${entry.bytes / 1000} kB / ${entry.license}$percent"
    NoteRow(SettingsRow.Note("engine-$id", SettingsStatus(detail)))
    val actions = when {
        busy -> listOf(ActionButton("cancel-$id", stringResource(Res.string.voice_engine_cancel), panel::cancel))
        entry.installed -> {
            val label = stringResource(if (selected) Res.string.voice_engine_selected else Res.string.voice_engine_select)
            val remove = stringResource(Res.string.voice_engine_remove)
            listOf(
                ActionButton("select-$id", label, { select(id) }, enabled = !selected),
                ActionButton("remove-$id", remove, { if (selected) select(null); panel.remove(id) }),
            )
        }
        else -> listOf(ActionButton("install-$id", stringResource(Res.string.voice_engine_install), { panel.install(id) }))
    }
    ActionRow("actions-$id", actions)
}
