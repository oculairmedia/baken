package ca.oculair.baken.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.MainScope
import ca.oculair.baken.sharedui.resources.voice_engine_server
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsStatus
import ca.oculair.baken.ui.chat.voice.VoiceSetupAccess
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.voice_engine_cancel
import ca.oculair.baken.sharedui.resources.voice_engine_default
import ca.oculair.baken.sharedui.resources.voice_engine_failed
import ca.oculair.baken.sharedui.resources.voice_engine_memory
import ca.oculair.baken.sharedui.resources.voice_engine_space
import ca.oculair.baken.sharedui.resources.voice_engine_fallback
import ca.oculair.baken.sharedui.resources.voice_engine_install
import ca.oculair.baken.sharedui.resources.voice_engine_remove
import ca.oculair.baken.sharedui.resources.voice_engine_select
import ca.oculair.baken.sharedui.resources.voice_engine_selected
import ca.oculair.baken.sharedui.resources.voice_engine_title
import ca.oculair.baken.data.voice.plugin.SpeechEngineRow
import ca.oculair.baken.ui.settings.engine.EnginePanel
import ca.oculair.baken.ui.settings.engine.rememberEngineCatalog
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SettingsScope.SpeechEngineRows(access: VoiceSetupAccess, server: Boolean) {
    val store = access.store
    val catalog = rememberEngineCatalog(store) ?: return
    val panel = remember(access) {
        access.downloads ?: EnginePanel(catalog, MainScope()).also { access.downloads = it }
    }
    if (panel.entries.isEmpty()) return
    LaunchedEffect(panel) { panel.restore() }
    var choice by remember(panel) { mutableStateOf(store.listeningEngineId) }
    val select: (String?) -> Unit = { if (panel.choose(it)) choice = it }
    val title = stringResource(Res.string.voice_engine_title)
    NoteRow(SettingsRow.Note("engine-title", SettingsStatus(title)))
    if (server) NoteRow(SettingsRow.Note("engine-server", SettingsStatus(stringResource(Res.string.voice_engine_server))))
    val default = stringResource(Res.string.voice_engine_default)
    val reset = ActionButton("engine-default", default, { select(null) }, enabled = choice != null)
    ActionRow("engine-default-row", listOf(reset))
    panel.entries.filter { !it.speaking }.forEach { EngineRow(it, panel, it.id == choice, select) }
    SpeakingRows(store, panel, default)
    EngineProblem(panel, missing = panel.missing(choice))
}

/** What went wrong with the last change, else that the chosen engine is not there. */
@Composable
private fun SettingsScope.EngineProblem(panel: EnginePanel, missing: Boolean) {
    val message = when {
        panel.failed -> when (panel.problem) {
            "speech.memory" -> Res.string.voice_engine_memory
            "speech.space" -> Res.string.voice_engine_space
            else -> Res.string.voice_engine_failed
        }
        missing -> Res.string.voice_engine_fallback
        else -> return
    }
    NoteRow(SettingsRow.Note("engine-error", SettingsStatus(stringResource(message))))
}

@Composable
internal fun SettingsScope.EngineRow(entry: SpeechEngineRow, panel: EnginePanel, selected: Boolean, select: (String?) -> Unit) {
    val id = entry.id
    val busy = panel.busy == id
    val percent = if (busy) " ${panel.progress * 100 / entry.bytes}%" else ""
    val mb = "${entry.bytes / 1_000_000}.${entry.bytes / 100_000 % 10}"
    val attribution = if (entry.speaking) "" else " / ${entry.hint} / ${entry.credits}"
    val detail = "${entry.name} / ${entry.languages.joinToString()} / $mb MB / ${entry.license}$percent$attribution"
    NoteRow(SettingsRow.Note("engine-$id", SettingsStatus(detail)))
    val discard = {
        if (selected) select(null)
        panel.remove(id)
    }
    val actions = when {
        busy -> listOf(ActionButton("cancel-$id", stringResource(Res.string.voice_engine_cancel), panel::cancel))
        entry.installed -> {
            val label = stringResource(if (selected) Res.string.voice_engine_selected else Res.string.voice_engine_select)
            val remove = stringResource(Res.string.voice_engine_remove)
            listOf(
                ActionButton("select-$id", label, { select(id) }, enabled = !selected),
                ActionButton("remove-$id", remove, discard),
            )
        }
        else -> listOf(ActionButton("install-$id", stringResource(Res.string.voice_engine_install), { panel.install(id) }))
    }
    ActionRow("actions-$id", actions)
}
